package com.duocinema.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class SubtitleCue(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val text: String
)
