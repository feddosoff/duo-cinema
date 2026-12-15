package com.duocinema.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.duocinema.domain.model.SupportedLanguages
import com.duocinema.subtitles.SubtitleApiKeys
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class AudioPriority(val labelRu: String, val langCode: String) {
    ORIGINAL("Original (default)", SupportedLanguages.AUDIO_ORIGINAL),
    ENGLISH("English (EN)", "en"),
    CHINESE("Chinese (ZH)", "zh")
}

data class AppSettings(
    val isReceiverMode: Boolean = false,
    val maxCacheGb: Int = 2,
    val openSubtitlesApiKey: String = "",
    val subDlApiKey: String = "",
    val assrtToken: String = "",
    val realDebridToken: String = "",
    val torBoxToken: String = "",
    val audioPriority: AudioPriority = AudioPriority.ORIGINAL,
    val preferredAudioLang: String = SupportedLanguages.AUDIO_ORIGINAL,
    val primarySubtitleLang: String = "en",
    val secondarySubtitleLang: String = "zh",
    val uiLanguage: String = "system",
    val installedAddonUrls: List<String> = emptyList(),
    val subtitleFontSizeSp: Float = DEFAULT_SUBTITLE_FONT_SP,
    val deviceName: String = "DuoCinema",
    val deviceId: String = ""
) {
    fun toSubtitleApiKeys(): SubtitleApiKeys = SubtitleApiKeys(
        openSubtitlesApiKey = openSubtitlesApiKey.trim().ifBlank { null },
        subDlApiKey = subDlApiKey.trim().ifBlank { null },
        assrtToken = assrtToken.trim().ifBlank { null }
    )

    companion object {
        const val DEFAULT_SUBTITLE_FONT_SP = 23f
    }
}

class CinemaPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private fun readSettings(): AppSettings {
        val existingId = prefs.getString(KEY_DEVICE_ID, null)
        val deviceId = if (!existingId.isNullOrBlank()) {
            existingId
        } else {
            UUID.randomUUID().toString().also {
                prefs.edit().putString(KEY_DEVICE_ID, it).apply()
            }
        }
        val defaultName = Build.MODEL?.takeIf { it.isNotBlank() }?.let { "DuoCinema ($it)" }
            ?: "DuoCinema"

        val priorityRaw = prefs.getString(KEY_AUDIO_PRIORITY, AudioPriority.ORIGINAL.name)
        val audioPriority = runCatching { AudioPriority.valueOf(priorityRaw ?: AudioPriority.ORIGINAL.name) }
            .getOrDefault(AudioPriority.ORIGINAL)

        val preferredAudioLang = prefs.getString(KEY_PREFERRED_AUDIO_LANG, null)
            ?.takeIf { it.isNotBlank() }
            ?: audioPriority.langCode

        val primarySub = SupportedLanguages.normalize(prefs.getString(KEY_PRIMARY_SUB_LANG, "en"))
        val secondarySub = SupportedLanguages.normalize(prefs.getString(KEY_SECONDARY_SUB_LANG, "zh"))
        val uiLang = prefs.getString(KEY_UI_LANGUAGE, "system").orEmpty().ifBlank { "system" }

        val addonsRaw = prefs.getString(KEY_INSTALLED_ADDONS, "").orEmpty()
        val addonUrls = addonsRaw.lines()
            .map { it.trim() }
            .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            .distinct()

        return AppSettings(
            isReceiverMode = prefs.getBoolean(KEY_RECEIVER_MODE, false),
            maxCacheGb = prefs.getInt(KEY_MAX_CACHE_GB, 2).coerceIn(1, 32),
            openSubtitlesApiKey = SecureKeyStore.decrypt(prefs.getString(KEY_OS_API_KEY, "")),
            subDlApiKey = SecureKeyStore.decrypt(prefs.getString(KEY_SUBDL_API_KEY, "")),
            assrtToken = SecureKeyStore.decrypt(prefs.getString(KEY_ASSRT_TOKEN, "")),
            realDebridToken = SecureKeyStore.decrypt(prefs.getString(KEY_REAL_DEBRID_TOKEN, "")),
            torBoxToken = SecureKeyStore.decrypt(prefs.getString(KEY_TORBOX_TOKEN, "")),
            audioPriority = audioPriority,
            preferredAudioLang = preferredAudioLang,
            primarySubtitleLang = primarySub,
            secondarySubtitleLang = secondarySub,
            uiLanguage = uiLang,
            installedAddonUrls = addonUrls,
            subtitleFontSizeSp = prefs.getFloat(KEY_SUB_FONT_SIZE, AppSettings.DEFAULT_SUBTITLE_FONT_SP).coerceIn(14f, 36f),
            deviceName = prefs.getString(KEY_DEVICE_NAME, defaultName) ?: defaultName,
            deviceId = deviceId
        )
    }

    fun setReceiverMode(enabled: Boolean) = update {
        putBoolean(KEY_RECEIVER_MODE, enabled)
    }

    fun setMaxCacheGb(gb: Int) = update {
        putInt(KEY_MAX_CACHE_GB, gb.coerceIn(1, 32))
    }

    fun setOpenSubtitlesApiKey(key: String) = update {
        putString(KEY_OS_API_KEY, SecureKeyStore.encrypt(key))
    }

    fun setSubDlApiKey(key: String) = update {
        putString(KEY_SUBDL_API_KEY, SecureKeyStore.encrypt(key))
    }

    fun setAssrtToken(token: String) = update {
        putString(KEY_ASSRT_TOKEN, SecureKeyStore.encrypt(token))
    }

    fun setRealDebridToken(token: String) = update {
        putString(KEY_REAL_DEBRID_TOKEN, SecureKeyStore.encrypt(token))
    }

    fun setTorBoxToken(token: String) = update {
        putString(KEY_TORBOX_TOKEN, SecureKeyStore.encrypt(token))
    }

    fun setAudioPriority(priority: AudioPriority) = update {
        putString(KEY_AUDIO_PRIORITY, priority.name)
        putString(KEY_PREFERRED_AUDIO_LANG, priority.langCode)
    }

    fun setPreferredAudioLang(langCode: String) = update {
        val clean = if (langCode.equals(SupportedLanguages.AUDIO_ORIGINAL, ignoreCase = true)) {
            SupportedLanguages.AUDIO_ORIGINAL
        } else {
            SupportedLanguages.normalize(langCode)
        }
        putString(KEY_PREFERRED_AUDIO_LANG, clean)
        val legacyPriority = when (clean) {
            "en" -> AudioPriority.ENGLISH
            "zh" -> AudioPriority.CHINESE
            else -> AudioPriority.ORIGINAL
        }
        putString(KEY_AUDIO_PRIORITY, legacyPriority.name)
    }

    fun setSubtitleLanguages(primaryLang: String, secondaryLang: String) = update {
        putString(KEY_PRIMARY_SUB_LANG, SupportedLanguages.normalize(primaryLang))
        putString(KEY_SECONDARY_SUB_LANG, SupportedLanguages.normalize(secondaryLang))
    }

    fun setPrimarySubtitleLang(langCode: String) = update {
        putString(KEY_PRIMARY_SUB_LANG, SupportedLanguages.normalize(langCode))
    }

    fun setSecondarySubtitleLang(langCode: String) = update {
        putString(KEY_SECONDARY_SUB_LANG, SupportedLanguages.normalize(langCode))
    }

    fun setUiLanguage(langCode: String) = update {
        val clean = langCode.trim().lowercase().takeIf { it in setOf("system", "en", "ru", "zh") } ?: "system"
        putString(KEY_UI_LANGUAGE, clean)
    }

    fun addInstalledAddonUrl(manifestUrl: String) = update {
        val clean = manifestUrl.trim()
        if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
            val current = _settings.value.installedAddonUrls
            val next = (current + clean).distinct()
            putString(KEY_INSTALLED_ADDONS, next.joinToString("\n"))
        }
    }

    fun removeInstalledAddonUrl(manifestUrl: String) = update {
        val next = _settings.value.installedAddonUrls.filterNot { it == manifestUrl.trim() }
        putString(KEY_INSTALLED_ADDONS, next.joinToString("\n"))
    }

    fun setSubtitleFontSizeSp(sizeSp: Float) = update {
        putFloat(KEY_SUB_FONT_SIZE, sizeSp.coerceIn(14f, 36f))
    }

    fun setDeviceName(name: String) = update {
        putString(KEY_DEVICE_NAME, name.trim().ifBlank { "DuoCinema" })
    }

    private inline fun update(block: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(block).apply()
        _settings.value = readSettings()
    }

    companion object {
        private const val PREFS_NAME = "duocinema_prefs"
        private const val KEY_RECEIVER_MODE = "receiver_mode"
        private const val KEY_MAX_CACHE_GB = "max_cache_gb"
        private const val KEY_OS_API_KEY = "os_api_key"
        private const val KEY_SUBDL_API_KEY = "subdl_api_key"
        private const val KEY_ASSRT_TOKEN = "assrt_token"
        private const val KEY_REAL_DEBRID_TOKEN = "real_debrid_token"
        private const val KEY_TORBOX_TOKEN = "torbox_token"
        private const val KEY_AUDIO_PRIORITY = "audio_priority"
        private const val KEY_PREFERRED_AUDIO_LANG = "preferred_audio_lang"
        private const val KEY_PRIMARY_SUB_LANG = "primary_sub_lang"
        private const val KEY_SECONDARY_SUB_LANG = "secondary_sub_lang"
        private const val KEY_UI_LANGUAGE = "ui_language"
        private const val KEY_INSTALLED_ADDONS = "installed_addons"
        private const val KEY_SUB_FONT_SIZE = "sub_font_size_sp_v2"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_DEVICE_ID = "device_id"
    }
}
