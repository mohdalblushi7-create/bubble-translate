package com.bubbletranslate.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.media.Image
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max

/**
 * The real-time loop. Everything here runs on the capture ("engine") thread except OCR and network
 * calls, which run in coroutines and post their results back.
 *
 *  frame -> fingerprint -> still / scrolled / changed
 *     scrolled: shift existing translations with the page (no re-OCR needed for them)
 *     changed : drop translations (new page / new app)
 *  whenever new content is on screen -> OCR -> group into bubbles -> skip ones already translated
 *     -> translate (cached) -> fit text -> paint over the original
 */
class Pipeline(
    private val ctx: Context,
    private val engine: Handler,
    private val overlay: OverlayController,
    private val button: FloatingButton,
) {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ocr = OcrEngine()
    private val hub = TranslatorHub()

    private var screenW = 0
    private var screenH = 0
    private var capW = 0
    private var capH = 0
    private var capScale = 1f          // capture px per screen px
    private var statusBarPx = 0

    private var lastImage: Image? = null
    private var prev: FrameProfile? = null
    private var offset = 0f            // how far content moved since boxes' reference, in screen px
    private var lastDyScreen = 0f
    private val boxes = ArrayList<TextBox>()
    private var dirty = true
    private var lastMotionAt = 0L
    private var lastScrollAt = 0L
    private var ocrBusy = false
    private var lastOcrAt = 0L
    private var pendingTranslations = 0
    private var generation = 0
    private var hiddenForScroll = false
    private var lastErrorAt = 0L
    private var active = false
    private var lastBoostKey = ""

    private val check = Runnable { onTimer() }

    fun configure(sw: Int, sh: Int, cw: Int, ch: Int, statusBar: Int) {
        screenW = sw; screenH = sh; capW = cw; capH = ch
        capScale = cw.toFloat() / sw
        statusBarPx = statusBar
        lastImage?.close(); lastImage = null
        resetState()
    }

    /** Takes ownership of [img]. */
    fun onFrame(img: Image) {
        lastImage?.close()
        lastImage = img
        if (!active) return
        analyze(img)
    }

    fun setActive(a: Boolean) {
        if (a == active) return
        active = a
        resetState()
        if (a) {
            // Fresh start: re-detect the language (you may have switched from a manhwa to a manga).
            ocr.resetAuto()
            hub.resetDetection()
            scheduleCheck(Prefs.speed.settleMs)
            val source = Languages.byCode(Prefs.sourceLang)
            scope.launch { runCatching { hub.prewarm() } }
            scope.launch { runCatching { ocr.warmUp(source) } }
        }
        else main.post { button.setBusy(false) }
    }

    /** Settings changed (language, engine...) -> start fresh. */
    fun settingsChanged() {
        resetState()
        ocr.resetAuto()
        hub.resetDetection()
        if (active) scheduleCheck(Prefs.speed.settleMs)
    }

    fun release() {
        engine.removeCallbacks(check)
        scope.cancel()
        lastImage?.close(); lastImage = null
        ocr.close(); hub.close(); hub.resetDetection()
    }

    // ------------------------------------------------------------------ frame analysis

    private fun analyze(img: Image) {
        val plane = img.planes[0]
        val prof = FrameAnalyzer.compute(plane.buffer, capW, capH, plane.rowStride, plane.pixelStride, maskRects())
        val p = prev
        prev = prof
        val now = SystemClock.uptimeMillis()
        if (p == null) {
            dirty = true
            lastMotionAt = now
        } else {
            when (val m = FrameAnalyzer.classify(p, prof)) {
                is Motion.Scroll -> {
                    val dy = m.dy / capScale
                    offset += dy
                    lastDyScreen = dy
                    lastMotionAt = now; lastScrollAt = now
                    dirty = true
                    prune()
                    val o = offset
                    main.post { overlay.setOffset(o) }
                    if (Prefs.hideWhileScrolling && !hiddenForScroll && abs(dy) > 6f) {
                        hiddenForScroll = true
                        main.post { overlay.setHidden(true) }
                    }
                }
                Motion.Minor -> { dirty = true; lastMotionAt = now; lastDyScreen = 0f }
                Motion.Change -> { clearBoxes(); dirty = true; lastMotionAt = now; lastDyScreen = 0f }
                Motion.Still -> lastDyScreen = 0f
            }
        }
        maybeStartOcr(now)
        if (dirty || hiddenForScroll) scheduleCheck(Prefs.speed.settleMs + 8)
    }

    /** Areas covered by our own drawings, in capture pixels (ignored when deciding "did the page change"). */
    private fun maskRects(): List<Rect> {
        val out = ArrayList<Rect>(boxes.size + 1)
        val slack = (abs(lastDyScreen) * 2f + 10f)
        for (b in boxes) {
            if (b.layout == null) continue
            val r = b.drawRect
            out += Rect(
                ((r.left - 6f) * capScale).toInt(), ((r.top + offset - slack) * capScale).toInt(),
                ((r.right + 6f) * capScale).toInt(), ((r.bottom + offset + slack) * capScale).toInt(),
            )
        }
        button.screenRect?.let {
            out += Rect((it.left * capScale).toInt(), (it.top * capScale).toInt(), (it.right * capScale).toInt(), (it.bottom * capScale).toInt())
        }
        return out
    }

    private fun scheduleCheck(delay: Long) {
        engine.removeCallbacks(check)
        engine.postDelayed(check, delay)
    }

    private fun onTimer() {
        if (!active) return
        val now = SystemClock.uptimeMillis()
        val settle = Prefs.speed.settleMs
        if (hiddenForScroll && now - lastScrollAt >= settle) {
            hiddenForScroll = false
            main.post { overlay.setHidden(false) }
        }
        maybeStartOcr(now)
        if (dirty || hiddenForScroll) scheduleCheck(max(30L, settle - (now - lastMotionAt)) + 8)
    }

    // ------------------------------------------------------------------ OCR

    private fun maybeStartOcr(now: Long) {
        if (!active || !dirty || ocrBusy) return
        val img = lastImage ?: return
        val speed = Prefs.speed
        val vision = Prefs.visionActive
        val sinceMotion = now - lastMotionAt
        if (vision) {
            if (sinceMotion < max(speed.settleMs, 350L)) return
        } else if (sinceMotion < speed.settleMs && now - lastOcrAt < speed.scrollOcrMs) {
            return   // still scrolling: only re-scan every scrollOcrMs
        }
        val bmp = try { ImageUtil.toBitmap(img, capW, capH) } catch (e: Exception) { return }
        val still = sinceMotion >= 400      // page isn't moving: safe to read text right at the screen edges
        dirty = false
        ocrBusy = true
        lastOcrAt = now
        val gen = generation
        val capOffset = offset
        val source = Languages.byCode(Prefs.sourceLang)
        val tgt = Prefs.targetLang
        setBusy()
        scope.launch {
            try {
                if (vision) {
                    val items = hub.vision(bmp, source.code, tgt)
                    engine.post { onVision(gen, capOffset, items, bmp) }
                } else {
                    val res = ocr.recognize(bmp, source)
                    engine.post { onOcr(gen, capOffset, res, bmp, still) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                engine.post {
                    ocrBusy = false
                    bmp.recycle()
                    setBusy()
                    report(e)
                    if (gen == generation) { dirty = true; scheduleCheck(if (vision) 4000 else 1200) }
                }
            }
        }
    }

    private fun onOcr(gen: Int, capOffset: Float, res: OcrResult, bmp: Bitmap, still: Boolean) {
        ocrBusy = false
        if (gen != generation || !active) {
            bmp.recycle(); setBusy(); maybeStartOcr(SystemClock.uptimeMillis()); return
        }
        val cjk = res.script == Script.JAPANESE || res.script == Script.CHINESE
        processBlocks(OcrEngine.mergeBlocks(res.blocks, cjk), res.script, capOffset, bmp, still, gen)

        // Small-text pass: when the page is standing still (page-format manga shrunk to fit the phone),
        // re-read it zoomed in 2x, tile by tile, to catch the small bubbles the first pass missed.
        val key = "$gen:${capOffset.toInt()}"
        if (still && Prefs.boostSmallText && key != lastBoostKey) {
            lastBoostKey = key
            ocrBusy = true
            setBusy()
            scope.launch {
                val extra = try { ocr.recognizeTiles(bmp, res.script) } catch (e: CancellationException) { throw e } catch (e: Throwable) { emptyList() }
                engine.post {
                    ocrBusy = false
                    if (gen == generation && active) processBlocks(OcrEngine.mergeBlocks(extra, cjk), res.script, capOffset, bmp, true, gen)
                    bmp.recycle()
                    setBusy()
                    maybeStartOcr(SystemClock.uptimeMillis())
                }
            }
            return
        }
        bmp.recycle()
        setBusy()
        maybeStartOcr(SystemClock.uptimeMillis())
    }

    private fun processBlocks(blocks: List<OcrBlock>, script: Script, capOffset: Float, bmp: Bitmap, still: Boolean, gen: Int) {
        val fresh = ArrayList<TextBox>()
        val crops = ArrayList<Bitmap>()
        val wantCrops = hub.wantsImages
        for (b in blocks) {
            val text = b.text.trim()
            if (!meaningful(text, script, wantCrops)) continue
            val box = accept(b.rect, text, capOffset, bmp, b.lineSize / capScale, still) ?: continue
            boxes += box          // add immediately so overlapping blocks in this same batch are skipped
            fresh += box
            if (wantCrops) crops += crop(bmp, b.rect)
        }
        if (fresh.isNotEmpty()) translate(fresh, gen, script, if (wantCrops) crops else null)
    }

    private fun onVision(gen: Int, capOffset: Float, items: List<VisionItem>, bmp: Bitmap) {
        ocrBusy = false
        if (gen != generation || !active) {
            bmp.recycle(); setBusy(); maybeStartOcr(SystemClock.uptimeMillis()); return
        }
        var added = false
        for (item in items) {
            if (item.translation.equals(item.text.trim(), ignoreCase = true)) continue
            val lineGuess = (item.rect.height() / capScale / max(1, item.translation.length / 18 + 1)).coerceIn(14f, 60f)
            val box = accept(item.rect, item.text.ifBlank { item.translation }, capOffset, bmp, lineGuess, true) ?: continue
            box.translation = item.translation
            TextFit.fit(ctx, box, item.translation, screenW)
            boxes += box
            added = true
        }
        bmp.recycle()
        if (added) push()
        setBusy()
        maybeStartOcr(SystemClock.uptimeMillis())
    }

    /** Filters a detected region and turns it into a [TextBox] in content coordinates, or null. */
    private fun accept(capRect: Rect, text: String, capOffset: Float, bmp: Bitmap, lineSize: Float, still: Boolean): TextBox? {
        // While scrolling, text touching the top/bottom edge is probably cut off - wait for it to come fully
        // into view. On a still page (page-format manga) accept it: it won't move.
        val edge = if (still) 2 else (capH * 0.025f).toInt()
        if (capRect.top < edge || capRect.bottom > capH - edge) return null
        if (capRect.height() < 6 || capRect.width() < 6) return null
        val s = 1f / capScale
        val screen = RectF(capRect.left * s, capRect.top * s, capRect.right * s, capRect.bottom * s)
        if (Prefs.skipStatusBar && screen.top < statusBarPx) return null
        button.screenRect?.let { if (RectF.intersects(screen, RectF(it))) return null }
        val content = RectF(screen).apply { offset(0f, -capOffset) }
        if (overlapsExisting(content)) return null
        if (isOurOwnText(text)) return null
        val (bg, fg) = Colors.pick(bmp, capRect, Prefs.bubbleStyle)
        return TextBox(content, text, lineSize, bg, fg)
    }

    /** Cuts one bubble out of the screenshot (with a little margin) for the AI to read. */
    private fun crop(bmp: Bitmap, r: Rect): Bitmap {
        val pad = 6
        val l = (r.left - pad).coerceIn(0, bmp.width - 1)
        val t = (r.top - pad).coerceIn(0, bmp.height - 1)
        val w = (r.right + pad).coerceIn(l + 1, bmp.width) - l
        val h = (r.bottom + pad).coerceIn(t + 1, bmp.height) - t
        return Bitmap.createBitmap(bmp, l, t, w, h)
    }

    private fun meaningful(text: String, script: Script, aiReadsImage: Boolean): Boolean {
        val letters = text.count { it.isLetter() }
        if (script == Script.OTHER) {
            // On-device OCR can't read this script, so its text is junk; the AI reads the picture instead.
            return aiReadsImage && text.count { !it.isWhitespace() } >= 2
        }
        if (letters == 0) return false
        return when (script) {
            Script.KOREAN, Script.JAPANESE, Script.CHINESE, Script.DEVANAGARI ->
                Languages.nativeCount(text, script) >= 1        // ignores watermarks, UI and our own overlay text
            else -> letters >= 2
        }
    }

    /**
     * True when [r] is a bubble we already handle. Compared against each box's original text area (tight),
     * and against its enlarged drawn box only when that box almost fully covers [r] - so a widened
     * translation next to a small neighbouring bubble no longer hides that neighbour.
     */
    private fun overlapsExisting(r: RectF): Boolean {
        val area = r.width() * r.height()
        if (area <= 0f) return true
        for (b in boxes) {
            if (inter(r, b.rect) > minOf(area, b.rect.width() * b.rect.height()) * 0.25f) return true
            if (b.layout != null && inter(r, b.drawRect) > area * 0.7f) return true
        }
        return false
    }

    private fun inter(a: RectF, o: RectF): Float {
        val iw = minOf(a.right, o.right) - maxOf(a.left, o.left)
        val ih = minOf(a.bottom, o.bottom) - maxOf(a.top, o.top)
        return if (iw <= 0 || ih <= 0) 0f else iw * ih
    }

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    private fun isOurOwnText(text: String): Boolean {
        val n = norm(text)
        if (n.length < 3) return false
        return boxes.any { b -> b.translation?.let { t -> norm(t).contains(n) } == true }
    }

    // ------------------------------------------------------------------ translation

    private fun translate(list: List<TextBox>, gen: Int, script: Script, crops: List<Bitmap>?) {
        val src = Prefs.sourceLang
        val tgt = Prefs.targetLang
        val texts = list.map { it.source }
        // AI is slower: show Google's answer right away (only when OCR could actually read the text),
        // then swap in the AI's version when it arrives.
        val preview = Prefs.engine == Engine.AI && Prefs.instantPreview && script != Script.OTHER
        pendingTranslations++
        setBusy()
        if (preview) scope.launch {
            val r = runCatching { hub.preview(texts, src, tgt, script) }.getOrNull() ?: return@launch
            engine.post {
                if (gen != generation) return@post
                var changed = false
                list.forEachIndexed { i, b ->
                    val t = r.getOrNull(i).orEmpty().trim()
                    if (!b.final && b in boxes && t.isNotEmpty() && norm(t) != norm(b.source)) {
                        b.translation = t
                        TextFit.fit(ctx, b, t, screenW)
                        changed = true
                    }
                }
                if (changed) push()
            }
        }
        scope.launch {
            val result = try {
                runCatching { hub.translate(texts, src, tgt, script, crops) }
            } finally {
                crops?.forEach { it.recycle() }
            }
            if (result.exceptionOrNull() is CancellationException) return@launch
            engine.post {
                pendingTranslations--
                if (gen == generation) {
                    result.onSuccess { tr ->
                        list.forEachIndexed { i, b ->
                            val t = tr.getOrNull(i).orEmpty().trim()
                            b.final = true
                            if (t.isEmpty() || norm(t) == norm(b.source)) {
                                if (b.layout == null) boxes.remove(b)   // keep a preview if we already show one
                            } else {
                                b.translation = t
                                TextFit.fit(ctx, b, t, screenW)
                            }
                        }
                    }.onFailure { e ->
                        // Keep boxes that already show a preview; drop the rest so they're retried.
                        boxes.removeAll(list.filter { it.layout == null }.toSet())
                        list.forEach { it.final = true }
                        report(e)
                        dirty = true
                        scheduleCheck(2500)
                    }
                    push()
                }
                setBusy()
            }
        }
    }

    // ------------------------------------------------------------------ state helpers

    private fun prune() {
        val before = boxes.size
        boxes.removeAll { it.drawRect.bottom + offset < -screenH * 0.4f || it.drawRect.top + offset > screenH * 1.4f }
        if (boxes.size != before) push()
    }

    private fun clearBoxes() {
        generation++
        if (boxes.isNotEmpty()) {
            boxes.clear()
            push()
        }
    }

    private fun resetState() {
        generation++
        boxes.clear()
        prev = null
        offset = 0f
        lastDyScreen = 0f
        dirty = true
        hiddenForScroll = false
        lastMotionAt = SystemClock.uptimeMillis()
        main.post {
            overlay.setBoxes(emptyList())
            overlay.setOffset(0f)
            overlay.setHidden(false)
        }
    }

    private fun push() {
        val snap = boxes.mapNotNull { b -> b.layout?.let { RenderBox(RectF(b.drawRect), it, b.bg, b.bornAt) } }
        main.post { overlay.setBoxes(snap) }
    }

    private fun setBusy() {
        val busy = active && (ocrBusy || pendingTranslations > 0)
        main.post { button.setBusy(busy) }
    }

    private fun report(e: Throwable) {
        val now = SystemClock.uptimeMillis()
        if (now - lastErrorAt < 8000) return
        lastErrorAt = now
        val msg = e.message?.take(140) ?: e.javaClass.simpleName
        main.post { Toast.makeText(ctx, "Bubble Translate: $msg", Toast.LENGTH_LONG).show() }
    }
}
