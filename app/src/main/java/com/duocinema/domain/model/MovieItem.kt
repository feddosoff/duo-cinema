package com.duocinema.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class MovieItem(
    val id: String,
    val imdbId: String? = null,
    val title: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val overview: String? = null,
    val rating: Double? = null,
    val runtimeMinutes: Int? = null,
    val genres: List<String> = emptyList(),
    val candidates: List<TorrentCandidate> = emptyList(),
    val bestCandidate: TorrentCandidate? = null
)
