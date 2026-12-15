package com.duocinema.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.max

/**
 * Ultra-lightweight watch history entry (~250 bytes in JSON).
 * Stores ONLY metadata + playback timestamp (`positionMs`) — ZERO video files are kept on disk!
 * Even at the full cap of 40 movies, the entire watch history occupies < 12 KB of SharedPreferences.
 */
@Serializable
data class WatchHistoryEntry(
    val id: String,
    val title: String,
    val year: Int? = null,
    val imdbId: String? = null,
    val posterUrl: String? = null,
    val magnetUri: String = "",
    val infoHash: String = "",
    val torrentTitle: String = "",
    val quality: String = "1080p",
    val sizeBytes: Long = 0L,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val subtitleOffsetMs: Long = 0L,
    val lastWatchedEpochMs: Long = 0L
) {
    val progressFraction: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f

    val isCompleted: Boolean
        get() = durationMs > 60_000L && positionMs >= (durationMs * 0.95).toLong()

    val shouldAutoResume: Boolean
        get() = positionMs >= 15_000L && !isCompleted

    val remainingMinutes: Int
        get() = if (durationMs > positionMs) {
            max(1, ((durationMs - positionMs) / 60_000L).toInt())
        } else 0
}

/**
 * Pure-Kotlin list transformations for [WatchHistoryEntry] (independently unit-testable on JVM).
 */
object WatchHistoryStore {
    const val MAX_ENTRIES = 40

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun canonicalKey(imdbId: String?, infoHash: String?, title: String): String {
        val cleanImdb = imdbId?.trim()?.lowercase()?.takeIf { it.startsWith("tt") && it.length >= 6 }
        if (cleanImdb != null) return cleanImdb
        val cleanHash = infoHash?.trim()?.lowercase()?.takeIf { it.length >= 16 }
        if (cleanHash != null) return "hash_$cleanHash"
        return "title_${title.trim().lowercase().replace(Regex("\\s+"), "_")}"
    }

    fun upsert(
        current: List<WatchHistoryEntry>,
        incoming: WatchHistoryEntry,
        maxEntries: Int = MAX_ENTRIES
    ): List<WatchHistoryEntry> {
        val existing = current.firstOrNull {
            it.id == incoming.id ||
                (incoming.infoHash.length >= 16 && it.infoHash.equals(incoming.infoHash, ignoreCase = true))
        }
        val merged = if (existing != null) {
            incoming.copy(
                imdbId = incoming.imdbId ?: existing.imdbId,
                year = incoming.year ?: existing.year,
                posterUrl = incoming.posterUrl?.takeIf { it.isNotBlank() } ?: existing.posterUrl,
                magnetUri = incoming.magnetUri.ifBlank { existing.magnetUri },
                infoHash = incoming.infoHash.ifBlank { existing.infoHash },
                torrentTitle = incoming.torrentTitle.ifBlank { existing.torrentTitle },
                durationMs = if (incoming.durationMs > 0L) incoming.durationMs else existing.durationMs
            )
        } else {
            incoming
        }
        val filtered = current.filterNot {
            it.id == merged.id ||
                (merged.infoHash.length >= 16 && it.infoHash.equals(merged.infoHash, ignoreCase = true))
        }
        return (listOf(merged) + filtered).take(maxEntries.coerceAtLeast(1))
    }

    fun remove(current: List<WatchHistoryEntry>, entryId: String): List<WatchHistoryEntry> =
        current.filterNot { it.id == entryId }

    fun findResumeEntry(
        current: List<WatchHistoryEntry>,
        imdbId: String?,
        infoHash: String?,
        title: String
    ): WatchHistoryEntry? {
        val key = canonicalKey(imdbId, infoHash, title)
        val match = current.firstOrNull { entry ->
            entry.id == key ||
                (!infoHash.isNullOrBlank() && infoHash.length >= 16 && entry.infoHash.equals(infoHash, ignoreCase = true))
        }
        return match?.takeIf { it.shouldAutoResume }
    }

    fun encode(entries: List<WatchHistoryEntry>): String =
        runCatching { json.encodeToString(entries.take(MAX_ENTRIES)) }.getOrDefault("[]")

    fun decode(raw: String?): List<WatchHistoryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<WatchHistoryEntry>>(raw) }
            .getOrDefault(emptyList())
            .take(MAX_ENTRIES)
    }
}

class WatchHistoryRepository(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _history = MutableStateFlow(loadFromDisk())
    val history: StateFlow<List<WatchHistoryEntry>> = _history.asStateFlow()

    private fun loadFromDisk(): List<WatchHistoryEntry> =
        WatchHistoryStore.decode(prefs.getString(KEY_HISTORY_JSON, null))

    @Synchronized
    fun recordProgress(entry: WatchHistoryEntry) {
        if (entry.title.isBlank()) return
        val updated = WatchHistoryStore.upsert(_history.value, entry)
        _history.value = updated
        prefs.edit().putString(KEY_HISTORY_JSON, WatchHistoryStore.encode(updated)).apply()
    }

    @Synchronized
    fun removeEntry(entryId: String) {
        val updated = WatchHistoryStore.remove(_history.value, entryId)
        _history.value = updated
        prefs.edit().putString(KEY_HISTORY_JSON, WatchHistoryStore.encode(updated)).apply()
    }

    @Synchronized
    fun clearAll() {
        _history.value = emptyList()
        prefs.edit().remove(KEY_HISTORY_JSON).apply()
    }

    fun findResumeEntry(imdbId: String?, infoHash: String?, title: String): WatchHistoryEntry? =
        WatchHistoryStore.findResumeEntry(_history.value, imdbId, infoHash, title)

    companion object {
        private const val PREFS_NAME = "duocinema_watch_history"
        private const val KEY_HISTORY_JSON = "history_v1"
    }
}
