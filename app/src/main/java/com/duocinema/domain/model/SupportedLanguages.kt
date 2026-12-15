package com.duocinema.domain.model

import java.util.Locale

data class SubtitleLanguage(
    val code: String,
    val englishName: String,
    val nativeName: String,
    val openSubtitlesIds: List<String>,
    val translateCode: String = code,
    val isRtl: Boolean = false,
    val isCjk: Boolean = false
) {
    val displayLabel: String
        get() = if (nativeName.equals(englishName, ignoreCase = true)) {
            "$englishName (${code.uppercase(Locale.ROOT)})"
        } else {
            "$nativeName • $englishName (${code.uppercase(Locale.ROOT)})"
        }

    val shortBadge: String
        get() = code.uppercase(Locale.ROOT)
}

/**
 * Registry of 20 world languages supported by DuoCinema for any `(Primary + Secondary)`
 * dual-subtitle pairing and flexible audio track selection.
 */
object SupportedLanguages {

    const val AUDIO_ORIGINAL = "original"

    val ALL: List<SubtitleLanguage> = listOf(
        SubtitleLanguage("en", "English", "English", listOf("eng")),
        SubtitleLanguage("zh", "Chinese", "中文", listOf("chi", "zhe", "zht"), translateCode = "zh-CN", isCjk = true),
        SubtitleLanguage("es", "Spanish", "Español", listOf("spa")),
        SubtitleLanguage("ru", "Russian", "Русский", listOf("rus")),
        SubtitleLanguage("fr", "French", "Français", listOf("fre", "fra")),
        SubtitleLanguage("de", "German", "Deutsch", listOf("ger", "deu")),
        SubtitleLanguage("ja", "Japanese", "日本語", listOf("jpn"), isCjk = true),
        SubtitleLanguage("ko", "Korean", "한국어", listOf("kor"), isCjk = true),
        SubtitleLanguage("pt", "Portuguese", "Português", listOf("por", "pob")),
        SubtitleLanguage("it", "Italian", "Italiano", listOf("ita")),
        SubtitleLanguage("ar", "Arabic", "العربية", listOf("ara"), isRtl = true),
        SubtitleLanguage("tr", "Turkish", "Türkçe", listOf("tur")),
        SubtitleLanguage("hi", "Hindi", "हिन्दी", listOf("hin")),
        SubtitleLanguage("uk", "Ukrainian", "Українська", listOf("ukr")),
        SubtitleLanguage("pl", "Polish", "Polski", listOf("pol")),
        SubtitleLanguage("vi", "Vietnamese", "Tiếng Việt", listOf("vie")),
        SubtitleLanguage("th", "Thai", "ไทย", listOf("tha")),
        SubtitleLanguage("id", "Indonesian", "Bahasa Indonesia", listOf("ind")),
        SubtitleLanguage("nl", "Dutch", "Nederlands", listOf("dut", "nld")),
        SubtitleLanguage("he", "Hebrew", "עברית", listOf("heb"), translateCode = "iw", isRtl = true)
    )

    private val byCode: Map<String, SubtitleLanguage> = ALL.associateBy { it.code }

    private val aliasMap: Map<String, String> = buildMap {
        for (lang in ALL) {
            put(lang.code, lang.code)
            put(lang.translateCode.lowercase(Locale.ROOT), lang.code)
            for (osId in lang.openSubtitlesIds) {
                put(osId.lowercase(Locale.ROOT), lang.code)
            }
        }
        put("zho", "zh")
        put("chs", "zh")
        put("cht", "zh")
        put("cmn", "zh")
        put("zh-cn", "zh")
        put("zh-tw", "zh")
        put("zh-hans", "zh")
        put("zh-hant", "zh")
        put("zh-hk", "zh")
        put("pt-br", "pt")
        put("pt-pt", "pt")
        put("es-la", "es")
        put("es-419", "es")
        put("iw", "he")
        put("in", "id")
        put("jp", "ja")
        put("kr", "ko")
        put("ua", "uk")
    }

    fun findByCode(code: String?): SubtitleLanguage? =
        byCode[normalize(code)]

    fun normalize(raw: String?): String {
        val clean = raw.orEmpty().trim().lowercase(Locale.ROOT).replace('_', '-')
        if (clean.isEmpty() || clean == "und" || clean == "unknown") return "en"
        aliasMap[clean]?.let { return it }
        val primarySubtag = clean.substringBefore('-')
        aliasMap[primarySubtag]?.let { return it }
        return if (primarySubtag.length >= 2) primarySubtag.take(2) else "en"
    }

    fun normalizeNullable(raw: String?): String? {
        val clean = raw.orEmpty().trim().lowercase(Locale.ROOT).replace('_', '-')
        if (clean.isEmpty() || clean == "und" || clean == "unknown") return null
        aliasMap[clean]?.let { return it }
        val primarySubtag = clean.substringBefore('-')
        aliasMap[primarySubtag]?.let { return it }
        return primarySubtag.take(2).takeIf { it.length == 2 }
    }

    fun openSubtitlesIdsFor(langCode: String): List<String> =
        findByCode(langCode)?.openSubtitlesIds ?: listOf(normalize(langCode))

    fun translateCodeFor(langCode: String): String =
        findByCode(langCode)?.translateCode ?: normalize(langCode)

    fun bcp47ForLocaleList(langCode: String): String = when (normalize(langCode)) {
        "zh" -> "zh-Hans,zh-Hant,en"
        "ja" -> "ja,en"
        "ko" -> "ko,en"
        "ar" -> "ar,en"
        "he" -> "he,en"
        else -> normalize(langCode)
    }

    fun isRtl(langCode: String): Boolean = findByCode(langCode)?.isRtl == true

    fun isCjk(langCode: String): Boolean = findByCode(langCode)?.isCjk == true
}
