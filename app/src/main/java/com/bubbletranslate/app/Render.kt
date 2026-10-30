package com.bubbletranslate.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.text.LineBreaker
import android.media.Image
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A detected text region. [rect] is in "content" coordinates: screen y minus the scroll offset at detection. */
class TextBox(
    val rect: RectF,
    val source: String,
    val lineSize: Float,
    val bg: Int,
    val fg: Int,
) {
    var translation: String? = null
    /** True once the final (non-preview) translation has arrived. */
    var final: Boolean = false
    var drawRect: RectF = RectF(rect)
    var layout: StaticLayout? = null
    var bornAt: Long = 0L
}

/** Immutable snapshot handed to the UI thread for drawing. */
class RenderBox(val rect: RectF, val layout: StaticLayout, val bg: Int, val bornAt: Long)

object ImageUtil {
    private var scratch: ByteBuffer? = null

    /** Copies an RGBA_8888 [Image] into a Bitmap, handling row padding. */
    fun toBitmap(img: Image, w: Int, h: Int): Bitmap {
        val plane = img.planes[0]
        val src = plane.buffer
        val ps = plane.pixelStride
        val rs = plane.rowStride
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val need = w * h * 4
        if (ps == 4 && rs == w * 4 && src.capacity() >= need) {
            src.rewind()
            bmp.copyPixelsFromBuffer(src)
            src.rewind()
            return bmp
        }
        var out = scratch
        if (out == null || out.capacity() < need) {
            out = ByteBuffer.allocateDirect(need).order(ByteOrder.nativeOrder())
            scratch = out
        }
        out!!.clear()
        val row = ByteArray(w * 4)
        val dup = src.duplicate()
        for (y in 0 until h) {
            dup.position(y * rs)
            if (ps == 4) {
                dup.get(row, 0, minOf(w * 4, dup.remaining()))
            } else {
                for (x in 0 until w) {
                    val i = y * rs + x * ps
                    row[x * 4] = src.get(i); row[x * 4 + 1] = src.get(i + 1)
                    row[x * 4 + 2] = src.get(i + 2); row[x * 4 + 3] = src.get(i + 3)
                }
            }
            out.put(row)
        }
        out.flip()
        bmp.copyPixelsFromBuffer(out)
        return bmp
    }
}

object Colors {
    private const val INK = 0xFF141414.toInt()
    private const val PAPER = 0xFFF9F9F9.toInt()

    fun pick(bmp: Bitmap, r: Rect, style: BubbleStyle): Pair<Int, Int> = when (style) {
        BubbleStyle.LIGHT -> Color.WHITE to INK
        BubbleStyle.DARK -> 0xFF1C1C1F.toInt() to PAPER
        BubbleStyle.AUTO -> {
            val bg = sampleBackground(bmp, r)
            bg to if (lum(bg) > 140) INK else PAPER
        }
    }

    private fun lum(c: Int) = (Color.red(c) * 77 + Color.green(c) * 150 + Color.blue(c) * 29) shr 8

    /** Samples a ring just outside the text block (the bubble's paper) and takes a robust average. */
    private fun sampleBackground(bmp: Bitmap, r: Rect): Int {
        val pad = 4
        val l = (r.left - pad).coerceIn(0, bmp.width - 1)
        val t = (r.top - pad).coerceIn(0, bmp.height - 1)
        val rr = (r.right + pad).coerceIn(0, bmp.width - 1)
        val b = (r.bottom + pad).coerceIn(0, bmp.height - 1)
        val samples = ArrayList<Int>(64)
        val n = 14
        for (i in 0..n) {
            val x = l + (rr - l) * i / n
            val y = t + (b - t) * i / n
            samples += bmp.getPixel(x, t); samples += bmp.getPixel(x, b)
            samples += bmp.getPixel(l, y); samples += bmp.getPixel(rr, y)
        }
        samples.sortBy { lum(it) }
        // Use the middle-to-bright half: text strokes poking out are dark outliers.
        val from = samples.size * 2 / 5
        val to = samples.size * 9 / 10
        var sr = 0; var sg = 0; var sb = 0; var cnt = 0
        for (i in from until to) {
            val c = samples[i]
            sr += Color.red(c); sg += Color.green(c); sb += Color.blue(c); cnt++
        }
        if (cnt == 0) return Color.WHITE
        return Color.rgb(sr / cnt, sg / cnt, sb / cnt)
    }
}

/** Finds the largest font size that fits the translation inside (an enlarged copy of) the bubble. */
object TextFit {
    private val face: Typeface = Typeface.create(Typeface.DEFAULT, 600, false)

    fun padding(ctx: Context) = 4f * ctx.resources.displayMetrics.density

    fun fit(ctx: Context, box: TextBox, text: String, screenW: Int) {
        val firstTime = box.layout == null
        val dm = ctx.resources.displayMetrics
        val scale = Prefs.textScale
        val pad = padding(ctx)
        val minPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10f, dm) * scale
        val capPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 24f, dm) * scale
        val maxPx = minOf(capPx, maxOf(minPx * 1.2f, box.lineSize * 1.05f * scale))
        val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { typeface = face; color = box.fg }
        val longestWord = text.split(' ', '\n').maxByOrNull { it.length } ?: text

        val r = RectF(box.rect).apply { inset(-pad, -pad) }
        var size = -1f
        for (attempt in 0 until 4) {
            val w = (r.width() - 2 * pad).toInt().coerceAtLeast(8)
            val h = r.height() - 2 * pad
            val s = largestFitting(text, longestWord, paint, w, h, minPx * 0.8f, maxPx)
            if (s >= minPx || (s > 0 && attempt == 3)) { size = s; break }
            // Too cramped: grow the box (mostly sideways - translated text is usually wider than CJK).
            val growW = r.width() * 0.18f
            val growH = r.height() * 0.08f
            r.left = maxOf(2f, r.left - growW)
            r.right = minOf(screenW - 2f, r.right + growW)
            r.top -= growH
            r.bottom += growH
        }
        if (size <= 0f) size = minPx * 0.8f
        paint.textSize = size
        val w = (r.width() - 2 * pad).toInt().coerceAtLeast(8)
        val layout = make(text, paint, w)
        val needH = layout.height + 2 * pad
        if (needH > r.height()) {
            val extra = (needH - r.height()) / 2f
            r.top -= extra
            r.bottom += extra
        }
        box.drawRect = r
        box.layout = layout
        if (firstTime) box.bornAt = SystemClock.uptimeMillis()   // fade in once; preview -> final swaps instantly
    }

    private fun largestFitting(
        text: String, word: String, paint: TextPaint, w: Int, h: Float, lo0: Float, hi0: Float,
    ): Float {
        fun fits(s: Float): Boolean {
            paint.textSize = s
            if (paint.measureText(word) > w) return false
            return make(text, paint, w).height <= h
        }
        if (!fits(lo0)) return -1f
        if (fits(hi0)) return hi0
        var lo = lo0
        var hi = hi0
        repeat(7) {
            val mid = (lo + hi) / 2f
            if (fits(mid)) lo = mid else hi = mid
        }
        return lo
    }

    private fun make(text: String, paint: TextPaint, w: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, TextPaint(paint), w)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(0f, 0.98f)
            .setBreakStrategy(LineBreaker.BREAK_STRATEGY_BALANCED)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NORMAL)
            .build()
}
