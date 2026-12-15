package com.duocinema.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class TorrentCandidate(
    val id: String,
    val title: String,
    val magnetUri: String,
    val infoHash: String,
    val source: String,
    val seeders: Int,
    val leechers: Int,
    val sizeBytes: Long,
    val quality: String = "",
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val releaseGroup: String? = null,
    val releaseType: String? = null,
    val hasSubtitlesTag: Boolean = false,
    val hasOriginalAudioTag: Boolean = false,
    val score: TorrentScore? = null
)
