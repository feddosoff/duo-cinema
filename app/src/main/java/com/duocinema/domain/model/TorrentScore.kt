package com.duocinema.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class TorrentScore(
    val total: Double,
    val speedScore: Double,
    val sizeScore: Double,
    val compatibilityScore: Double,
    val subtitleOriginalScore: Double,
    val isDead: Boolean,
    val reason: String = ""
)
