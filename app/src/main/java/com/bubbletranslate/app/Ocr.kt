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
    private var passes = 0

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
        passes = 0
    }

    fun close() = synchronized(clients) {
        clients.values.forEach { runCatching { it.close() } }
        clients.clear()
    }

    suspend fun recognize(bmp: Bitmap, source: Lang): OcrResult = coroutineScope {
        val image = InputImage.fromBitmap(bmp, 0)

        if (source.code != "auto" && source.script != Script.OTHER) {
            val t = client(source.script).process(image).await()
            return@coroutineScope OcrResult(toBlocks(t, source.script), source.script)
        }

        passes++
        val current = autoScript
        if (current != null && passes % 20 != 0) {
            val t = client(current).process(image).await()
            val native = Languages.nativeCount(t.text, current)
            val looksRight = current == Script.LATIN || native >= 2 || t.text.length < 6
            if (looksRight) return@coroutineScope OcrResult(toBlocks(t, current), current)
            // Lots of text but none in the expected script -> probe again below.
        }

        val ko = async { client(Script.KOREAN).process(image).await() }
        val ja = async { client(Script.JAPANESE).process(image).await() }
        val zh = async { client(Script.CHINESE).process(image).await() }
        val k = ko.await()
        val j = ja.await()
        val c = zh.await()
        val hangul = k.text.count(Languages::isHangul)
        val kana = j.text.count(Languages::isKana)
        val han = c.text.count(Languages::isHan)

        val (script, text) = when {
            hangul >= 2 && hangul >= kana -> Script.KOREAN to k
            kana >= 2 -> Script.JAPANESE to j
            han >= 2 -> Script.CHINESE to c
            else -> Script.LATIN to j
        }
        if (hangul + kana + han >= 2 || j.text.length >= 12) autoScript = script
        OcrResult(toBlocks(text, script), script)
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
