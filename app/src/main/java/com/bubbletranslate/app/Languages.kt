package com.bubbletranslate.app

import com.google.mlkit.nl.translate.TranslateLanguage

/** Which on-device OCR model can read a language. OTHER = only readable in AI vision mode. */
enum class Script { LATIN, CHINESE, JAPANESE, KOREAN, DEVANAGARI, OTHER }

data class Lang(val code: String, val name: String, val script: Script)

object Languages {
    val AUTO = Lang("auto", "Auto-detect", Script.OTHER)

    val all = listOf(
        Lang("en", "English", Script.LATIN),
        Lang("ar", "Arabic", Script.OTHER),
        Lang("ja", "Japanese", Script.JAPANESE),
        Lang("ko", "Korean", Script.KOREAN),
        Lang("zh-CN", "Chinese (Simplified)", Script.CHINESE),
        Lang("zh-TW", "Chinese (Traditional)", Script.CHINESE),
        Lang("es", "Spanish", Script.LATIN),
        Lang("fr", "French", Script.LATIN),
        Lang("de", "German", Script.LATIN),
        Lang("it", "Italian", Script.LATIN),
        Lang("pt", "Portuguese", Script.LATIN),
        Lang("ru", "Russian", Script.OTHER),
        Lang("uk", "Ukrainian", Script.OTHER),
        Lang("tr", "Turkish", Script.LATIN),
        Lang("id", "Indonesian", Script.LATIN),
        Lang("ms", "Malay", Script.LATIN),
        Lang("vi", "Vietnamese", Script.LATIN),
        Lang("tl", "Filipino", Script.LATIN),
        Lang("th", "Thai", Script.OTHER),
        Lang("hi", "Hindi", Script.DEVANAGARI),
        Lang("ur", "Urdu", Script.OTHER),
        Lang("fa", "Persian", Script.OTHER),
        Lang("pl", "Polish", Script.LATIN),
        Lang("nl", "Dutch", Script.LATIN),
    )

    fun sources(vision: Boolean): List<Lang> =
        listOf(AUTO) + if (vision) all else all.filter { it.script != Script.OTHER }

    val targets: List<Lang> get() = all

    fun nameOf(code: String): String = all.firstOrNull { it.code == code }?.name
        ?: java.util.Locale.forLanguageTag(code).getDisplayLanguage(java.util.Locale.ENGLISH).ifBlank { code }

    fun byCode(code: String): Lang =
        if (code == "auto") AUTO else all.firstOrNull { it.code == code } ?: all.first()

    /** ML Kit offline translation code, or null when unsupported. */
    fun mlkitCode(code: String): String? = TranslateLanguage.fromLanguageTag(code.substringBefore('-'))

    fun googleCodeForScript(s: Script): String? = when (s) {
        Script.KOREAN -> "ko"
        Script.JAPANESE -> "ja"
        Script.CHINESE -> "zh-CN"
        Script.DEVANAGARI -> "hi"
        else -> null
    }

    // ---- character classes ----
    fun isHangul(c: Char) = c in '가'..'힣' || c in 'ᄀ'..'ᇿ' || c in '㄰'..'㆏'
    fun isKana(c: Char) = c in '぀'..'ヿ'
    fun isHan(c: Char) = c in '一'..'鿿' || c in '㐀'..'䶿'
    fun isDevanagari(c: Char) = c in 'ऀ'..'ॿ'

    fun nativeCount(text: String, script: Script): Int = when (script) {
        Script.KOREAN -> text.count(::isHangul)
        Script.JAPANESE -> text.count { isKana(it) || isHan(it) }
        Script.CHINESE -> text.count(::isHan)
        Script.DEVANAGARI -> text.count(::isDevanagari)
        else -> text.count { it.isLetter() }
    }
}
