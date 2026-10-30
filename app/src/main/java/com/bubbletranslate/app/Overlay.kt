package com.bubbletranslate.app

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.min

/** Full-screen, touch-through view that paints the translated bubbles. */
@SuppressLint("ViewConstructor")
class OverlayView(ctx: Context) : View(ctx) {
    private var boxes: List<RenderBox> = emptyList()
    private var offset = 0f
    private var hidden = false
    private val loc = IntArray(2)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val radius = 10f * resources.displayMetrics.density
    private val tmp = RectF()

    fun setBoxes(b: List<RenderBox>) { boxes = b; invalidate() }
    fun setOffset(o: Float) { if (o != offset) { offset = o; invalidate() } }
    fun setHidden(h: Boolean) { if (h != hidden) { hidden = h; invalidate() } }

    override fun onDraw(canvas: Canvas) {
        if (hidden || boxes.isEmpty()) return
        getLocationOnScreen(loc)
        val now = SystemClock.uptimeMillis()
        var animating = false
        canvas.save()
        canvas.translate(-loc[0].toFloat(), -loc[1].toFloat())
        for (b in boxes) {
            val top = b.rect.top + offset
            if (top > height + loc[1] || b.rect.bottom + offset < 0) continue
            val age = now - b.bornAt
            val a = if (age >= 140) 1f else { animating = true; (age / 140f).coerceIn(0f, 1f) }
            tmp.set(b.rect.left, top, b.rect.right, b.rect.bottom + offset)
            fill.color = b.bg
            fill.alpha = (255 * a).toInt()
            val rad = min(radius, tmp.height() / 2f)
            canvas.drawRoundRect(tmp, rad, rad, fill)
            val lay = b.layout
            lay.paint.alpha = (255 * a).toInt()
            canvas.save()
            canvas.translate(tmp.left + (tmp.width() - lay.width) / 2f, tmp.top + (tmp.height() - lay.height) / 2f)
            lay.draw(canvas)
            canvas.restore()
        }
        canvas.restore()
        if (animating) postInvalidateOnAnimation()
    }
}

/**
 * Owns the translation overlay window. Uses an accessibility overlay when that service is enabled
 * (fully opaque + touches pass through); otherwise a normal app overlay, which Android only lets
 * touches pass through when it is at most ~80% opaque.
 */
class OverlayController(private val ctx: Context) {
    private var view: OverlayView? = null
    private var wm: WindowManager? = null
    private var usingA11y = false
    private var boxes: List<RenderBox> = emptyList()
    private var offset = 0f
    private var hidden = false

    fun attach(forceApp: Boolean = false) {
        detach()
        val a11y = if (Prefs.useA11yOverlay && !forceApp) OverlayA11yService.instance else null
        val host: Context = a11y ?: ctx
        val manager = host.getSystemService(WindowManager::class.java)
        val bounds = manager.maximumWindowMetrics.bounds
        val type = if (a11y != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val lp = WindowManager.LayoutParams(
            bounds.width(), bounds.height(), type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setFitInsetsTypes(0)
            title = "BubbleTranslateOverlay"
            alpha = if (a11y != null) 1f else maxPassThroughAlpha()
        }
        val v = OverlayView(host)
        try {
            manager.addView(v, lp)
        } catch (e: Exception) {
            if (a11y != null) attach(forceApp = true) // fall back to a normal overlay
            return
        }
        view = v; wm = manager; usingA11y = a11y != null
        v.setBoxes(boxes); v.setOffset(offset); v.setHidden(hidden)
    }

    private fun maxPassThroughAlpha(): Float =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ctx.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch.coerceAtMost(0.8f)
        } else 0.9f

    fun ensureHost() {
        val want = Prefs.useA11yOverlay && OverlayA11yService.instance != null
        if (view == null || want != usingA11y) attach()
    }

    fun detach() {
        val v = view ?: return
        runCatching { wm?.removeViewImmediate(v) }
        view = null; wm = null
    }

    fun setBoxes(b: List<RenderBox>) { boxes = b; view?.setBoxes(b) }
    fun setOffset(o: Float) { offset = o; view?.setOffset(o) }
    fun setHidden(h: Boolean) { hidden = h; view?.setHidden(h) }
    fun clear() = setBoxes(emptyList())
}

/** Small draggable bubble: tap = start/pause translating, long-press = open settings. */
class FloatingButton(
    private val ctx: Context,
    private val onTap: () -> Unit,
) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val density = ctx.resources.displayMetrics.density
    private val sizePx = (56 * density).toInt()
    private var view: BubbleView? = null
    private lateinit var lp: WindowManager.LayoutParams

    /** Screen rect of the button, read from the capture thread to ignore it during OCR. */
    @Volatile
    var screenRect: Rect? = null
        private set

    fun show() {
        if (view != null) return
        val bounds = wm.maximumWindowMetrics.bounds
        lp = WindowManager.LayoutParams(
            sizePx, sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setFitInsetsTypes(0)
            x = if (Prefs.bubbleX >= 0) Prefs.bubbleX else bounds.width() - sizePx - (8 * density).toInt()
            y = if (Prefs.bubbleY >= 0) Prefs.bubbleY else (bounds.height() * 0.35f).toInt()
            title = "BubbleTranslateButton"
        }
        clampToScreen()
        val v = BubbleView(ctx)
        runCatching { wm.addView(v, lp) }.onFailure { return }
        view = v
        updateRect()
    }

    fun remove() {
        view?.let { runCatching { wm.removeViewImmediate(it) } }
        view = null
        screenRect = null
    }

    fun setActive(a: Boolean) { view?.active = a; view?.invalidate() }
    fun setBusy(b: Boolean) { view?.let { if (it.busy != b) { it.busy = b; it.invalidate() } } }

    fun onScreenChanged() {
        if (view == null) return
        clampToScreen()
        runCatching { wm.updateViewLayout(view, lp) }
        updateRect()
    }

    private fun clampToScreen() {
        val b = wm.maximumWindowMetrics.bounds
        lp.x = lp.x.coerceIn(0, maxOf(0, b.width() - sizePx))
        lp.y = lp.y.coerceIn(0, maxOf(0, b.height() - sizePx))
    }

    private fun updateRect() {
        screenRect = Rect(lp.x, lp.y, lp.x + sizePx, lp.y + sizePx)
    }

    private fun openApp() {
        ctx.startActivity(
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        )
    }

    @SuppressLint("ViewConstructor", "ClickableViewAccessibility")
    private inner class BubbleView(c: Context) : View(c) {
        var active = false
        var busy = false
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG)
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, 700, false)
            textSize = 15 * density
        }
        private val accent = 0xFF4F6BED.toInt()
        private val slop = ViewConfiguration.get(c).scaledTouchSlop
        private val ui = Handler(Looper.getMainLooper())
        private var downX = 0f; private var downY = 0f
        private var startX = 0; private var startY = 0
        private var dragging = false
        private var longPressed = false
        private val longPress = Runnable { longPressed = true; performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); openApp() }

        private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, 800, false)
            textSize = 10 * density
            letterSpacing = 0.06f
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f; val cy = height / 2f
            val r = width / 2f - 3 * density
            val green = 0xFF1FA463.toInt()
            ring.style = Paint.Style.FILL
            ring.color = 0x33000000
            canvas.drawCircle(cx, cy + 1.5f * density, r, ring)            // soft shadow
            ring.color = if (active) accent else 0xFFFFFFFF.toInt()
            canvas.drawCircle(cx, cy, r, ring)
            if (!active) {
                ring.style = Paint.Style.STROKE
                ring.strokeWidth = 2 * density
                ring.color = 0xFFB8BDC9.toInt()
                canvas.drawCircle(cx, cy, r - density, ring)
            }
            // "文A" on top, a clear ON / OFF badge underneath.
            text.textSize = 14 * density
            text.color = if (active) 0xFFFFFFFF.toInt() else 0xFF6B7280.toInt()
            canvas.drawText("文A", cx, cy - 2 * density, text)
            val word = if (active) "ON" else "OFF"
            val pillW = label.measureText(word) + 10 * density
            val pillH = 13 * density
            val top = cy + 3 * density
            ring.style = Paint.Style.FILL
            ring.color = if (active) green else 0xFFE5E7EB.toInt()
            canvas.drawRoundRect(cx - pillW / 2, top, cx + pillW / 2, top + pillH, pillH / 2, pillH / 2, ring)
            label.color = if (active) 0xFFFFFFFF.toInt() else 0xFF4B5563.toInt()
            canvas.drawText(word, cx, top + pillH / 2 - (label.descent() + label.ascent()) / 2, label)
            if (busy) {
                ring.color = if (active) 0xFFFFFFFF.toInt() else accent
                canvas.drawCircle(cx + r * 0.66f, cy - r * 0.66f, 3.5f * density, ring)
            }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y
                    dragging = false; longPressed = false
                    ui.postDelayed(longPress, 500)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        dragging = true; ui.removeCallbacks(longPress)
                    }
                    if (dragging) {
                        lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt()
                        clampToScreen()
                        runCatching { wm.updateViewLayout(this, lp) }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    ui.removeCallbacks(longPress)
                    if (dragging) snapToEdge()
                    else if (!longPressed && e.actionMasked == MotionEvent.ACTION_UP) {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); onTap()
                    }
                }
            }
            return true
        }

        private fun snapToEdge() {
            val w = wm.maximumWindowMetrics.bounds.width()
            val margin = (6 * density).toInt()
            val target = if (lp.x + sizePx / 2 < w / 2) margin else w - sizePx - margin
            ValueAnimator.ofInt(lp.x, target).apply {
                duration = 180
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    lp.x = it.animatedValue as Int
                    if (isAttachedToWindow) runCatching { wm.updateViewLayout(this@BubbleView, lp) }
                }
                start()
            }
            lp.x = target
            Prefs.bubbleX = target; Prefs.bubbleY = lp.y
            updateRect()
        }
    }
}
