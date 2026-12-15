package com.duocinema.torrent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class DebridStreamResult(
    val directUrl: String,
    val fileName: String,
    val fileSizeBytes: Long,
    val providerName: String
)

/**
 * Optional "Turbo x100" resolver: turns a magnet/infoHash into a direct high-speed HTTPS CDN stream
 * via Real-Debrid or TorBox when the user provides their own API token in Settings.
 * Zero hardcoded credentials; returns null cleanly if no token is configured or torrent is unavailable.
 */
class DebridResolver(
    private val httpClient: OkHttpClient
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val videoExtensions = setOf("mkv", "mp4", "avi", "mov", "webm", "m4v")

    suspend fun resolveDirectStream(
        magnetUri: String,
        realDebridToken: String?,
        torBoxToken: String?
    ): DebridStreamResult? = withContext(Dispatchers.IO) {
        val rd = realDebridToken?.trim()?.takeIf { it.isNotEmpty() }
        if (rd != null) {
            val rdResult = runCatching { resolveViaRealDebrid(magnetUri, rd) }.getOrNull()
            if (rdResult != null) return@withContext rdResult
        }
        val tb = torBoxToken?.trim()?.takeIf { it.isNotEmpty() }
        if (tb != null) {
            val tbResult = runCatching { resolveViaTorBox(magnetUri, tb) }.getOrNull()
            if (tbResult != null) return@withContext tbResult
        }
        null
    }

    private suspend fun resolveViaRealDebrid(magnetUri: String, token: String): DebridStreamResult? {
        val addBody = FormBody.Builder()
            .add("magnet", magnetUri)
            .build()
        val addJson = executeJson(
            Request.Builder()
                .url("https://api.real-debrid.com/rest/1.0/torrents/addMagnet")
                .header("Authorization", "Bearer $token")
                .post(addBody)
                .build()
        ) ?: return null

        val torrentId = addJson["id"]?.jsonPrimitive?.content ?: return null

        // Fetch torrent info to select the main video file
        val infoJson = executeJson(
            Request.Builder()
                .url("https://api.real-debrid.com/rest/1.0/torrents/info/$torrentId")
                .header("Authorization", "Bearer $token")
                .get()
                .build()
        ) ?: return null

        val files = infoJson["files"] as? JsonArray ?: return null
        val selectedFileId = pickLargestVideoFileId(files) ?: "all"

        // Select the main video file
        val selectReq = Request.Builder()
            .url("https://api.real-debrid.com/rest/1.0/torrents/selectFiles/$torrentId")
            .header("Authorization", "Bearer $token")
            .post(FormBody.Builder().add("files", selectedFileId).build())
            .build()
        httpClient.newCall(selectReq).execute().close()

        // Poll briefly for instant cached link (up to 6 seconds)
        repeat(6) {
            val statusJson = executeJson(
                Request.Builder()
                    .url("https://api.real-debrid.com/rest/1.0/torrents/info/$torrentId")
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
            ) ?: return null

            val status = statusJson["status"]?.jsonPrimitive?.content.orEmpty()
            val links = statusJson["links"] as? JsonArray
            val firstLink = links?.firstOrNull()?.jsonPrimitive?.content
            if (status == "downloaded" && !firstLink.isNullOrBlank()) {
                val unrestrict = executeJson(
                    Request.Builder()
                        .url("https://api.real-debrid.com/rest/1.0/unrestrict/link")
                        .header("Authorization", "Bearer $token")
                        .post(FormBody.Builder().add("link", firstLink).build())
                        .build()
                ) ?: return null

                val downloadUrl = unrestrict["download"]?.jsonPrimitive?.content ?: return null
                val fileName = unrestrict["filename"]?.jsonPrimitive?.content ?: "stream.mkv"
                val fileSize = unrestrict["filesize"]?.jsonPrimitive?.longOrNull ?: 0L
                return DebridStreamResult(
                    directUrl = downloadUrl,
                    fileName = fileName,
                    fileSizeBytes = fileSize,
                    providerName = "Real-Debrid HTTPS"
                )
            }
            if (status == "magnet_error" || status == "error" || status == "dead") {
                return null
            }
            delay(1_000)
        }
        return null
    }

    private suspend fun resolveViaTorBox(magnetUri: String, token: String): DebridStreamResult? {
        val createBody = FormBody.Builder()
            .add("magnet", magnetUri)
            .add("seed", "1")
            .add("allow_zip", "false")
            .build()
        val created = executeJson(
            Request.Builder()
                .url("https://api.torbox.app/v1/api/torrents/createtorrent")
                .header("Authorization", "Bearer $token")
                .post(createBody)
                .build()
        ) ?: return null

        val data = created["data"]?.jsonObject ?: return null
        val torrentId = data["torrent_id"]?.jsonPrimitive?.intOrNull ?: return null

        repeat(6) {
            val listJson = executeJson(
                Request.Builder()
                    .url("https://api.torbox.app/v1/api/torrents/mylist?id=$torrentId&bypass_cache=true")
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
            ) ?: return null

            val item = listJson["data"]?.jsonObject ?: return null
            val downloadReady = item["download_present"]?.jsonPrimitive?.content == "true" ||
                item["download_finished"]?.jsonPrimitive?.content == "true"
            if (downloadReady) {
                val files = item["files"] as? JsonArray
                val bestFile = pickLargestTorBoxFile(files) ?: return null
                val fileId = bestFile["id"]?.jsonPrimitive?.intOrNull ?: return null
                val fileName = bestFile["short_name"]?.jsonPrimitive?.content
                    ?: bestFile["name"]?.jsonPrimitive?.content ?: "stream.mkv"
                val fileSize = bestFile["size"]?.jsonPrimitive?.longOrNull ?: 0L

                val dlJson = executeJson(
                    Request.Builder()
                        .url("https://api.torbox.app/v1/api/torrents/requestdl?token=$token&torrent_id=$torrentId&file_id=$fileId&zip_link=false")
                        .header("Authorization", "Bearer $token")
                        .get()
                        .build()
                ) ?: return null

                val directUrl = dlJson["data"]?.jsonPrimitive?.content ?: return null
                return DebridStreamResult(
                    directUrl = directUrl,
                    fileName = fileName,
                    fileSizeBytes = fileSize,
                    providerName = "TorBox HTTPS"
                )
            }
            delay(1_000)
        }
        return null
    }

    internal fun pickLargestVideoFileId(files: JsonArray): String? {
        var bestId: String? = null
        var bestSize = -1L
        var fallbackId: String? = null
        var fallbackSize = -1L

        for (elem in files) {
            val obj = elem as? JsonObject ?: continue
            val id = obj["id"]?.jsonPrimitive?.content ?: continue
            val path = obj["path"]?.jsonPrimitive?.content?.lowercase().orEmpty()
            val bytes = obj["bytes"]?.jsonPrimitive?.longOrNull ?: 0L
            val ext = path.substringAfterLast('.', "")
            if (bytes > fallbackSize) {
                fallbackSize = bytes
                fallbackId = id
            }
            if (ext in videoExtensions && bytes > bestSize) {
                bestSize = bytes
                bestId = id
            }
        }
        return bestId ?: fallbackId
    }

    private fun pickLargestTorBoxFile(files: JsonArray?): JsonObject? {
        if (files == null) return null
        var bestVideo: JsonObject? = null
        var bestVideoSize = -1L
        var fallback: JsonObject? = null
        var fallbackSize = -1L

        for (elem in files) {
            val obj = elem as? JsonObject ?: continue
            val name = (obj["short_name"] ?: obj["name"])?.jsonPrimitive?.content?.lowercase().orEmpty()
            val size = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
            val ext = name.substringAfterLast('.', "")
            if (size > fallbackSize) {
                fallbackSize = size
                fallback = obj
            }
            if (ext in videoExtensions && size > bestVideoSize) {
                bestVideoSize = size
                bestVideo = obj
            }
        }
        return bestVideo ?: fallback
    }

    private fun executeJson(request: Request): JsonObject? = runCatching {
        httpClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val text = resp.body?.string() ?: return@use null
            json.parseToJsonElement(text).jsonObject
        }
    }.getOrNull()
}
