package com.bubbletranslate.app

import android.content.Context
import android.content.SharedPreferences

enum class Engine(val label: String) { GOOGLE("Google"), DEEPL("DeepL"), OFFLINE("Offline"), AI("AI") }

enum class AiProvider(val label: String, val defaultModel: String) {
    GEMINI("Gemini", "gemini-2.5-flash-lite"),
    OPENAI("OpenAI", "gpt-4.1-mini"),
    CLAUDE("Claude", "claude-haiku-4-5"),
    CUSTOM("Custom", "deepseek/deepseek-chat"),
}

enum class BubbleStyle(val label: String) { AUTO("Match page"), LIGHT("Light"), DARK("Dark") }

enum class Speed(val label: String, val settleMs: Long, val scrollOcrMs: Long) {
    INSTANT("Instant", 60, 180),
    BALANCED("Balanced", 160, 320),
    CALM("Calm", 380, Long.MAX_VALUE),
}

object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        if (!::sp.isInitialized) {
            sp = ctx.applicationContext.getSharedPreferences("bt_settings", Context.MODE_PRIVATE)
            migrate()
        }
    }

    private fun migrate() {
        if (sp.getInt("schema", 1) < 2) {
            // v1 default was the slower gemini-2.5-flash; move untouched/old defaults to the faster Flash-Lite.
            if (sp.getString("model_GEMINI", null) == "gemini-2.5-flash") sp.edit().remove("model_GEMINI").apply()
            sp.edit().putInt("schema", 2).apply()
        }
    }

    fun register(l: SharedPreferences.OnSharedPreferenceChangeListener) = sp.registerOnSharedPreferenceChangeListener(l)
    fun unregister(l: SharedPreferences.OnSharedPreferenceChangeListener) = sp.unregisterOnSharedPreferenceChangeListener(l)

    private fun str(k: String, d: String): String = sp.getString(k, d) ?: d
    private fun putStr(k: String, v: String) = sp.edit().putString(k, v).apply()
    private fun bool(k: String, d: Boolean) = sp.getBoolean(k, d)
    private fun putBool(k: String, v: Boolean) = sp.edit().putBoolean(k, v).apply()
    private inline fun <reified T : Enum<T>> enumOf(k: String, d: T): T =
        runCatching { enumValueOf<T>(str(k, d.name)) }.getOrDefault(d)

    var sourceLang: String
        get() = str("src", "auto")
        set(v) = putStr("src", v)

    var targetLang: String
        get() = str("tgt", "en")
        set(v) = putStr("tgt", v)

    var engine: Engine
        get() = enumOf("engine", Engine.GOOGLE)
        set(v) = putStr("engine", v.name)

    var aiProvider: AiProvider
        get() = enumOf("provider", AiProvider.GEMINI)
        set(v) = putStr("provider", v.name)

    fun apiKey(p: AiProvider): String = str("key_${p.name}", "")
    fun setApiKey(p: AiProvider, v: String) = putStr("key_${p.name}", v.trim())

    fun model(p: AiProvider): String = str("model_${p.name}", p.defaultModel).ifBlank { p.defaultModel }
    fun setModel(p: AiProvider, v: String) = putStr("model_${p.name}", v.trim())

    var deeplKey: String
        get() = str("deepl_key", "")
        set(v) = putStr("deepl_key", v.trim())

    var customUrl: String
        get() = str("custom_url", "https://openrouter.ai/api/v1")
        set(v) = putStr("custom_url", v.trim())

    var aiVision: Boolean
        get() = bool("ai_vision", false)
        set(v) = putBool("ai_vision", v)

    /** AI engine reads a picture of each bubble (fixes OCR mistakes, works for any language). */
    var aiReadImages: Boolean
        get() = bool("ai_images", true)
        set(v) = putBool("ai_images", v)

    /** With the AI engine, show Google's quick translation first, then replace it. */
    var instantPreview: Boolean
        get() = bool("instant_preview", true)
        set(v) = putBool("instant_preview", v)

    /** On-device OCR can't read every script; these modes let the AI read the image instead. */
    val readsAnyScript: Boolean
        get() = engine == Engine.AI && (aiReadImages || visionActive)

    /** Second, zoomed-in pass on still pages to find small text (page-format manga). */
    var boostSmallText: Boolean
        get() = bool("boost_small", true)
        set(v) = putBool("boost_small", v)

    var bubbleStyle: BubbleStyle
        get() = enumOf("style", BubbleStyle.AUTO)
        set(v) = putStr("style", v.name)

    var textScale: Float
        get() = sp.getFloat("text_scale", 1f)
        set(v) = sp.edit().putFloat("text_scale", v).apply()

    var speed: Speed
        get() = enumOf("speed", Speed.INSTANT)
        set(v) = putStr("speed", v.name)

    var hideWhileScrolling: Boolean
        get() = bool("hide_scroll", false)
        set(v) = putBool("hide_scroll", v)

    var skipStatusBar: Boolean
        get() = bool("skip_status", true)
        set(v) = putBool("skip_status", v)

    var useA11yOverlay: Boolean
        get() = bool("a11y_overlay", true)
        set(v) = putBool("a11y_overlay", v)

    var bubbleX: Int
        get() = sp.getInt("bx", -1)
        set(v) = sp.edit().putInt("bx", v).apply()

    var bubbleY: Int
        get() = sp.getInt("by", -1)
        set(v) = sp.edit().putInt("by", v).apply()

    /** Vision mode = the AI reads the screenshot itself (no on-device OCR). Gemini only. */
    val visionActive: Boolean
        get() = engine == Engine.AI && aiVision && aiProvider == AiProvider.GEMINI
}
