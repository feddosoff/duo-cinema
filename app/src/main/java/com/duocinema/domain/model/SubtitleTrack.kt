package com.duocinema.domain.model

import kotlinx.serialization.Serializable

@Serializable
enum class SubtitleSource {
    EMBEDDED,
    OPENSUBTITLES_HASH,
    OPENSUBTITLES_TEXT,
    SUBDL,
    ASSRT,
    TRANSLATED,
    LOCAL
}

@Serializable
data class SubtitleTrack(
    val id: String,
    val language: String,
    val title: String,
    val source: SubtitleSource,
    val cues: List<SubtitleCue> = emptyList(),
    val isSynced: Boolean = false,
    val format: String = "srt",
    val downloadUrl: String? = null,
    val movieHashMatched: Boolean = false,
    val fps: Double? = null,
    val downloadCount: Int = 0,
    val isForced: Boolean = false,
    val isBilingualHint: Boolean = false
)
