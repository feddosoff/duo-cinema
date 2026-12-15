package com.duocinema.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class SyncResult(
    val offsetMs: Long,
    val rate: Double,
    val confidence: Double,
    val alignedCues: List<SubtitleCue>,
    val usedFallbackTranslation: Boolean = false
)
