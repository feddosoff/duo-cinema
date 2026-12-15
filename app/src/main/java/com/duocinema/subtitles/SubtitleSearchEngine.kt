package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleSource
import com.duocinema.domain.model.SubtitleTrack
import com.duocinema.domain.model.SupportedLanguages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

data class SubtitleApiKeys(
    val openSubtitlesApiKey: String? = null,
    val subDlApiKey: String? = null,
    val assrtToken: String? = null
)

class SubtitleSearchEngine(
    private val httpClient: OkHttpClient = defaultClient()
) {

    suspend fun searchSubtitles(
        title: String,
        imdbId: String? = null,
        movieHash: String? = null,
        movieByteSize: Long? = null,
        releaseName: String? = null,
        videoFps: Float? = null,
        languages: List<String> = listOf("en", "zh"),
        apiKeys: SubtitleApiKeys = SubtitleApiKeys()
    ): List<SubtitleTrack> = coroutineScope {
        val normalizedLanguages = languages.map { SupportedLanguages.normalize(it) }.distinct()
            .ifEmpty { listOf("en", "zh") }

        // 1. Keyless built-in providers (work out of the box for ANY of the 20 supported languages!)
        val stremioOsDeferred = async(Dispatchers.IO) {
            searchStremioOpenSubtitlesV3(
                imdbId = imdbId,
                movieHash = movieHash,
                movieByteSize = movieByteSize,
                languages = normalizedLanguages
            )
        }
        val legacyOsIds = normalizedLanguages
            .flatMap { lang -> SupportedLanguages.openSubtitlesIdsFor(lang) }
            .distinct()
        val legacyOsDeferreds = legacyOsIds.map { osLangId ->
            async(Dispatchers.IO) {
                searchLegacyOpenSubtitles(
                    title = title,
                    imdbId = imdbId,
                    movieHash = movieHash,
                    movieByteSize = movieByteSize,
                    subLanguageId = osLangId
                )
            }
        }

        // 2. Optional user-keyed providers (used in addition when configured in Settings)
        val osDeferred = async(Dispatchers.IO) {
            searchOpenSubtitles(
                title = title,
                imdbId = imdbId,
                movieHash = movieHash,
                movieByteSize = movieByteSize,
                languages = normalizedLanguages,
                apiKey = apiKeys.openSubtitlesApiKey
            )
        }
        val subDlDeferred = async(Dispatchers.IO) {
            searchSubDl(
                title = title,
                imdbId = imdbId,
                languages = normalizedLanguages,
                apiKey = apiKeys.subDlApiKey
            )
        }
        val assrtDeferred = async(Dispatchers.IO) {
            if ("zh" in normalizedLanguages) {
                searchAssrt(releaseName ?: title, apiKeys.assrtToken)
            } else {
                emptyList()
            }
        }

        val rawAll = stremioOsDeferred.await() +
            legacyOsDeferreds.awaitAll().flatten() +
            osDeferred.await() +
            subDlDeferred.await() +
            assrtDeferred.await()

        val deduped = deduplicateAndMergeTracks(rawAll)
        val targetRelease = releaseName.orEmpty()

        deduped.sortedWith(
            compareByDescending<SubtitleTrack> { it.movieHashMatched }
                .thenByDescending { it.isBilingualHint && !it.isForced }
                .thenByDescending { scoreReleaseMatch(it.title, targetRelease, it.fps, videoFps) }
                .thenByDescending { it.downloadCount }
                .thenBy { it.source.ordinal }
        )
    }

    suspend fun downloadAndParseTrack(
        track: SubtitleTrack,
        apiKeys: SubtitleApiKeys = SubtitleApiKeys()
    ): SubtitleTrack = withContext(Dispatchers.IO) {
        if (track.cues.isNotEmpty()) return@withContext track
        val url = resolveDownloadUrl(track, apiKeys) ?: return@withContext track

        val rawBytes = fetchSubtitleBytesWithFallback(track, url) ?: return@withContext track

        val (payloadBytes, extractedExt) = unwrapCompressedSubtitle(rawBytes, url)
        val formatHint = extractedExt ?: inferFormatFromUrl(url) ?: track.format
        val cues = SubtitleParser.parse(payloadBytes, formatHint)
        track.copy(
            cues = cues,
            format = formatHint,
            isSynced = track.movieHashMatched
        )
    }

    private fun fetchSubtitleBytesWithFallback(track: SubtitleTrack, primaryUrl: String): ByteArray? {
        val urlsToTry = LinkedHashSet<String>()
        urlsToTry.add(primaryUrl)
        extractOpenSubtitlesFileId(track)?.let { osFileId ->
            urlsToTry.add("https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/$osFileId")
        }
        for (candidateUrl in urlsToTry) {
            val bytes = runCatching {
                val ua = if (candidateUrl.contains("strem.io")) "DuoCinema/1.0" else LEGACY_OS_USER_AGENT
                val req = Request.Builder()
                    .url(candidateUrl)
                    .header("User-Agent", ua)
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.bytes() else null
                }
            }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) return bytes
        }
        return null
    }

    private fun inferFormatFromUrl(url: String): String? {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
            .removeSuffix(".gz")
        return when {
            clean.endsWith(".ass") -> "ass"
            clean.endsWith(".ssa") -> "ssa"
            clean.endsWith(".vtt") -> "vtt"
            clean.endsWith(".srt") -> "srt"
            else -> null
        }
    }

    internal fun resolveDownloadUrl(track: SubtitleTrack, apiKeys: SubtitleApiKeys): String? {
        val direct = track.downloadUrl
        if (!direct.isNullOrBlank() && direct.startsWith("http")) return direct

        if (direct != null && direct.startsWith("os_file:") && !apiKeys.openSubtitlesApiKey.isNullOrBlank()) {
            val fileId = direct.removePrefix("os_file:").toLongOrNull() ?: return null
            return runCatching {
                val payload = """{"file_id":$fileId}"""
                    .toRequestBody("application/json".toMediaType())
                val req = Request.Builder()
                    .url("https://api.opensubtitles.com/api/v1/download")
                    .post(payload)
                    .header("Api-Key", apiKeys.openSubtitlesApiKey)
                    .header("User-Agent", "DuoCinema v1.0")
                    .header("Accept", "application/json")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string() ?: return@use null
                    json.parseToJsonElement(body).jsonObject["link"]?.jsonPrimitive?.content
                }
            }.getOrNull()
        }

        if (track.source == SubtitleSource.ASSRT && !apiKeys.assrtToken.isNullOrBlank()) {
            val subId = track.id.removePrefix("assrt_").takeIf { it.isNotBlank() } ?: return null
            return runCatching {
                val encodedToken = URLEncoder.encode(apiKeys.assrtToken, StandardCharsets.UTF_8.name())
                val encodedId = URLEncoder.encode(subId, StandardCharsets.UTF_8.name())
                val req = Request.Builder()
                    .url("https://api.assrt.net/v1/sub/detail?token=$encodedToken&id=$encodedId")
                    .header("User-Agent", "DuoCinema/1.0")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string() ?: return@use null
                    parseAssrtDetailUrl(body)
                }
            }.getOrNull()
        }
        return null
    }

    private fun searchStremioOpenSubtitlesV3(
        imdbId: String?,
        movieHash: String?,
        movieByteSize: Long?,
        languages: List<String>
    ): List<SubtitleTrack> = runCatching {
        if (imdbId.isNullOrBlank() || !imdbId.startsWith("tt")) return@runCatching emptyList()
        val url = if (!movieHash.isNullOrBlank() && movieByteSize != null && movieByteSize > 0L) {
            "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId/videoHash=$movieHash&videoSize=$movieByteSize.json"
        } else {
            "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
        }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "DuoCinema/1.0")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use emptyList()
            val body = resp.body?.string() ?: return@use emptyList()
            parseStremioOpenSubtitlesV3Json(body, languages.toSet())
        }
    }.getOrDefault(emptyList())

    private fun searchLegacyOpenSubtitles(
        title: String,
        imdbId: String?,
        movieHash: String?,
        movieByteSize: Long?,
        subLanguageId: String
    ): List<SubtitleTrack> = runCatching {
        val expectedImdbNumeric = imdbId?.trim()
            ?.removePrefix("tt")
            ?.trimStart('0')
            ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }

        val urls = buildList {
            if (!movieHash.isNullOrBlank() && movieByteSize != null && movieByteSize > 0L) {
                add("https://rest.opensubtitles.org/search/moviebytesize-$movieByteSize/moviehash-$movieHash/sublanguageid-$subLanguageId")
            }
            if (!imdbId.isNullOrBlank() && imdbId.startsWith("tt")) {
                val numericId = imdbId.removePrefix("tt")
                add("https://rest.opensubtitles.org/search/imdbid-$numericId/sublanguageid-$subLanguageId")
            }
            if (title.isNotBlank()) {
                val encoded = URLEncoder.encode(title.trim(), StandardCharsets.UTF_8.name())
                    .replace("+", "%20")
                add("https://rest.opensubtitles.org/search/query-$encoded/sublanguageid-$subLanguageId")
            }
        }

        val collected = mutableListOf<SubtitleTrack>()
        for (url in urls) {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", LEGACY_OS_USER_AGENT)
                .build()
            val items = runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val body = resp.body?.string() ?: return@use emptyList()
                    parseLegacyOpenSubtitlesJson(
                        rawJson = body,
                        hashMatched = url.contains("moviehash-"),
                        expectedImdbNumericId = expectedImdbNumeric
                    )
                }
            }.getOrDefault(emptyList())
            collected.addAll(items)
            // Once an exact IMDb search succeeds, never fall through to fuzzy title `query-` search
            if (url.contains("imdbid-") && collected.isNotEmpty()) break
            if (collected.size >= 8) break
        }
        collected
    }.getOrDefault(emptyList())

    private fun searchOpenSubtitles(
        title: String,
        imdbId: String?,
        movieHash: String?,
        movieByteSize: Long?,
        languages: List<String>,
        apiKey: String?
    ): List<SubtitleTrack> = runCatching {
        if (apiKey.isNullOrBlank()) return@runCatching emptyList()
        val langParam = languages.joinToString(",") { if (it == "zh") "zh-cn,zh-tw" else it }
        val params = buildList {
            if (!movieHash.isNullOrBlank()) add("moviehash=$movieHash")
            if (movieByteSize != null && movieByteSize > 0) add("moviebytesize=$movieByteSize")
            if (!imdbId.isNullOrBlank()) add("imdb_id=${imdbId.removePrefix("tt")}")
            if (title.isNotBlank()) add("query=${URLEncoder.encode(title, StandardCharsets.UTF_8.name())}")
            add("languages=$langParam")
        }.joinToString("&")

        val req = Request.Builder()
            .url("https://api.opensubtitles.com/api/v1/subtitles?$params")
            .header("Api-Key", apiKey)
            .header("User-Agent", "DuoCinema v1.0")
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use emptyList()
            val body = resp.body?.string() ?: return@use emptyList()
            parseOpenSubtitlesJson(body)
        }
    }.getOrDefault(emptyList())

    private fun searchSubDl(
        title: String,
        imdbId: String?,
        languages: List<String>,
        apiKey: String?
    ): List<SubtitleTrack> = runCatching {
        if (apiKey.isNullOrBlank()) return@runCatching emptyList()
        val langParam = languages.joinToString(",") { if (it == "zh") "zh" else "en" }
        val queryParam = if (!imdbId.isNullOrBlank()) {
            "imdb_id=$imdbId"
        } else {
            "film_name=${URLEncoder.encode(title, StandardCharsets.UTF_8.name())}"
        }
        val url = "https://api.subdl.com/api/v1/subtitles?api_key=$apiKey&$queryParam&languages=$langParam&subs_per_page=15"
        val req = Request.Builder().url(url).header("User-Agent", "DuoCinema/1.0").build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use emptyList()
            val body = resp.body?.string() ?: return@use emptyList()
            parseSubDlJson(body)
        }
    }.getOrDefault(emptyList())

    private fun searchAssrt(query: String, token: String?): List<SubtitleTrack> = runCatching {
        if (token.isNullOrBlank() || query.isBlank()) return@runCatching emptyList()
        val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        val url = "https://api.assrt.net/v1/sub/search?token=$token&q=$encoded&cnt=10"
        val req = Request.Builder().url(url).header("User-Agent", "DuoCinema/1.0").build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use emptyList()
            val body = resp.body?.string() ?: return@use emptyList()
            parseAssrtJson(body)
        }
    }.getOrDefault(emptyList())

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private const val LEGACY_OS_USER_AGENT = "TemporaryUserAgent"

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()

        fun normalizeLanguage(raw: String?): String = SupportedLanguages.normalize(raw)

        /**
         * Scores how well a subtitle's release name & framerate match the active torrent release & real video FPS.
         * Penalizes PAL 25fps speedup rips on 23.976/24fps cinema streams (and vice versa), CAM rips, and FORCED stubs.
         */
        fun scoreReleaseMatch(
            subTitle: String,
            torrentRelease: String,
            subFps: Double? = null,
            videoFps: Float? = null
        ): Int {
            val sub = subTitle.lowercase()
            val rel = torrentRelease.lowercase()
            var score = 0

            val isCamSub = Regex("""\b(cam|hdcam|camrip|hdts|telesync|ts|tc)\b""").containsMatchIn(sub)
            val isCamTorrent = Regex("""\b(cam|hdcam|camrip|hdts|telesync)\b""").containsMatchIn(rel)
            if (isCamSub && !isCamTorrent) score -= 50

            // Strongly penalize FORCED / foreign-parts-only subtitles so we never pick a 30-line alien-only file!
            val isForcedSub = isForcedSubtitleTitle(sub)
            if (isForcedSub) score -= 85

            // Universal PAL 25.000fps vs Cinema 23.976/24.000fps framerate matching!
            // PAL 25fps broadcasts run 4.27% faster and typically have different studio bumpers.
            val targetIsPal25 = (videoFps != null && (videoFps in 24.75f..25.25f || videoFps in 49.75f..50.25f)) ||
                Regex("""\b(pal|25fps|50fps|dvb|uk\.hdtv)\b""").containsMatchIn(rel)
            val subIsPal25 = (subFps != null && (subFps in 24.75..25.25 || subFps in 49.75..50.25)) ||
                Regex("""\b(pal|25fps|50fps)\b""").containsMatchIn(sub)
            val subIsCinema24 = subFps != null && subFps in 23.70..24.20

            when {
                subIsPal25 && !targetIsPal25 -> score -= 65
                targetIsPal25 && subIsPal25 -> score += 45
                targetIsPal25 && subIsCinema24 -> score -= 45
                !targetIsPal25 && subIsCinema24 -> score += 12
            }

            // Strong bonus for native bilingual Chinese+English releases (中英 / 双语 / 简体&英文 / zhe)
            // which carry exact human-paired phrases with 0ms inter-language drift!
            if (hasBilingualTitleHint(sub)) {
                score += 22
            }

            if (sub.contains("bluray") || sub.contains("blu-ray") || sub.contains("brrip") || sub.contains("bdrip")) {
                score += if (rel.contains("bluray") || rel.contains("blu-ray") || rel.contains("brrip")) 25 else 8
            }
            if (sub.contains("web-dl") || sub.contains("webdl") || sub.contains("webrip") || sub.contains("web.")) {
                score += if (rel.contains("web")) 25 else 8
            }
            // Streaming service cut matching (different platforms prepend different studio intro logos: AMZN vs NF vs ATVP vs HMAX vs DSNP)
            for (platform in listOf("amzn", "nf", "netflix", "dsnp", "atvp", "hmax", "hbomax", "pmtp", "pcok", "itunes")) {
                if (Regex("""\b$platform\b""").containsMatchIn(sub) && Regex("""\b$platform\b""").containsMatchIn(rel)) {
                    score += 14
                }
            }

            if (sub.contains("1080p") && rel.contains("1080p")) score += 10
            if (sub.contains("2160p") && (rel.contains("2160p") || rel.contains("4k"))) score += 10
            if (sub.contains("720p") && rel.contains("720p")) score += 6

            // Penalize Extended / Director's / Unrated cut mismatch against Theatrical (and vice versa)
            val cutTags = Regex("""\b(extended|director'?s|unrated|uncut|redux|remastered|imax)\b""")
            val subHasSpecialCut = cutTags.containsMatchIn(sub)
            val relHasSpecialCut = cutTags.containsMatchIn(rel)
            if (subHasSpecialCut != relHasSpecialCut) {
                score -= 22
            } else if (subHasSpecialCut && relHasSpecialCut) {
                score += 20
            }

            // Release tag suffix matching (helps match studio/edition tags on local or catalog media)
            val relGroup = Regex("-([a-z0-9]{2,15})(?:\\[|\\s|$)").find(rel)?.groupValues?.get(1)
            if (!relGroup.isNullOrBlank() && sub.contains(relGroup)) {
                score += 30
            }
            return score
        }

        fun isForcedSubtitleTitle(rawTitle: String): Boolean {
            val lower = rawTitle.lowercase()
            return Regex("""\b(forced|foreign|signs|songs)\b""").containsMatchIn(lower) ||
                lower.contains("foreign parts") ||
                lower.contains("signs & songs")
        }

        fun hasBilingualTitleHint(rawTitle: String): Boolean {
            val sub = rawTitle.lowercase()
            return sub.contains("双语") ||
                sub.contains("中英") ||
                sub.contains("英中") ||
                (sub.contains("简") && sub.contains("英")) ||
                (sub.contains("繁") && sub.contains("英")) ||
                sub.contains("chs&eng") ||
                sub.contains("cht&eng") ||
                sub.contains("chs.eng") ||
                sub.contains("cht.eng") ||
                sub.contains("bilingual")
        }

        /**
         * Selects up to [limit] diverse candidates for parallel download:
         * 1. Always includes moviehash-matched tracks,
         * 2. Always prioritizes native bilingual (中英双语 / zhe) tracks first,
         * 3. Interleaves rich-metadata tracks (with FPS & release tags) and Stremio v3 tracks.
         */
        fun selectDiverseCandidatesForDownload(
            candidates: List<SubtitleTrack>,
            limit: Int = 6
        ): List<SubtitleTrack> {
            val nonEmbedded = candidates.filter { it.source != SubtitleSource.EMBEDDED && !it.isForced }
                .ifEmpty { candidates.filter { it.source != SubtitleSource.EMBEDDED } }
            if (nonEmbedded.size <= limit) return nonEmbedded

            val picked = LinkedHashMap<String, SubtitleTrack>()
            for (t in nonEmbedded) {
                if (t.movieHashMatched && picked.size < limit) {
                    picked[t.id] = t
                }
            }
            for (t in nonEmbedded) {
                if (t.isBilingualHint && picked.size < limit) {
                    picked.putIfAbsent(t.id, t)
                }
            }
            // 2. Interleave tracks with explicit release/FPS metadata and generic Stremio v3 tracks
            val withMeta = nonEmbedded.filter { !it.id.startsWith("stv3_") || it.fps != null || it.title != "OpenSubtitles v3" }
            val genericStremio = nonEmbedded.filter { it.id.startsWith("stv3_") && it.fps == null && it.title == "OpenSubtitles v3" }

            var iMeta = 0
            var iGen = 0
            while (picked.size < limit && (iMeta < withMeta.size || iGen < genericStremio.size)) {
                if (iMeta < withMeta.size) {
                    val t = withMeta[iMeta++]
                    picked.putIfAbsent(t.id, t)
                }
                if (picked.size < limit && iMeta < withMeta.size) {
                    val t = withMeta[iMeta++]
                    picked.putIfAbsent(t.id, t)
                }
                if (picked.size < limit && iGen < genericStremio.size) {
                    val t = genericStremio[iGen++]
                    picked.putIfAbsent(t.id, t)
                }
            }
            for (t in nonEmbedded) {
                if (picked.size >= limit) break
                picked.putIfAbsent(t.id, t)
            }
            return picked.values.toList()
        }

        internal fun buildRichSubtitleTitle(movieReleaseName: String?, subFileName: String?): String {
            val rel = movieReleaseName?.trim().orEmpty()
            val file = subFileName?.trim().orEmpty()
            val fileStem = file.removeSuffix(".gz")
                .replace(Regex("""\.(srt|ass|ssa|vtt)$""", RegexOption.IGNORE_CASE), "")
                .trim()
            return when {
                rel.isEmpty() && fileStem.isEmpty() -> "OpenSubtitles"
                rel.isEmpty() -> fileStem
                fileStem.isEmpty() -> rel
                rel.equals(fileStem, ignoreCase = true) -> rel
                fileStem.contains(rel, ignoreCase = true) || fileStem.length >= rel.length + 12 -> fileStem
                rel.contains(fileStem, ignoreCase = true) -> rel
                else -> "$rel ($fileStem)"
            }
        }

        /**
         * Transparently unwraps GZIP (.gz from OpenSubtitles legacy) or ZIP (.zip from SubDL)
         * subtitle archives into raw subtitle text bytes.
         */
        fun unwrapCompressedSubtitle(bytes: ByteArray, url: String = ""): Pair<ByteArray, String?> {
            if (bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()) {
                val unzipped = runCatching {
                    GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
                }.getOrNull()
                if (unzipped != null && unzipped.isNotEmpty()) {
                    return unzipped to null
                }
            }
            if (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
                bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
            ) {
                val extracted = runCatching {
                    ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                        var entry = zis.nextEntry
                        var bestBytes: ByteArray? = null
                        var bestExt: String? = null
                        while (entry != null) {
                            if (!entry.isDirectory) {
                                val ext = entry.name.substringAfterLast('.', "").lowercase()
                                if (ext in setOf("srt", "ass", "ssa", "vtt")) {
                                    bestBytes = zis.readBytes()
                                    bestExt = ext
                                    if (ext == "srt") break
                                }
                            }
                            entry = zis.nextEntry
                        }
                        if (bestBytes != null) bestBytes to bestExt else null
                    }
                }.getOrNull()
                if (extracted != null) return extracted
            }
            return bytes to null
        }

        private val OS_FILE_URL_ID_REGEX = Regex("""(?:/file/|/filead/)(\d{5,12})(?:$|[/?#.])""")

        internal fun extractOpenSubtitlesFileId(track: SubtitleTrack): String? {
            if (track.id.startsWith("osleg_")) {
                val raw = track.id.removePrefix("osleg_").trim()
                if (raw.length in 5..12 && raw.all(Char::isDigit)) return raw
            }
            val url = track.downloadUrl.orEmpty()
            if (url.startsWith("os_file:")) {
                val raw = url.removePrefix("os_file:").trim()
                if (raw.length in 5..12 && raw.all(Char::isDigit)) return raw
            }
            return OS_FILE_URL_ID_REGEX.find(url)?.groupValues?.get(1)
        }

        /**
         * Merges duplicate entries when Stremio OpenSubtitles v3 and Legacy OpenSubtitles return the exact
         * same underlying OpenSubtitles file ID (e.g. `subs5.strem.io/.../file/1958230933` == `osleg_1958230933`).
         * Prevents identical files from wasting download slots and casting fake multi-peer consensus votes!
         */
        internal fun deduplicateAndMergeTracks(tracks: List<SubtitleTrack>): List<SubtitleTrack> {
            if (tracks.size <= 1) return tracks
            val mergedByKey = LinkedHashMap<String, SubtitleTrack>(tracks.size)
            for (track in tracks) {
                val osFileId = extractOpenSubtitlesFileId(track)
                val key = when {
                    osFileId != null -> "${track.language}:osfile:$osFileId"
                    !track.downloadUrl.isNullOrBlank() -> "${track.language}:url:${track.downloadUrl}"
                    else -> "${track.language}:id:${track.id}"
                }
                val existing = mergedByKey[key]
                if (existing == null) {
                    mergedByKey[key] = track
                } else {
                    // Prefer Legacy OS's native .ass/.srt archive + downloadCount, while merging any missing FPS/bilingual flags
                    val preferIncoming = (existing.id.startsWith("stv3_") && !track.id.startsWith("stv3_")) ||
                        (track.title.length > existing.title.length + 8 && existing.title == "OpenSubtitles v3")
                    val primary = if (preferIncoming) track else existing
                    val secondary = if (preferIncoming) existing else track
                    mergedByKey[key] = primary.copy(
                        fps = primary.fps ?: secondary.fps,
                        downloadCount = maxOf(primary.downloadCount, secondary.downloadCount),
                        movieHashMatched = primary.movieHashMatched || secondary.movieHashMatched,
                        isSynced = primary.isSynced || secondary.isSynced,
                        isForced = primary.isForced || secondary.isForced,
                        isBilingualHint = primary.isBilingualHint || secondary.isBilingualHint
                    )
                }
            }
            return mergedByKey.values.distinctBy { it.id }
        }

        fun parseStremioOpenSubtitlesV3Json(
            rawJson: String,
            allowedLanguages: Set<String> = setOf("en", "zh")
        ): List<SubtitleTrack> {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return emptyList()
            val subs = root["subtitles"] as? JsonArray ?: return emptyList()
            return subs.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val url = obj["url"]?.jsonPrimitive?.content?.takeIf { it.startsWith("http") }
                    ?: return@mapNotNull null
                val rawLang = obj["lang"]?.jsonPrimitive?.content.orEmpty().trim().lowercase()
                val lang = normalizeLanguage(rawLang)
                if (allowedLanguages.isNotEmpty() && lang !in allowedLanguages) return@mapNotNull null

                val id = obj["id"]?.jsonPrimitive?.content ?: url.hashCode().toString()
                val fileName = obj["subtitleFileName"]?.jsonPrimitive?.content.orEmpty()
                val richTitle = buildRichSubtitleTitle(
                    movieReleaseName = obj["movieReleaseName"]?.jsonPrimitive?.content,
                    subFileName = fileName
                ).let { if (it == "OpenSubtitles") "OpenSubtitles v3" else it }
                val matchType = obj["m"]?.jsonPrimitive?.content.orEmpty()
                val hashMatched = matchType.equals("h", ignoreCase = true)
                val ext = fileName.substringAfterLast('.', "srt").lowercase()
                    .takeIf { it in setOf("srt", "ass", "ssa", "vtt") } ?: "srt"
                val fpsFromMilli = obj["fpsMilli"]?.jsonPrimitive?.intOrNull
                    ?.takeIf { it in 15_000..65_000 }
                    ?.let { it / 1000.0 }
                val fps = fpsFromMilli ?: obj["fps"]?.jsonPrimitive?.content?.toDoubleOrNull()
                    ?.takeIf { it in 15.0..65.0 }
                val forcedFlag = isForcedSubtitleTitle(richTitle)
                val bilingualFlag = rawLang == "zhe" || hasBilingualTitleHint(richTitle)

                SubtitleTrack(
                    id = "stv3_$id",
                    language = lang,
                    title = richTitle.trim(),
                    source = if (hashMatched) SubtitleSource.OPENSUBTITLES_HASH else SubtitleSource.OPENSUBTITLES_TEXT,
                    format = ext,
                    downloadUrl = url,
                    movieHashMatched = hashMatched,
                    isSynced = hashMatched,
                    fps = fps,
                    isForced = forcedFlag,
                    isBilingualHint = bilingualFlag
                )
            }
        }

        fun parseLegacyOpenSubtitlesJson(
            rawJson: String,
            hashMatched: Boolean = false,
            expectedImdbNumericId: String? = null
        ): List<SubtitleTrack> {
            val array = runCatching { json.parseToJsonElement(rawJson) as? JsonArray }.getOrNull()
                ?: return emptyList()
            return array.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                if (obj["SubBad"]?.jsonPrimitive?.content == "1") return@mapNotNull null

                if (!expectedImdbNumericId.isNullOrBlank() && !hashMatched) {
                    val itemImdb = obj["IDMovieImdb"]?.jsonPrimitive?.content?.trim()?.trimStart('0').orEmpty()
                    if (itemImdb.isNotEmpty() && itemImdb != expectedImdbNumericId) {
                        return@mapNotNull null
                    }
                }

                val url = obj["SubDownloadLink"]?.jsonPrimitive?.content?.takeIf { it.startsWith("http") }
                    ?: return@mapNotNull null
                val id = obj["IDSubtitleFile"]?.jsonPrimitive?.content ?: url.hashCode().toString()
                val rawSubLang = obj["SubLanguageID"]?.jsonPrimitive?.content.orEmpty().trim().lowercase()
                val lang = normalizeLanguage(rawSubLang)
                val release = buildRichSubtitleTitle(
                    movieReleaseName = obj["MovieReleaseName"]?.jsonPrimitive?.content,
                    subFileName = obj["SubFileName"]?.jsonPrimitive?.content
                )
                val matchedBy = obj["MatchedBy"]?.jsonPrimitive?.content.orEmpty()
                val isHash = hashMatched || matchedBy.equals("moviehash", ignoreCase = true)
                val format = obj["SubFormat"]?.jsonPrimitive?.content?.lowercase()
                    ?.takeIf { it in setOf("srt", "ass", "ssa", "vtt") } ?: "srt"
                val fps = obj["MovieFPS"]?.jsonPrimitive?.content?.toDoubleOrNull()
                    ?.takeIf { it in 15.0..65.0 }
                val downloads = obj["SubDownloadsCnt"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
                val forcedFlag = obj["SubForeignPartsOnly"]?.jsonPrimitive?.content == "1" ||
                    isForcedSubtitleTitle(release)
                val bilingualFlag = rawSubLang == "zhe" || hasBilingualTitleHint(release)

                SubtitleTrack(
                    id = "osleg_$id",
                    language = lang,
                    title = release.trim(),
                    source = if (isHash) SubtitleSource.OPENSUBTITLES_HASH else SubtitleSource.OPENSUBTITLES_TEXT,
                    format = format,
                    downloadUrl = url,
                    movieHashMatched = isHash,
                    isSynced = isHash,
                    fps = fps,
                    downloadCount = downloads,
                    isForced = forcedFlag,
                    isBilingualHint = bilingualFlag
                )
            }
        }

        fun parseOpenSubtitlesJson(rawJson: String): List<SubtitleTrack> {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return emptyList()
            val data = root["data"]?.jsonArray ?: return emptyList()

            return data.mapNotNull { elem ->
                val obj = elem.jsonObject
                val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val attrs = obj["attributes"]?.jsonObject ?: return@mapNotNull null
                val lang = normalizeLanguage(attrs["language"]?.jsonPrimitive?.content)
                val release = attrs["release"]?.jsonPrimitive?.content ?: "OpenSubtitles"
                val hashMatch = attrs["moviehash_match"]?.jsonPrimitive?.booleanOrNull ?: false
                val fileObj = attrs["files"]?.jsonArray?.firstOrNull()?.jsonObject
                val fileId = fileObj?.get("file_id")?.jsonPrimitive?.intOrNull
                val fileName = fileObj?.get("file_name")?.jsonPrimitive?.content ?: release
                val ext = fileName.substringAfterLast('.', "srt").lowercase()
                val fps = attrs["fps"]?.jsonPrimitive?.content?.toDoubleOrNull()?.takeIf { it in 15.0..65.0 }
                val dlCount = attrs["download_count"]?.jsonPrimitive?.intOrNull ?: 0
                val forced = (attrs["foreign_parts_only"]?.jsonPrimitive?.booleanOrNull == true) ||
                    isForcedSubtitleTitle("$release $fileName")

                SubtitleTrack(
                    id = "os_$id",
                    language = lang,
                    title = buildRichSubtitleTitle(release, fileName),
                    source = if (hashMatch) SubtitleSource.OPENSUBTITLES_HASH else SubtitleSource.OPENSUBTITLES_TEXT,
                    format = ext,
                    downloadUrl = fileId?.let { "os_file:$it" },
                    movieHashMatched = hashMatch,
                    isSynced = hashMatch,
                    fps = fps,
                    downloadCount = dlCount,
                    isForced = forced
                )
            }
        }

        fun parseSubDlJson(rawJson: String): List<SubtitleTrack> {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return emptyList()
            val subs = root["subtitles"]?.jsonArray ?: return emptyList()
            return subs.mapIndexedNotNull { idx, elem ->
                val obj = elem.jsonObject
                val url = obj["url"]?.jsonPrimitive?.content ?: return@mapIndexedNotNull null
                val fullUrl = if (url.startsWith("http")) url else "https://dl.subdl.com$url"
                val lang = normalizeLanguage(obj["lang"]?.jsonPrimitive?.content)
                val releaseName = obj["release_name"]?.jsonPrimitive?.content ?: "SubDL #$idx"
                SubtitleTrack(
                    id = "subdl_$idx",
                    language = lang,
                    title = releaseName,
                    source = SubtitleSource.SUBDL,
                    downloadUrl = fullUrl
                )
            }
        }

        fun parseAssrtJson(rawJson: String): List<SubtitleTrack> {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return emptyList()
            val subs = root["sub"]?.jsonObject?.get("subs")?.jsonArray ?: return emptyList()
            return subs.mapNotNull { elem ->
                val obj = elem.jsonObject
                val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val title = obj["native_name"]?.jsonPrimitive?.content
                    ?: obj["videoname"]?.jsonPrimitive?.content
                    ?: "ASSRT #$id"
                SubtitleTrack(
                    id = "assrt_$id",
                    language = "zh",
                    title = title,
                    source = SubtitleSource.ASSRT,
                    isBilingualHint = hasBilingualTitleHint(title)
                )
            }
        }

        fun parseAssrtDetailUrl(rawJson: String): String? {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return null
            val subObj = root["sub"]?.jsonObject?.get("subs")?.jsonArray
                ?.firstOrNull()?.jsonObject ?: return null

            val fileList = subObj["filelist"] as? JsonArray
            if (fileList != null) {
                val candidates = fileList.mapNotNull { elem ->
                    val obj = elem.jsonObject
                    val fileName = obj["f"]?.jsonPrimitive?.content.orEmpty().lowercase()
                    val url = obj["url"]?.jsonPrimitive?.content?.takeIf { it.startsWith("http") }
                        ?: return@mapNotNull null
                    fileName to url
                }
                val preferred = candidates.firstOrNull { (name, _) -> name.endsWith(".srt") }
                    ?: candidates.firstOrNull { (name, _) ->
                        name.endsWith(".ass") || name.endsWith(".ssa") || name.endsWith(".vtt")
                    }
                    ?: candidates.firstOrNull()
                if (preferred != null) return preferred.second
            }

            return subObj["url"]?.jsonPrimitive?.content?.takeIf { it.startsWith("http") }
        }
    }
}
