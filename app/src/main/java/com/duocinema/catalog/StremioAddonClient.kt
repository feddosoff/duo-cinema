package com.duocinema.catalog

import com.duocinema.domain.model.MovieItem
import com.duocinema.domain.model.TorrentCandidate
import com.duocinema.torrent.TorrentScorer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit

data class StremioAddonManifest(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val baseUrl: String,
    val manifestUrl: String,
    val hasCatalogSearch: Boolean,
    val hasMovieStreams: Boolean,
    val searchableCatalogIds: List<Pair<String, String>> // (type, catalogId)
)

/**
 * Clean, 100% protocol-compliant Stremio Add-on client (`manifest.json`, `/catalog`, `/stream`).
 *
 * DuoCinema ships with ZERO hardcoded piracy sites or torrent indexers. Users may install any
 * third-party Stremio-compatible catalog/stream add-on URL they choose (self-hosted Jellyfin/Plex
 * bridges, Internet Archive, legal streaming catalogs, or community add-ons).
 */
class StremioAddonClient(
    private val httpClient: OkHttpClient = defaultClient()
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetchManifest(rawManifestUrl: String): StremioAddonManifest? = withContext(Dispatchers.IO) {
        val normalizedUrl = normalizeManifestUrl(rawManifestUrl) ?: return@withContext null
        val req = Request.Builder()
            .url(normalizedUrl)
            .header("User-Agent", "DuoCinema/1.0")
            .build()
        val body = runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()
            }
        }.getOrNull() ?: return@withContext null
        parseManifestJson(body, normalizedUrl)
    }

    suspend fun searchAcrossAddons(
        query: String,
        addonUrls: List<String>
    ): List<MovieItem> = coroutineScope {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return@coroutineScope emptyList()

        // Always search built-in public-domain catalog first
        val demoMatches = PublicDomainCatalog.search(cleanQuery)
        if (addonUrls.isEmpty()) return@coroutineScope demoMatches

        val manifests = addonUrls.map { url ->
            async(Dispatchers.IO) { fetchManifest(url) }
        }.awaitAll().filterNotNull()

        val catalogHits = manifests
            .filter { it.hasCatalogSearch }
            .flatMap { manifest ->
                manifest.searchableCatalogIds.take(2).map { (type, catId) ->
                    async(Dispatchers.IO) {
                        fetchCatalogSearch(manifest, type, catId, cleanQuery)
                    }
                }
            }.awaitAll().flatten()

        // Also query public Cinemeta metadata if user installed stream-only add-ons without a catalog add-on
        val needMetaSearch = catalogHits.isEmpty() && manifests.any { it.hasMovieStreams }
        val metaHits = if (needMetaSearch) {
            fetchCinemetaSearch(cleanQuery)
        } else {
            emptyList()
        }

        val combined = (demoMatches + catalogHits + metaHits)
            .distinctBy { it.imdbId?.lowercase(Locale.ROOT) ?: it.id.lowercase(Locale.ROOT) }
            .take(25)

        val streamAddons = manifests.filter { it.hasMovieStreams }
        if (streamAddons.isEmpty()) return@coroutineScope combined

        // Enrich top 6 search matches with streams from installed stream add-ons
        combined.mapIndexed { idx, movie ->
            if (idx < 6 && movie.candidates.isEmpty() && !movie.imdbId.isNullOrBlank()) {
                async(Dispatchers.IO) {
                    val streams = fetchStreamsFromManifests(movie.imdbId, streamAddons)
                    if (streams.isNotEmpty()) {
                        val ranked = TorrentScorer.rank(streams)
                        movie.copy(candidates = ranked, bestCandidate = ranked.firstOrNull())
                    } else movie
                }
            } else {
                async { movie }
            }
        }.awaitAll()
    }

    suspend fun fetchStreamsForImdb(
        imdbId: String,
        addonUrls: List<String>
    ): List<TorrentCandidate> = coroutineScope {
        val manifests = addonUrls.map { async(Dispatchers.IO) { fetchManifest(it) } }
            .awaitAll()
            .filterNotNull()
            .filter { it.hasMovieStreams }
        fetchStreamsFromManifests(imdbId, manifests)
    }

    private suspend fun fetchStreamsFromManifests(
        imdbId: String,
        streamAddons: List<StremioAddonManifest>
    ): List<TorrentCandidate> = coroutineScope {
        if (imdbId.isBlank() || streamAddons.isEmpty()) return@coroutineScope emptyList()
        val encodedId = URLEncoder.encode(imdbId.trim(), StandardCharsets.UTF_8.name())
        streamAddons.map { addon ->
            async(Dispatchers.IO) {
                val url = "${addon.baseUrl}/stream/movie/$encodedId.json"
                val req = Request.Builder().url(url).header("User-Agent", "DuoCinema/1.0").build()
                val body = runCatching {
                    httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        resp.body?.string()
                    }
                }.getOrNull() ?: return@async emptyList()
                parseStreamsJson(body, addon.name)
            }
        }.awaitAll().flatten()
    }

    private fun fetchCatalogSearch(
        manifest: StremioAddonManifest,
        type: String,
        catalogId: String,
        query: String
    ): List<MovieItem> = runCatching {
        val enc = URLEncoder.encode(query, StandardCharsets.UTF_8.name()).replace("+", "%20")
        val url = "${manifest.baseUrl}/catalog/$type/$catalogId/search=$enc.json"
        val req = Request.Builder().url(url).header("User-Agent", "DuoCinema/1.0").build()
        val body = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching emptyList()
            resp.body?.string()
        } ?: return@runCatching emptyList()
        parseCatalogJson(body)
    }.getOrDefault(emptyList())

    /**
     * Public IMDb metadata lookup (Cinemeta — official open Stremio metadata catalog, contains NO streams).
     */
    suspend fun resolveImdbMetadataForRawTitle(rawTitle: String): MovieItem? = withContext(Dispatchers.IO) {
        val (cleanTitle, targetYear) = extractCleanMovieTitleAndYear(rawTitle)
        if (cleanTitle.length < 2) return@withContext null
        val candidates = fetchCinemetaSearch(cleanTitle)
        if (candidates.isEmpty()) return@withContext null
        if (targetYear != null) {
            candidates.firstOrNull { it.year == targetYear } ?: candidates.first()
        } else {
            candidates.first()
        }
    }

    private fun fetchCinemetaSearch(query: String): List<MovieItem> = runCatching {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name()).replace("+", "%20")
        val url = "https://v3-cinemeta.strem.io/catalog/movie/top/search=$enc.json"
        val req = Request.Builder().url(url).header("User-Agent", "DuoCinema/1.0").build()
        val body = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching emptyList()
            resp.body?.string()
        } ?: return@runCatching emptyList()
        parseCatalogJson(body)
    }.getOrDefault(emptyList())

    fun parseManifestJson(rawJson: String, manifestUrl: String): StremioAddonManifest? = runCatching {
        val obj = json.parseToJsonElement(rawJson).jsonObject
        val id = obj["id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val name = obj["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: id
        val version = obj["version"]?.jsonPrimitive?.content ?: "1.0.0"
        val desc = obj["description"]?.jsonPrimitive?.content.orEmpty()
        val baseUrl = manifestUrl.removeSuffix("/manifest.json").trimEnd('/')

        val resources = obj["resources"] as? JsonArray
        val hasStreamResource = resources?.any { res ->
            when (res) {
                is JsonObject -> res["name"]?.jsonPrimitive?.content == "stream"
                else -> res.jsonPrimitive.content == "stream"
            }
        } ?: false

        val searchableCatalogs = mutableListOf<Pair<String, String>>()
        val catalogs = obj["catalogs"] as? JsonArray
        catalogs?.forEach { elem ->
            val cat = elem as? JsonObject ?: return@forEach
            val type = cat["type"]?.jsonPrimitive?.content ?: return@forEach
            val catId = cat["id"]?.jsonPrimitive?.content ?: return@forEach
            val extra = cat["extra"] as? JsonArray
            val supportsSearch = extra?.any { ex ->
                (ex as? JsonObject)?.get("name")?.jsonPrimitive?.content == "search"
            } == true
            if (supportsSearch && type == "movie") {
                searchableCatalogs.add(type to catId)
            }
        }

        StremioAddonManifest(
            id = id,
            name = name,
            version = version,
            description = desc,
            baseUrl = baseUrl,
            manifestUrl = manifestUrl,
            hasCatalogSearch = searchableCatalogs.isNotEmpty(),
            hasMovieStreams = hasStreamResource,
            searchableCatalogIds = searchableCatalogs
        )
    }.getOrNull()

    fun parseCatalogJson(rawJson: String): List<MovieItem> = runCatching {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val metas = root["metas"] as? JsonArray ?: return@runCatching emptyList()
        metas.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val poster = obj["poster"]?.jsonPrimitive?.content?.takeIf { it.startsWith("http") }
            val yearRaw = obj["releaseInfo"]?.jsonPrimitive?.content ?: obj["year"]?.jsonPrimitive?.content
            val year = Regex("""\b(19|20)\d{2}\b""").find(yearRaw.orEmpty())?.value?.toIntOrNull()
            val imdbId = if (id.startsWith("tt", ignoreCase = true)) id else obj["imdb_id"]?.jsonPrimitive?.content
            MovieItem(
                id = imdbId ?: id,
                title = name,
                year = year,
                imdbId = imdbId,
                posterUrl = poster
            )
        }
    }.getOrDefault(emptyList())

    fun parseStreamsJson(rawJson: String, addonName: String): List<TorrentCandidate> = runCatching {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val streams = root["streams"] as? JsonArray ?: return@runCatching emptyList()
        streams.mapIndexedNotNull { idx, elem ->
            val obj = elem as? JsonObject ?: return@mapIndexedNotNull null
            val directUrl = obj["url"]?.jsonPrimitive?.content?.takeIf {
                it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
            }
            val infoHash = obj["infoHash"]?.jsonPrimitive?.content?.trim()?.lowercase(Locale.ROOT)
                ?.takeIf { it.length == 40 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }

            val title = obj["title"]?.jsonPrimitive?.content
                ?: obj["description"]?.jsonPrimitive?.content
                ?: obj["name"]?.jsonPrimitive?.content
                ?: "$addonName #$idx"
            val singleLineTitle = title.lines().firstOrNull { it.isNotBlank() }?.trim() ?: title.trim()

            val seeds = Regex("""👤\s*(\d+)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
                ?: if (directUrl != null) 500 else 15
            val sizeBytes = parseSizeBytesFromText(title)
            val quality = extractQuality(title)

            when {
                directUrl != null -> TorrentCandidate(
                    id = "http_${addonName.hashCode()}_$idx",
                    title = singleLineTitle,
                    magnetUri = directUrl,
                    infoHash = "http_${absHash(directUrl)}",
                    source = addonName,
                    seeders = seeds,
                    leechers = 0,
                    sizeBytes = sizeBytes,
                    quality = quality
                )
                infoHash != null -> {
                    val trackerSources = (obj["sources"] as? JsonArray)
                        ?.mapNotNull { it.jsonPrimitive.content.takeIf { s -> s.startsWith("tracker:") } }
                        ?.map { it.removePrefix("tracker:") }
                        .orEmpty()
                    val magnet = buildMagnetUri(infoHash, singleLineTitle, trackerSources)
                    TorrentCandidate(
                        id = "addon_${infoHash.take(12)}_$idx",
                        title = singleLineTitle,
                        magnetUri = magnet,
                        infoHash = infoHash,
                        source = addonName,
                        seeders = seeds,
                        leechers = 0,
                        sizeBytes = sizeBytes,
                        quality = quality
                    )
                }
                else -> null
            }
        }
    }.getOrDefault(emptyList())

    companion object {
        val OPEN_PUBLIC_TRACKERS = listOf(
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://explodie.org:6969/announce",
            "https://tracker.tamersunion.org:443/announce"
        )

        fun normalizeManifestUrl(raw: String): String? {
            var clean = raw.trim()
            if (clean.startsWith("stremio://", ignoreCase = true)) {
                clean = "https://" + clean.removePrefix("stremio://")
            }
            if (!clean.startsWith("http://", ignoreCase = true) &&
                !clean.startsWith("https://", ignoreCase = true)
            ) {
                return null
            }
            val uri = runCatching { URI(clean) }.getOrNull() ?: return null
            if (uri.host.isNullOrBlank()) return null
            return if (clean.endsWith("/manifest.json", ignoreCase = true)) {
                clean
            } else {
                clean.trimEnd('/') + "/manifest.json"
            }
        }

        fun buildMagnetUri(
            infoHash: String,
            displayName: String,
            extraTrackers: List<String> = emptyList()
        ): String {
            val cleanHash = infoHash.trim().lowercase(Locale.ROOT)
            val dn = URLEncoder.encode(displayName.trim().ifBlank { cleanHash }, StandardCharsets.UTF_8.name())
            val trackers = (extraTrackers + OPEN_PUBLIC_TRACKERS).distinct()
            val trParams = trackers.joinToString("") {
                "&tr=${URLEncoder.encode(it, StandardCharsets.UTF_8.name())}"
            }
            return "magnet:?xt=urn:btih:$cleanHash&dn=$dn$trParams"
        }

        fun enrichMagnetUri(magnetUri: String): String {
            if (!magnetUri.startsWith("magnet:?", ignoreCase = true)) return magnetUri
            val existingLower = magnetUri.lowercase(Locale.ROOT)
            val missing = OPEN_PUBLIC_TRACKERS.filter { tr ->
                val enc = URLEncoder.encode(tr, StandardCharsets.UTF_8.name()).lowercase(Locale.ROOT)
                !existingLower.contains(enc) && !existingLower.contains(tr.lowercase(Locale.ROOT))
            }
            if (missing.isEmpty()) return magnetUri
            val suffix = missing.joinToString("") {
                "&tr=${URLEncoder.encode(it, StandardCharsets.UTF_8.name())}"
            }
            return magnetUri + suffix
        }

        fun parseMagnetUri(magnetUri: String): TorrentCandidate? {
            val trimmed = magnetUri.trim()
            if (!trimmed.startsWith("magnet:?", ignoreCase = true)) return null
            val hashMatch = Regex("""btih:([A-Fa-f0-9]{40})""").find(trimmed) ?: return null
            val infoHash = hashMatch.groupValues[1].lowercase(Locale.ROOT)
            val dnRaw = Regex("""[?&]dn=([^&]+)""").find(trimmed)?.groupValues?.get(1)
            val title = dnRaw?.let {
                runCatching { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }.getOrNull()
            }?.takeIf { it.isNotBlank() } ?: "Magnet ($infoHash)"
            return TorrentCandidate(
                id = "mag_${infoHash.take(12)}",
                title = title,
                magnetUri = enrichMagnetUri(trimmed),
                infoHash = infoHash,
                source = "Magnet",
                seeders = 10,
                leechers = 0,
                sizeBytes = 0L,
                quality = extractQuality(title)
            )
        }

        fun extractCleanMovieTitleAndYear(rawReleaseTitle: String): Pair<String, Int?> {
            val normalized = rawReleaseTitle
                .replace('.', ' ')
                .replace('_', ' ')
                .replace(Regex("""\[[^\]]*]"""), " ")
                .trim()
            val yearMatch = Regex("""\b(19\d{2}|20\d{2})\b""").find(normalized)
            val year = yearMatch?.value?.toIntOrNull()
            val rawName = if (yearMatch != null && yearMatch.range.first > 1) {
                normalized.substring(0, yearMatch.range.first)
            } else {
                normalized.replace(
                    Regex("""\b(2160p|1080p|720p|480p|4k|bluray|web-?dl|webrip|hdr10?|x264|x265|hevc|h\.?264|h\.?265|mkv|mp4)\b.*""", RegexOption.IGNORE_CASE),
                    ""
                )
            }
            val clean = rawName
                .replace(Regex("""[()\-]+$"""), "")
                .replace(Regex("""\s+"""), " ")
                .trim()
            return clean to year
        }

        fun extractQuality(text: String): String {
            val lower = text.lowercase(Locale.ROOT)
            return when {
                lower.contains("2160p") || lower.contains("4k") -> "2160p"
                lower.contains("1080p") -> "1080p"
                lower.contains("720p") -> "720p"
                lower.contains("480p") -> "480p"
                else -> "HD"
            }
        }

        private fun parseSizeBytesFromText(text: String): Long {
            val match = Regex("""(\d+(?:\.\d+)?)\s*(GB|GiB|MB|MiB)""", RegexOption.IGNORE_CASE).find(text)
                ?: return 0L
            val num = match.groupValues[1].toDoubleOrNull() ?: return 0L
            val unit = match.groupValues[2].lowercase(Locale.ROOT)
            return when {
                unit.startsWith("g") -> (num * 1024.0 * 1024.0 * 1024.0).toLong()
                unit.startsWith("m") -> (num * 1024.0 * 1024.0).toLong()
                else -> 0L
            }
        }

        private fun absHash(value: String): String =
            (value.hashCode().toLong() and 0x7FFFFFFFL).toString(16)

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }
}
