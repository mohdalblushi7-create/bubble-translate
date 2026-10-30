package com.bubbletranslate.app

import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.service.quicksettings.TileService
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.min
import kotlin.math.roundToInt

/** Foreground service that owns screen capture, the overlay windows and the translation pipeline. */
class TranslatorService : Service() {

    companion object {
        const val ACTION_START = "com.bubbletranslate.START"
        const val ACTION_TOGGLE = "com.bubbletranslate.TOGGLE"
        const val ACTION_STOP = "com.bubbletranslate.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val NOTIF_ID = 7

        private val _running = MutableStateFlow(false)
        private val _active = MutableStateFlow(false)
        val running: StateFlow<Boolean> = _running
        val active: StateFlow<Boolean> = _active

        @Volatile
        var instance: TranslatorService? = null
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var engineThread: HandlerThread
    private lateinit var engine: Handler
    private lateinit var overlay: OverlayController
    private lateinit var button: FloatingButton
    private lateinit var pipeline: Pipeline

    private var projection: MediaProjection? = null
    private var vDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var lastOrientation = Configuration.ORIENTATION_UNDEFINED
    private var stopping = false

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            "src", "tgt", "engine", "provider", "ai_vision", "ai_images", "style", "text_scale" ->
                engine.post { pipeline.settingsChanged() }
            "a11y_overlay" -> overlay.ensureHost()
            else -> if (key != null && (key.startsWith("model_") || key == "custom_url")) engine.post { pipeline.settingsChanged() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        instance = this
        engineThread = HandlerThread("bt-engine").apply { start() }
        engine = Handler(engineThread.looper)
        overlay = OverlayController(this)
        button = FloatingButton(this) {
            toggleActive()
            android.widget.Toast.makeText(this, if (_active.value) "Translation ON" else "Translation paused", android.widget.Toast.LENGTH_SHORT).show()
        }
        pipeline = Pipeline(this, engine, overlay, button)
        OverlayA11yService.onChange = { main.post { if (_running.value) overlay.ensureHost() } }
        Prefs.register(prefListener)
        lastOrientation = resources.configuration.orientation
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                if (projection == null) {
                    val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                    val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                    if (data == null || !startProjection(code, data)) {
                        stopSelf(); return START_NOT_STICKY
                    }
                }
                setActive(true)
            }
            ACTION_TOGGLE -> if (projection != null) toggleActive() else stopSelf()
            ACTION_STOP -> stopSelf()
            else -> if (projection == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startProjection(code: Int, data: Intent): Boolean {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = try { mpm.getMediaProjection(code, data) } catch (e: Exception) { null } ?: return false
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopSelf() } }
        }, main)
        projection = p
        engine.post { setupDisplay() }
        _running.value = true
        overlay.attach()
        button.show()
        return true
    }

    /** (Re)creates the capture surface for the current screen size. Runs on the engine thread. */
    private fun setupDisplay() {
        val p = projection ?: return
        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val sw = bounds.width()
        val sh = bounds.height()
                val scale = min(1f, 1440f / min(sw, sh))   // full resolution on S24 Ultra: small text stays readable
        val cw = ((sw * scale).roundToInt() / 2) * 2
        val ch = ((sh * scale).roundToInt() / 2) * 2
        val dpi = resources.displayMetrics.densityDpi

        pipeline.configure(sw, sh, cw, ch, statusBarHeight())
        val old = reader
        val r = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 4)
        r.setOnImageAvailableListener({ ir ->
            val img = try { ir.acquireLatestImage() } catch (e: Exception) { null } ?: return@setOnImageAvailableListener
            pipeline.onFrame(img)
        }, engine)
        reader = r
        val d = vDisplay
        try {
            if (d == null) {
                vDisplay = p.createVirtualDisplay(
                    "BubbleTranslate", cw, ch, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, engine,
                )
            } else {
                d.resize(cw, ch, dpi)
                d.surface = r.surface
            }
        } catch (e: Exception) {
            main.post { stopSelf() }
        }
        old?.close()
    }

    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else (24 * resources.displayMetrics.density).toInt()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.orientation != lastOrientation) {
            lastOrientation = newConfig.orientation
            if (projection != null) {
                engine.post { setupDisplay() }
                overlay.attach()
                button.onScreenChanged()
            }
        }
    }

    fun toggleActive() = setActive(!_active.value)

    fun setActive(a: Boolean) {
        _active.value = a
        engine.post { pipeline.setActive(a) }
        button.setActive(a)
        if (!a) overlay.clear()
        updateNotification()
        runCatching { TileService.requestListeningState(this, ComponentName(this, ToggleTileService::class.java)) }
    }

    private fun buildNotification(): Notification {
        val a = _active.value
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val toggle = PendingIntent.getService(this, 1, Intent(this, TranslatorService::class.java).setAction(ACTION_TOGGLE), flags)
        val stop = PendingIntent.getService(this, 2, Intent(this, TranslatorService::class.java).setAction(ACTION_STOP), flags)
        return NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(if (a) "Translating your screen" else "Translator paused")
            .setContentText("Tap the 文A bubble to ${if (a) "pause" else "resume"}")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .addAction(0, if (a) "Pause" else "Resume", toggle)
            .addAction(0, "Stop", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification() {
        if (!_running.value) return
        runCatching {
            getSystemService(android.app.NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        }
    }

    override fun onDestroy() {
        stopping = true
        Prefs.unregister(prefListener)
        OverlayA11yService.onChange = null
        _running.value = false
        _active.value = false
        instance = null
        button.remove()
        overlay.detach()
        val p = projection
        projection = null
        engine.post {
            pipeline.release()
            vDisplay?.release(); vDisplay = null
            reader?.close(); reader = null
            runCatching { p?.stop() }
            engineThread.quitSafely()
        }
        runCatching { TileService.requestListeningState(this, ComponentName(this, ToggleTileService::class.java)) }
        super.onDestroy()
    }
}
