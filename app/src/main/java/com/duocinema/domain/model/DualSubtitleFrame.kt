package com.duocinema.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class DualSubtitleFrame(
    val startMs: Long,
    val endMs: Long,
    val enText: String? = null,
    val zhText: String? = null
)
