package com.bubbletranslate.app

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.tasks.await

/** One bubble/paragraph of text in capture-pixel coordinates. */
data class OcrBlock(
    val rect: Rect,
    val text: String,
    /** Height of one line (or width of one column for vertical text). */
    val lineSize: Float,
    val vertical: Boolean,
)

data class OcrResult(val blocks: List<OcrBlock>, val script: Script)

/**
 * Wraps ML Kit's script-specific recognizers. In auto mode it probes Korean / Japanese / Chinese
 * once, then sticks with the winner (re-checking occasionally) so every scan costs a single pass.
 */
class OcrEngine {
    private val clients = HashMap<Script, TextRecognizer>()

    @Volatile
    private var autoScript: Script? = null
    private var misses = 0

    private fun client(s: Script): TextRecognizer = synchronized(clients) {
        clients.getOrPut(s) {
            when (s) {
                Script.KOREAN -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                Script.JAPANESE -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
                Script.CHINESE -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                Script.DEVANAGARI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
                else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            }
        }
    }

    fun resetAuto() {
        autoScript = null
        misses = 0
    }

    /** Loads the OCR model in the background so the first real scan isn't slow. */
    suspend fun warmUp(source: Lang) {
        val tiny = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val scripts = if (source.code == "auto") listOf(Script.KOREAN, Script.JAPANESE, Script.CHINESE, Script.LATIN)
        else listOf(if (source.script == Script.OTHER) Script.LATIN else source.script)
        scripts.forEach { runCatching { client(it).process(InputImage.fromBitmap(tiny, 0)).await() } }
        tiny.recycle()
    }

    fun close() = synchronized(clients) {
        clients.values.forEach { runCatching { it.close() } }
        clients.clear()
    }

    suspend fun recognize(bmp: Bitmap, source: Lang): OcrResult = coroutineScope {
        val image = InputImage.fromBitmap(bmp, 0)

        if (source.code != "auto") {
            if (source.script == Script.OTHER) {
                // No on-device reader for this script (Arabic, Thai, Cyrillic...): use the Latin model only to
                // find where the text is. The AI then reads each bubble picture itself.
                val t = client(Script.LATIN).process(image).await()
                return@coroutineScope OcrResult(toBlocks(t, Script.OTHER), Script.OTHER)
            }
            val t = client(source.script).process(image).await()
            return@coroutineScope OcrResult(toBlocks(t, source.script), source.script)
        }

        val current = autoScript
        if (current != null) {
            val t = client(current).process(image).await()
            val looksRight = current == Script.LATIN || t.text.count { it.isLetter() } < 8 || share(t.text, current) >= 0.35f
            misses = if (looksRight) 0 else misses + 1
            // Re-detect only after a few frames that clearly don't match (keeps every normal scan to 1 pass).
            if (misses < 3) return@coroutineScope OcrResult(toBlocks(t, current), current)
            misses = 0
        }

        // Probe: run every reader once and pick the script that makes up most of what it read.
        // Ratios, not raw counts: a Vietnamese page can produce a few stray "Chinese" characters.
        val ko = async { client(Script.KOREAN).process(image).await() }
        val ja = async { client(Script.JAPANESE).process(image).await() }
        val zh = async { client(Script.CHINESE).process(image).await() }
        val la = async { client(Script.LATIN).process(image).await() }
        val k = ko.await(); val j = ja.await(); val c = zh.await(); val l = la.await()

        val hangul = k.text.count(Languages::isHangul)
        val kana = j.text.count(Languages::isKana)
        val han = c.text.count(Languages::isHan)
        val kShare = share(k.text, Script.KOREAN)
        val jShare = share(j.text, Script.JAPANESE)
        val cShare = share(c.text, Script.CHINESE)

        val script = when {
            hangul >= 4 && kShare >= 0.4f && kShare >= jShare && kShare >= cShare -> Script.KOREAN
            kana >= 3 && jShare >= 0.4f -> Script.JAPANESE
            han >= 4 && cShare >= 0.5f -> Script.CHINESE
            else -> Script.LATIN
        }
        val totalLetters = l.text.count { it.isLetter() } + hangul + kana + han
        if (totalLetters >= 15) autoScript = script        // only lock once there was enough text to judge
        val text = when (script) {
            Script.KOREAN -> k
            Script.JAPANESE -> j
            Script.CHINESE -> c
            else -> l
        }
        OcrResult(toBlocks(text, script), script)
    }

    /**
     * Reads the frame zoomed in 1.8x, in 4 overlapping tiles. ML Kit misses text that is only ~10 px tall
     * (a whole manga page shrunk onto a phone screen); zoomed in it becomes readable.
     * Returns blocks in full-frame coordinates. Blocks cut by an inner tile seam are dropped (the
     * overlapping neighbour tile sees them whole).
     */
    suspend fun recognizeTiles(bmp: Bitmap, script: Script): List<OcrBlock> {
        val s = if (script == Script.OTHER) Script.LATIN else script
        val recognizer = client(s)
        val w = bmp.width; val h = bmp.height
        val ox = (w * 0.12f).toInt(); val oy = (h * 0.08f).toInt()
        val tw = w / 2 + ox; val th = h / 2 + oy
        val out = ArrayList<OcrBlock>()
        for (row in 0..1) for (col in 0..1) {
            val x = if (col == 0) 0 else w - tw
            val y = if (row == 0) 0 else h - th
            val tile = Bitmap.createBitmap(bmp, x, y, tw, th)
            val big = Bitmap.createScaledBitmap(tile, (tw * ZOOM).toInt(), (th * ZOOM).toInt(), true)
            tile.recycle()
            val text = try { recognizer.process(InputImage.fromBitmap(big, 0)).await() } finally { big.recycle() }
            for (b in toBlocks(text, script)) {
                val r = Rect(x + (b.rect.left / ZOOM).toInt(), y + (b.rect.top / ZOOM).toInt(), x + (b.rect.right / ZOOM).toInt(), y + (b.rect.bottom / ZOOM).toInt())
                val seam = 3
                val cutRight = col == 0 && r.right >= x + tw - seam
                val cutLeft = col == 1 && r.left <= x + seam
                val cutBottom = row == 0 && r.bottom >= y + th - seam
                val cutTop = row == 1 && r.top <= y + seam
                if (cutRight || cutLeft || cutBottom || cutTop) continue
                // Same bubble seen by two overlapping tiles: keep one.
                if (out.any { o -> overlapShare(o.rect, r) > 0.5f }) continue
                out += OcrBlock(r, b.text, b.lineSize / ZOOM, b.vertical)
            }
        }
        return out
    }

    private fun overlapShare(a: Rect, b: Rect): Float {
        val iw = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val ih = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (iw <= 0 || ih <= 0) return 0f
        val minArea = minOf(a.width() * a.height(), b.width() * b.height()).coerceAtLeast(1)
        return iw.toFloat() * ih / minArea
    }

    /** Fraction of the letters in [text] that belong to [script]. */
    private fun share(text: String, script: Script): Float {
        val letters = text.count { it.isLetter() }
        if (letters == 0) return 0f
        return Languages.nativeCount(text, script).toFloat() / letters
    }

    private fun toBlocks(t: Text, script: Script): List<OcrBlock> {
        val cjk = script == Script.JAPANESE || script == Script.CHINESE
        val out = ArrayList<OcrBlock>()
        for (block in t.textBlocks) {
            val box = block.boundingBox ?: continue
            val lines = block.lines.filter { it.boundingBox != null && it.text.isNotBlank() }
            if (lines.isEmpty()) continue
            val verticalLines = lines.count { val b = it.boundingBox!!; b.height() > b.width() * 1.5f && it.text.length > 1 }
            val vertical = cjk && verticalLines * 2 > lines.size
            val ordered = if (vertical) lines.sortedByDescending { it.boundingBox!!.centerX() }
            else lines.sortedBy { it.boundingBox!!.top }
            val sizes = lines.map { val b = it.boundingBox!!; if (vertical) b.width() else b.height() }.sorted()
            val lineSize = sizes[sizes.size / 2].toFloat()
            out += OcrBlock(Rect(box), joinLines(ordered.map { it.text.trim() }, cjk), lineSize, vertical)
        }
        return out
    }

    companion object {
        private const val ZOOM = 1.8f

        fun joinLines(lines: List<String>, cjk: Boolean): String {
            val sb = StringBuilder()
            for (l in lines) {
                if (l.isEmpty()) continue
                if (sb.isEmpty()) { sb.append(l); continue }
                if (cjk) sb.append(l)
                else if (sb.endsWith("-") && sb.length > 1 && sb[sb.length - 2].isLetter()) {
                    sb.setLength(sb.length - 1); sb.append(l)
                } else sb.append(' ').append(l)
            }
            return sb.toString()
        }

        /** Joins blocks ML Kit split apart even though they belong to the same speech bubble. */
        fun mergeBlocks(input: List<OcrBlock>, cjk: Boolean): List<OcrBlock> {
            val list = input.toMutableList()
            var merged = true
            while (merged) {
                merged = false
                loop@ for (i in list.indices) {
                    for (j in i + 1 until list.size) {
                        if (shouldMerge(list[i], list[j])) {
                            list[i] = combine(list[i], list[j], cjk)
                            list.removeAt(j)
                            merged = true
                            break@loop
                        }
                    }
                }
            }
            return list
        }

        private fun shouldMerge(a: OcrBlock, b: OcrBlock): Boolean {
            if (a.vertical != b.vertical) return false
            val ratio = maxOf(a.lineSize, b.lineSize) / maxOf(1f, minOf(a.lineSize, b.lineSize))
            if (ratio > 1.7f) return false
            val ls = maxOf(a.lineSize, b.lineSize)
            return if (!a.vertical) {
                val gap = maxOf(a.rect.top, b.rect.top) - minOf(a.rect.bottom, b.rect.bottom)
                val overlap = minOf(a.rect.right, b.rect.right) - maxOf(a.rect.left, b.rect.left)
                gap < ls * 0.75f && overlap > minOf(a.rect.width(), b.rect.width()) * 0.3f
            } else {
                val gap = maxOf(a.rect.left, b.rect.left) - minOf(a.rect.right, b.rect.right)
                val overlap = minOf(a.rect.bottom, b.rect.bottom) - maxOf(a.rect.top, b.rect.top)
                gap < ls * 0.75f && overlap > minOf(a.rect.height(), b.rect.height()) * 0.3f
            }
        }

        private fun combine(a: OcrBlock, b: OcrBlock, cjk: Boolean): OcrBlock {
            val first: OcrBlock
            val second: OcrBlock
            if (a.vertical) {
                if (a.rect.centerX() >= b.rect.centerX()) { first = a; second = b } else { first = b; second = a }
            } else {
                if (a.rect.top <= b.rect.top) { first = a; second = b } else { first = b; second = a }
            }
            val r = Rect(first.rect).apply { union(second.rect) }
            return OcrBlock(r, joinLines(listOf(first.text, second.text), cjk), (a.lineSize + b.lineSize) / 2f, a.vertical)
        }
    }
}
