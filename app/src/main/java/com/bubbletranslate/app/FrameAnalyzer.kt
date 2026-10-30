package com.bubbletranslate.app

import android.graphics.Rect
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A cheap "fingerprint" of a frame: mean brightness of every pixel row, split into 4 vertical bands.
 * Comparing two fingerprints at different vertical shifts tells us how far the page scrolled,
 * so translation boxes can follow the content instead of being thrown away and re-OCR'd.
 */
class FrameProfile(
    val width: Int,
    val height: Int,
    val y0: Int,
    val rows: Int,
    val values: FloatArray,
    /** true = this cell is covered by one of our own overlay boxes (ignore for change detection). */
    val mask: BooleanArray,
    val textured: Boolean,
    val texturedMasked: Boolean,
)

sealed class Motion {
    object Still : Motion()
    /** Content moved down by [dy] capture pixels (negative = user scrolled down the page). */
    class Scroll(val dy: Int) : Motion()
    object Minor : Motion()
    object Change : Motion()
}

object FrameAnalyzer {
    private const val B = 4
    private const val STILL = 1.0f
    private const val MATCH = 3.0f
    private const val MINOR = 7.0f

    fun compute(
        buf: ByteBuffer, w: Int, h: Int, rowStride: Int, pixelStride: Int, masks: List<Rect>,
    ): FrameProfile {
        val y0 = (h * 0.06f).toInt()
        val y1 = (h * 0.94f).toInt()
        val rows = y1 - y0
        val values = FloatArray(rows * B)
        val mask = BooleanArray(rows * B)
        val bandW = w / B
        val stepX = max(3, bandW / 24)
        val limit = buf.limit()
        for (r in 0 until rows) {
            val rowBase = (y0 + r) * rowStride
            for (b in 0 until B) {
                var sum = 0
                var n = 0
                var x = b * bandW + stepX / 2
                val xe = (b + 1) * bandW
                while (x < xe) {
                    val i = rowBase + x * pixelStride
                    if (i + 2 >= limit) break
                    val rr = buf.get(i).toInt() and 0xff
                    val gg = buf.get(i + 1).toInt() and 0xff
                    val bb = buf.get(i + 2).toInt() and 0xff
                    sum += (rr * 77 + gg * 150 + bb * 29) shr 8
                    n++
                    x += stepX
                }
                values[r * B + b] = if (n == 0) 0f else sum.toFloat() / n
            }
        }
        for (m in masks) {
            val ra = max(0, m.top - y0)
            val rb = min(rows, m.bottom - y0)
            if (ra >= rb || bandW <= 0) continue
            val ba = max(0, m.left / bandW)
            val bb = min(B - 1, max(0, m.right - 1) / bandW)
            if (ba > bb) continue
            for (r in ra until rb) for (b in ba..bb) mask[r * B + b] = true
        }
        return FrameProfile(w, h, y0, rows, values, mask, std(values, null) > 3f, std(values, mask) > 3f)
    }

    private fun std(v: FloatArray, mask: BooleanArray?): Float {
        var s = 0.0
        var s2 = 0.0
        var n = 0
        for (i in v.indices) {
            if (mask != null && mask[i]) continue
            s += v[i]; s2 += v[i] * v[i]; n++
        }
        if (n < 16) return 0f
        val mean = s / n
        return sqrt(max(0.0, s2 / n - mean * mean)).toFloat()
    }

    /** Mean absolute difference when [cur] row r is compared with [prev] row r - s. */
    private fun cost(prev: FrameProfile, cur: FrameProfile, s: Int, step: Int, useMask: Boolean): Float {
        val rows = cur.rows
        val start = max(0, s)
        val end = min(rows, rows + s)
        if (end - start < rows / 3) return Float.MAX_VALUE
        var sum = 0f
        var n = 0
        var r = start
        while (r < end) {
            val cr = r * B
            val pr = (r - s) * B
            for (b in 0 until B) {
                if (useMask && (cur.mask[cr + b] || prev.mask[pr + b])) continue
                sum += abs(cur.values[cr + b] - prev.values[pr + b])
                n++
            }
            r += step
        }
        val minN = ((end - start) / step) * B / 4
        return if (n < max(8, minN)) Float.MAX_VALUE else sum / n
    }

    private fun search(prev: FrameProfile, cur: FrameProfile, useMask: Boolean): Pair<Int, Float> {
        val maxShift = (cur.rows * 0.6f).toInt()
        var bestS = 0
        var best = Float.MAX_VALUE
        var s = -maxShift
        while (s <= maxShift) {
            if (s != 0) {
                val c = cost(prev, cur, s, 4, useMask)
                if (c < best) { best = c; bestS = s }
            }
            s += 4
        }
        if (best == Float.MAX_VALUE) return 0 to best
        val coarse = bestS
        for (f in coarse - 4..coarse + 4) {
            if (f == 0) continue
            val c = cost(prev, cur, f, 2, useMask)
            if (c <= best) { best = c; bestS = f }
        }
        return bestS to best
    }

    fun classify(prev: FrameProfile, cur: FrameProfile): Motion {
        if (prev.rows != cur.rows || prev.width != cur.width) return Motion.Change
        val d0u = cost(prev, cur, 0, 2, false)
        if (d0u < STILL) return Motion.Still
        val d0m = cost(prev, cur, 0, 2, true)

        // 1) Real content (our boxes masked out) moved?
        if (d0m >= STILL && cur.texturedMasked) {
            val (s, c) = search(prev, cur, true)
            if (s != 0 && c < MATCH && c < d0m * 0.4f) return Motion.Scroll(s)
        }
        // 2) Whole frame (including our boxes) moved cleanly? Handles blank gutters in webtoons.
        if (cur.textured) {
            val (s, c) = search(prev, cur, false)
            if (s != 0 && c < STILL * 1.6f && c < d0u * 0.4f) return Motion.Scroll(s)
        }
        if (d0m < STILL || d0m == Float.MAX_VALUE) return Motion.Still   // only our overlay changed
        return if (d0m < MINOR) Motion.Minor else Motion.Change
    }
}
