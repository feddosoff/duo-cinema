package com.duocinema.domain.model

import kotlinx.serialization.Serializable

@Serializable
enum class CastMode {
    PHONE_LOCAL,
    DLNA,
    COMPANION,
    HDMI_PRESENTATION,
    WEB_TV
}

@Serializable
data class ProjectorDevice(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val mode: CastMode,
    val controlUrl: String? = null,
    val avTransportServiceType: String? = null,
    val manufacturer: String? = null,
    val modelName: String? = null,
    val sessionToken: String? = null
)
