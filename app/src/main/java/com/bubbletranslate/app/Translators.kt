package com.bubbletranslate.app

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Base64
import android.util.LruCache
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object Http {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
    val JSON = "application/json; charset=utf-8".toMediaType()

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    fun execute(req: Request): String = client.newCall(req).execute().use { r ->
        val body = r.body?.string().orEmpty()
        if (!r.isSuccessful) {
            val msg = runCatching { JSONObject(body).optJSONObject("error")?.optString("message") }.getOrNull()
            throw IOException("HTTP ${r.code}: ${msg?.takeIf { it.isNotBlank() } ?: body.take(160)}")
        }
        body
    }
}

data class VisionItem(val rect: Rect, val text: String, val translation: String)

/** Routes to the selected engine and caches results so revisiting a chapter is instant. */
/** The language Auto-detect has locked onto (null = not decided yet). Shown in the app. */
object Detected {
    internal val state = MutableStateFlow<String?>(null)
    val lang: StateFlow<String?> = state
}

class TranslatorHub {
    // ---- Auto-detect: figure out the exact language once, then lock it in ----
    private val langId by lazy {
        LanguageIdentification.getClient(LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.3f).build())
    }
    private val votes = HashMap<String, Int>()
    @Volatile private var locked: String? = null

    fun resetDetection() = synchronized(votes) {
        locked = null
        votes.clear()
        Detected.state.value = null
    }

    private fun lock(code: String) {
        locked = code
        Detected.state.value = code
    }

    private fun normalize(tag: String): String? = when {
        tag == "und" || tag.contains("-Latn") -> null
        tag.startsWith("zh") -> "zh-CN"
        tag == "fil" -> "tl"
        else -> tag.substringBefore('-')
    }

    /**
     * Source language to send to the translator when the user chose Auto.
     * CJK pages: the OCR script tells us the language reliably. Latin-alphabet pages (Vietnamese, Spanish...):
     * Google and DeepL detect the language themselves from the whole batch, which is more robust than guessing
     * from OCR text that may have lost its accents - so they get "auto". The on-device detector is only used to
     * show "Detected: ..." and to brief the AI / offline engine, and it needs 3 confident, agreeing samples.
     */
    private suspend fun autoSource(src: String, texts: List<String>, script: Script): String {
        if (src != "auto") return src
        Languages.googleCodeForScript(script)?.let { code ->
            if (locked != code) synchronized(votes) { votes.clear(); lock(code) }
            return code
        }
        if (script == Script.LATIN) {
            val joined = texts.joinToString(" ")
            if (joined.count { it.isLetter() } >= 20) {
                val top = runCatching { langId.identifyPossibleLanguages(joined).await().maxByOrNull { it.confidence } }.getOrNull()
                val code = top?.let { normalize(it.languageTag) }
                if (top != null && code != null && top.confidence >= 0.75f) synchronized(votes) {
                    if (code == locked) votes.clear() else {
                        val n = (votes[code] ?: 0) + 1
                        votes.clear(); votes[code] = n           // must be consecutive agreeing samples
                        if (n >= 3) { lock(code); votes.clear() }
                    }
                }
            }
        }
        return when (Prefs.engine) {
            Engine.GOOGLE, Engine.DEEPL -> "auto"
            else -> locked ?: "auto"
        }
    }

    private val cache = LruCache<String, String>(3000)
    private val google = GoogleFreeTranslator()
    private val deepl = DeepLTranslator()
    private val offline = MlKitTranslator()
    private val ai = AiTranslator()
    private val recent = ArrayDeque<Pair<String, String>>()

    /** Whether this request will send bubble pictures to the AI (needs crops from the caller). */
    val wantsImages: Boolean get() = Prefs.engine == Engine.AI && Prefs.aiReadImages

    /**
     * Translates [texts] (OCR output). When [crops] is given and the AI engine is set to read images,
     * the AI reads each bubble picture itself - this fixes OCR mistakes such as lost Vietnamese accents.
     */
    suspend fun translate(
        texts: List<String>, src: String, tgt: String, script: Script, crops: List<Bitmap>? = null,
    ): List<String> {
        val engine = Prefs.engine
        val useImages = engine == Engine.AI && Prefs.aiReadImages && crops != null && crops.size == texts.size
        val tag = when (engine) {
            Engine.AI -> "AI:${Prefs.aiProvider}:${Prefs.model(Prefs.aiProvider)}:$useImages"
            else -> engine.name
        }
        val hinted = autoSource(src, texts, script)
        return cached("$tag|$hinted|$tgt|", texts) { idx ->
            val req = idx.map { texts[it] }
            when (engine) {
                Engine.GOOGLE -> google.translate(req, hinted, tgt)
                Engine.DEEPL -> deepl.translate(req, hinted, tgt)
                Engine.OFFLINE -> offline.translate(req, hinted, tgt, script)
                Engine.AI -> if (useImages) ai.translateImages(idx.map { crops!![it] }, req, hinted, tgt, recentSnapshot())
                else ai.translate(req, hinted, tgt, recentSnapshot())
            }
        }
    }

    /** Fast Google result shown while a slower AI answer is on its way. */
    suspend fun preview(texts: List<String>, src: String, tgt: String, script: Script): List<String> {
        val hinted = hint(src, script)
        return cached("GOOGLE|$hinted|$tgt|", texts, rememberLines = false) { idx -> google.translate(idx.map { texts[it] }, hinted, tgt) }
    }

    /** Opens the HTTPS connections ahead of time so the first translation isn't slowed by TLS setup. */
    suspend fun prewarm() = withContext(Dispatchers.IO) {
        val hosts = mutableListOf("https://translate.googleapis.com/")
        if (Prefs.engine == Engine.DEEPL) hosts += "https://api-free.deepl.com/"
        if (Prefs.engine == Engine.AI) hosts += when (Prefs.aiProvider) {
            AiProvider.GEMINI -> "https://generativelanguage.googleapis.com/"
            AiProvider.OPENAI -> "https://api.openai.com/"
            AiProvider.CLAUDE -> "https://api.anthropic.com/"
            AiProvider.CUSTOM -> Prefs.customUrl
        }
        hosts.forEach { h -> runCatching { Http.client.newCall(Request.Builder().url(h).head().build()).execute().close() } }
    }

    // If the user picked Auto but OCR already knows the script, tell the translator: more accurate.
    private fun hint(src: String, script: Script) =
        if (src == "auto") Languages.googleCodeForScript(script) ?: src else src

    private suspend fun cached(
        prefix: String, texts: List<String>, rememberLines: Boolean = true, fetch: suspend (List<Int>) -> List<String>,
    ): List<String> {
        val out = arrayOfNulls<String>(texts.size)
        val missing = ArrayList<Int>()
        texts.forEachIndexed { i, t -> val c = cache.get(prefix + t); if (c != null) out[i] = c else missing += i }
        if (missing.isNotEmpty()) {
            val res = fetch(missing)
            missing.forEachIndexed { k, i ->
                val v = res.getOrNull(k)?.trim().orEmpty()
                out[i] = v
                if (v.isNotEmpty()) {
                    cache.put(prefix + texts[i], v)
                    if (rememberLines) remember(texts[i], v)
                }
            }
        }
        return out.map { it.orEmpty() }
    }

    suspend fun vision(bmp: Bitmap, src: String, tgt: String): List<VisionItem> = ai.vision(bmp, src, tgt)

    fun clearCache() = cache.evictAll()

    private fun remember(s: String, t: String) = synchronized(recent) {
        recent.addLast(s to t)
        while (recent.size > 12) recent.removeFirst()
    }

    private fun recentSnapshot(): List<Pair<String, String>> = synchronized(recent) { recent.toList() }

    fun close() = offline.close()
}

/** The free web endpoint used by Google Translate's own widgets. Fast, no key, best-effort. */
class GoogleFreeTranslator {
    suspend fun translate(texts: List<String>, src: String, tgt: String): List<String> = withContext(Dispatchers.IO) {
        val clean = texts.map { it.replace('\n', ' ') }
        val joined = runCatching { request(clean.joinToString("\n"), src, tgt).split("\n") }.getOrNull()
        if (joined != null && joined.size == clean.size) return@withContext joined.map { it.trim() }
        coroutineScope { clean.map { t -> async { request(t, src, tgt).trim() } }.awaitAll() }
    }

    private fun request(q: String, src: String, tgt: String): String {
        val base = "https://translate.googleapis.com/translate_a/single?client=gtx&dt=t&sl=${Http.enc(src)}&tl=${Http.enc(tgt)}"
        val req = if (q.length < 1200) {
            Request.Builder().url(base + "&q=" + Http.enc(q)).get().build()
        } else {
            Request.Builder().url(base).post(FormBody.Builder().add("q", q).build()).build()
        }
        val arr = JSONArray(Http.execute(req))
        val seg = arr.optJSONArray(0) ?: return ""
        val sb = StringBuilder()
        for (i in 0 until seg.length()) sb.append(seg.optJSONArray(i)?.optString(0).orEmpty())
        return sb.toString()
    }
}

/** DeepL API (free key: 500,000 characters a month). Very natural translations. */
class DeepLTranslator {
    private fun target(c: String) = when (c) {
        "en" -> "EN-US"
        "pt" -> "PT-BR"
        "zh-CN" -> "ZH-HANS"
        "zh-TW" -> "ZH-HANT"
        else -> c.substringBefore('-').uppercase()
    }

    suspend fun translate(texts: List<String>, src: String, tgt: String): List<String> = withContext(Dispatchers.IO) {
        val key = Prefs.deeplKey
        if (key.isBlank()) throw IOException("Add your DeepL API key in Bubble Translate")
        val host = if (key.endsWith(":fx")) "https://api-free.deepl.com" else "https://api.deepl.com"
        val body = JSONObject().put("text", JSONArray(texts)).put("target_lang", target(tgt))
        if (src != "auto") body.put("source_lang", src.substringBefore('-').uppercase())
        val res = JSONObject(
            Http.execute(
                Request.Builder().url("$host/v2/translate").header("Authorization", "DeepL-Auth-Key $key")
                    .post(body.toString().toRequestBody(Http.JSON)).build()
            )
        )
        val arr = res.optJSONArray("translations") ?: JSONArray()
        (0 until texts.size).map { arr.optJSONObject(it)?.optString("text").orEmpty() }
    }

    suspend fun test(tgt: String): String = translate(listOf("Lâu rồi không gặp! Dạo này cậu thế nào?"), "auto", tgt).first()
}

/** On-device ML Kit translation: works offline, models (~30 MB/language) download on first use. */
class MlKitTranslator {
    private val translators = HashMap<String, Translator>()
    private val langId by lazy { LanguageIdentification.getClient() }

    suspend fun translate(texts: List<String>, src: String, tgt: String, script: Script): List<String> {
        val t = Languages.mlkitCode(tgt) ?: throw IOException("Offline mode can't translate into this language")
        val s = resolveSource(texts, src, script) ?: throw IOException("Couldn't detect the source language")
        if (s == t) return texts
        val tr = synchronized(translators) {
            translators.getOrPut("$s>$t") {
                Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(s).setTargetLanguage(t).build())
            }
        }
        tr.downloadModelIfNeeded().await()
        return texts.map { tr.translate(it).await() }
    }

    private suspend fun resolveSource(texts: List<String>, src: String, script: Script): String? {
        if (src != "auto") return Languages.mlkitCode(src)
        Languages.googleCodeForScript(script)?.let { return Languages.mlkitCode(it) }
        val tag = langId.identifyLanguage(texts.joinToString(" ")).await()
        return if (tag == "und") null else Languages.mlkitCode(tag)
    }

    fun close() = synchronized(translators) {
        translators.values.forEach { runCatching { it.close() } }
        translators.clear()
    }
}

/** Bring-your-own-key AI translation: Gemini, OpenAI, Claude or any OpenAI-compatible server. */
class AiTranslator {
    companion object {
        private const val SYSTEM = "You are an expert scanlation translator for manga, manhwa and manhua, working inside a live " +
            "screen-overlay app. Inputs are OCR'd speech bubbles, narration boxes and captions; OCR may contain mistakes, " +
            "stray symbols or broken line breaks, so infer the intended line. Translate naturally and concisely so the text " +
            "fits back inside the bubble, keeping tone, slang and emotion. Keep character names and terms consistent. " +
            "Never add notes, romanization or explanations. Respond with JSON only."

        private const val SYSTEM_VISION = "You are an expert scanlation translator for manga, manhwa and manhua. You look at a " +
            "phone screenshot and locate every piece of story text so an app can paint translations over it. Respond with JSON only."
    }

    private fun langName(code: String, auto: String) = if (code == "auto") auto else Languages.byCode(code).name

    suspend fun translate(
        texts: List<String>, src: String, tgt: String, recent: List<Pair<String, String>>,
    ): List<String> = withContext(Dispatchers.IO) {
        val p = Prefs.aiProvider
        val key = Prefs.apiKey(p)
        if (key.isBlank() && p != AiProvider.CUSTOM) throw IOException("Add your ${p.label} API key in Bubble Translate")
        val sb = StringBuilder()
        sb.append("Translate from ").append(langName(src, "the detected language (usually Korean, Japanese or Chinese)"))
            .append(" into ").append(langName(tgt, "English")).append(".\n")
        if (recent.isNotEmpty()) {
            sb.append("Recently translated lines, for consistency of names and tone:\n")
            recent.forEach { (s, t) -> sb.append(s).append(" => ").append(t).append('\n') }
        }
        sb.append("Return a JSON object {\"t\": [...]} with exactly ").append(texts.size)
            .append(" translated strings, in the same order as the input array.\nInput:\n")
            .append(JSONArray(texts).toString())
        val content = chat(p, key, SYSTEM, sb.toString(), null)
        parseList(content, texts.size)
    }

    /** Each bubble is sent as a small picture so the AI reads the text itself (accents, odd fonts, vertical text). */
    suspend fun translateImages(
        crops: List<Bitmap>, ocr: List<String>, src: String, tgt: String, recent: List<Pair<String, String>>,
    ): List<String> = withContext(Dispatchers.IO) {
        val p = Prefs.aiProvider
        val key = Prefs.apiKey(p)
        if (key.isBlank() && p != AiProvider.CUSTOM) throw IOException("Add your ${p.label} API key in Bubble Translate")
        val images = crops.map { jpeg(it, 512, 85) }
        val sb = StringBuilder()
        sb.append("There are ").append(crops.size).append(" images, one per speech bubble or caption from a comic. ")
            .append("Read the text in each image exactly (source language: ")
            .append(langName(src, "detect it")).append("), then translate it into ")
            .append(langName(tgt, "English")).append(". An unreliable OCR guess is given for each image; trust the image over the guess.\n")
        ocr.forEachIndexed { i, t -> sb.append("Image ").append(i + 1).append(" OCR guess: ").append(t).append('\n') }
        if (recent.isNotEmpty()) {
            sb.append("Recently translated lines, for consistency of names and tone:\n")
            recent.forEach { (s, t) -> sb.append(s).append(" => ").append(t).append('\n') }
        }
        sb.append("Return a JSON object {\"t\": [...]} with exactly ").append(crops.size)
            .append(" translations, in image order. Use \"\" for an image with no readable text.")
        val content = chat(p, key, SYSTEM, sb.toString(), images)
        parseList(content, crops.size)
    }

    private fun jpeg(bmp: Bitmap, maxSide: Int, q: Int): String {
        val scale = minOf(1f, maxSide.toFloat() / maxOf(bmp.width, bmp.height))
        val small = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true) else bmp
        val bos = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, q, bos)
        if (small !== bmp) small.recycle()
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    suspend fun vision(bmp: Bitmap, src: String, tgt: String): List<VisionItem> = withContext(Dispatchers.IO) {
        val key = Prefs.apiKey(AiProvider.GEMINI)
        if (key.isBlank()) throw IOException("Add your Gemini API key in Bubble Translate")
        val w = minOf(900, bmp.width)
        val h = (bmp.height * (w.toFloat() / bmp.width)).toInt()
        val small = if (w == bmp.width) bmp else Bitmap.createScaledBitmap(bmp, w, h, true)
        val bos = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 82, bos)
        if (small !== bmp) small.recycle()
        val b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        val prompt = "Find every piece of story text in this comic screenshot: speech bubbles, thought bubbles, narration " +
            "boxes and captions (skip phone UI like the status bar, app toolbars, page numbers, watermarks and ads; skip " +
            "text that is already in ${langName(tgt, "English")}). Group all lines of one bubble into one item. " +
            "Source language: ${langName(src, "auto-detect")}. Translate each item into ${langName(tgt, "English")}, " +
            "natural and concise. Return JSON {\"items\":[{\"box_2d\":[ymin,xmin,ymax,xmax],\"text\":\"original\",\"tr\":\"translation\"}]} " +
            "where box_2d tightly bounds the original text, normalized to 0-1000."
        val content = gemini(key, Prefs.model(AiProvider.GEMINI), SYSTEM_VISION, prompt, listOf(b64))
        val obj = JSONObject(content.substring(content.indexOf('{'), content.lastIndexOf('}') + 1))
        val arr = obj.optJSONArray("items") ?: JSONArray()
        val out = ArrayList<VisionItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val b = o.optJSONArray("box_2d") ?: continue
            if (b.length() < 4) continue
            val r = Rect(
                (b.optDouble(1) / 1000.0 * bmp.width).toInt(), (b.optDouble(0) / 1000.0 * bmp.height).toInt(),
                (b.optDouble(3) / 1000.0 * bmp.width).toInt(), (b.optDouble(2) / 1000.0 * bmp.height).toInt(),
            )
            val tr = o.optString("tr").trim()
            if (r.width() > 4 && r.height() > 4 && tr.isNotEmpty()) out += VisionItem(r, o.optString("text"), tr)
        }
        out
    }

    /** Quick check used by the "Test" button. */
    suspend fun test(tgt: String): String =
        translate(listOf("Lâu rồi không gặp! Dạo này cậu thế nào?"), "auto", tgt, emptyList()).firstOrNull().orEmpty()

    private fun chat(p: AiProvider, key: String, system: String, user: String, images: List<String>?): String = when (p) {
        AiProvider.GEMINI -> gemini(key, Prefs.model(p), system, user, images)
        AiProvider.OPENAI -> openAi("https://api.openai.com/v1", key, Prefs.model(p), system, user, jsonMode = true, images = images)
        AiProvider.CUSTOM -> openAi(Prefs.customUrl.trimEnd('/'), key, Prefs.model(p), system, user, jsonMode = false, images = images)
        AiProvider.CLAUDE -> claude(key, Prefs.model(p), system, user, images)
    }

    private fun gemini(key: String, model: String, system: String, user: String, images: List<String>?): String {
        val parts = JSONArray()
        images?.forEachIndexed { i, img ->
            if (images.size > 1) parts.put(JSONObject().put("text", "Image ${i + 1}:"))
            parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", img)))
        }
        parts.put(JSONObject().put("text", user))
        val gen = JSONObject().put("temperature", 0.2).put("responseMimeType", "application/json")
        // Disable "thinking" on Flash models: translation doesn't need it and it adds seconds of latency.
        if (model.removePrefix("models/").startsWith("gemini-2.5-flash")) gen.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", gen)
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/${model.removePrefix("models/")}:generateContent")
            .header("x-goog-api-key", key)
            .post(body.toString().toRequestBody(Http.JSON))
            .build()
        val res = JSONObject(Http.execute(req))
        val cParts = res.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            ?: throw IOException("Gemini returned no answer (blocked or empty)")
        val sb = StringBuilder()
        for (i in 0 until cParts.length()) {
            val part = cParts.optJSONObject(i) ?: continue
            if (!part.optBoolean("thought")) sb.append(part.optString("text"))
        }
        return sb.toString()
    }

    private fun openAi(
        base: String, key: String, model: String, system: String, user: String, jsonMode: Boolean, images: List<String>? = null,
    ): String {
        val userContent: Any = if (images.isNullOrEmpty()) user else JSONArray().apply {
            images.forEachIndexed { i, img ->
                put(JSONObject().put("type", "text").put("text", "Image ${i + 1}:"))
                put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$img").put("detail", "low")))
            }
            put(JSONObject().put("type", "text").put("text", user))
        }
        val body = JSONObject()
            .put("model", model)
            .put(
                "messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", userContent))
            )
        if (jsonMode) body.put("response_format", JSONObject().put("type", "json_object"))
        val rb = Request.Builder().url("$base/chat/completions").post(body.toString().toRequestBody(Http.JSON))
        if (key.isNotBlank()) rb.header("Authorization", "Bearer $key")
        val res = JSONObject(Http.execute(rb.build()))
        return res.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content")
            ?: throw IOException("Empty answer from $model")
    }

    private fun claude(key: String, model: String, system: String, user: String, images: List<String>? = null): String {
        val userContent: Any = if (images.isNullOrEmpty()) user else JSONArray().apply {
            images.forEachIndexed { i, img ->
                put(JSONObject().put("type", "text").put("text", "Image ${i + 1}:"))
                put(
                    JSONObject().put("type", "image").put(
                        "source", JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", img)
                    )
                )
            }
            put(JSONObject().put("type", "text").put("text", user))
        }
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 2048)
            .put("system", system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", userContent)))
        val req = Request.Builder()
            .url("https://api.anthropic.com/v1/messages")
            .header("x-api-key", key)
            .header("anthropic-version", "2023-06-01")
            .post(body.toString().toRequestBody(Http.JSON))
            .build()
        val res = JSONObject(Http.execute(req))
        val content = res.optJSONArray("content") ?: throw IOException("Empty answer from Claude")
        val sb = StringBuilder()
        for (i in 0 until content.length()) {
            val c = content.optJSONObject(i) ?: continue
            if (c.optString("type") == "text") sb.append(c.optString("text"))
        }
        return sb.toString()
    }

    private fun parseList(content: String, n: Int): List<String> {
        val start = content.indexOfFirst { it == '{' || it == '[' }
        if (start < 0) throw IOException("AI returned an unexpected format")
        val arr: JSONArray? = if (content[start] == '{') {
            runCatching {
                val o = JSONObject(content.substring(start, content.lastIndexOf('}') + 1))
                o.optJSONArray("t") ?: o.optJSONArray("translations")
                    ?: o.keys().asSequence().map { o.opt(it) }.filterIsInstance<JSONArray>().firstOrNull()
            }.getOrNull()
        } else {
            runCatching { JSONArray(content.substring(start, content.lastIndexOf(']') + 1)) }.getOrNull()
        }
        arr ?: throw IOException("AI returned an unexpected format")
        return (0 until n).map { i ->
            when (val v = arr.opt(i)) {
                is String -> v
                is JSONObject -> v.optString("t", v.optString("translation", ""))
                null -> ""
                else -> v.toString()
            }
        }
    }
}
