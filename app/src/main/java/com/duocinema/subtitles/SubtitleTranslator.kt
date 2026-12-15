package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import com.duocinema.domain.model.SupportedLanguages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Free batch fallback translator (EN -> ZH or ZH -> EN) without Google Play Services,
 * backed by a local file cache so translated subtitles load instantaneously on replay.
 */
class SubtitleTranslator(
    private val cacheDir: File,
    private val httpClient: OkHttpClient = defaultClient(),
    private val batchTranslateFn: (suspend (texts: List<String>, sourceLang: String, targetLang: String) -> List<String>)? = null
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun translateCues(
        cues: List<SubtitleCue>,
        sourceLang: String,
        targetLang: String,
        cacheKey: String,
        priorityPositionMs: Long = 0L,
        onPartialProgress: ((List<SubtitleCue>) -> Unit)? = null
    ): List<SubtitleCue> = withContext(Dispatchers.IO) {
        if (cues.isEmpty()) return@withContext emptyList()

        cacheDir.mkdirs()
        val safeKey = cacheKey.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val cacheFile = File(cacheDir, "${safeKey}_${sourceLang}_${targetLang}.json")

        if (cacheFile.exists()) {
            val cached = runCatching {
                json.decodeFromString<List<SubtitleCue>>(cacheFile.readText(Charsets.UTF_8))
            }.getOrNull()
            if (!cached.isNullOrEmpty() && cached.size == cues.size) {
                return@withContext cached
            }
        }

        val translatedCues = cues.toMutableList()
        val rawBatches = buildBatches(cues)
        // Prioritize batches closest to the viewer's current playback timestamp so subtitles appear in ~1.5s!
        val orderedBatches = rawBatches.sortedBy { batchIndices ->
            val firstCue = cues[batchIndices.first()]
            val lastCue = cues[batchIndices.last()]
            when {
                priorityPositionMs in firstCue.startMs..lastCue.endMs -> 0L
                firstCue.startMs >= priorityPositionMs -> firstCue.startMs - priorityPositionMs
                else -> (priorityPositionMs - lastCue.endMs) + 3_600_000L
            }
        }

        val mutex = Mutex()
        val semaphore = Semaphore(PARALLEL_TRANSLATE_WORKERS)
        var anyTranslated = false
        var completedBatches = 0

        // Translate the immediate first 2 batches right around playback position FIRST and push immediately to UI!
        val immediateBatches = orderedBatches.take(2)
        val remainingBatches = orderedBatches.drop(2)

        suspend fun runBatch(batchIndices: List<Int>) {
            val slice = batchIndices.map { cues[it] }
            val texts = slice.map { it.text }
            val translatedTexts = semaphore.withPermit {
                runCatching {
                    batchTranslateFn?.invoke(texts, sourceLang, targetLang)
                        ?: translateBatchRemote(texts, sourceLang, targetLang)
                }.getOrNull()
            }
            if (translatedTexts != null && translatedTexts.size == slice.size) {
                var snapshotToEmit: List<SubtitleCue>? = null
                mutex.withLock {
                    anyTranslated = true
                    completedBatches++
                    for (i in batchIndices.indices) {
                        val cueIdx = batchIndices[i]
                        translatedCues[cueIdx] = cues[cueIdx].copy(text = translatedTexts[i])
                    }
                    if (onPartialProgress != null && (completedBatches <= 2 || completedBatches % 6 == 0)) {
                        snapshotToEmit = translatedCues.toList()
                    }
                }
                snapshotToEmit?.let { onPartialProgress?.invoke(it) }
            }
        }

        coroutineScope {
            immediateBatches.map { batch -> async { runBatch(batch) } }.awaitAll()
            remainingBatches.map { batch -> async { runBatch(batch) } }.awaitAll()
        }

        if (anyTranslated) {
            runCatching {
                cacheFile.writeText(json.encodeToString(translatedCues.toList()), Charsets.UTF_8)
            }
        }

        translatedCues.toList()
    }

    private fun translateBatchRemote(
        texts: List<String>,
        sourceLang: String,
        targetLang: String
    ): List<String> {
        val joined = texts.joinToString(BATCH_SEPARATOR)
        val sl = SupportedLanguages.translateCodeFor(sourceLang)
        val tl = SupportedLanguages.translateCodeFor(targetLang)
        val encoded = URLEncoder.encode(joined, StandardCharsets.UTF_8.name())
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=$tl&dt=t&q=$encoded"

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .build()

        val body = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            resp.body?.string() ?: error("Empty response")
        }

        val root = json.parseToJsonElement(body).jsonArray
        val segments = root.firstOrNull()?.jsonArray ?: error("Unexpected translate response")
        val combined = buildString {
            for (seg in segments) {
                val piece = seg.jsonArray.firstOrNull()?.jsonPrimitive?.content.orEmpty()
                append(piece)
            }
        }

        val split = combined.split(Regex("\\s*\\|\\|\\|DUO_SEP\\|\\|\\|\\s*"))
        return if (split.size == texts.size) {
            split.map { it.trim() }
        } else {
            // Fallback per-line if separator was altered
            texts.map { single ->
                runCatching { translateSingleRemote(single, sl, tl) }.getOrDefault(single)
            }
        }
    }

    private fun translateSingleRemote(text: String, sl: String, tl: String): String {
        val encoded = URLEncoder.encode(text, StandardCharsets.UTF_8.name())
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=$tl&dt=t&q=$encoded"
        val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
        return httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use text
            val body = resp.body?.string() ?: return@use text
            val root = json.parseToJsonElement(body).jsonArray
            val segments = root.firstOrNull()?.jsonArray ?: return@use text
            segments.joinToString("") { it.jsonArray.firstOrNull()?.jsonPrimitive?.content.orEmpty() }
                .ifBlank { text }
        }
    }

    companion object {
        internal const val BATCH_SEPARATOR = "\n|||DUO_SEP|||\n"
        internal const val MAX_BATCH_SIZE = 20
        internal const val MAX_ENCODED_QUERY_LENGTH = 1500
        private const val PARALLEL_TRANSLATE_WORKERS = 4

        internal fun buildBatches(
            cues: List<SubtitleCue>,
            maxBatchSize: Int = MAX_BATCH_SIZE,
            maxEncodedQueryLength: Int = MAX_ENCODED_QUERY_LENGTH
        ): List<List<Int>> {
            if (cues.isEmpty()) return emptyList()
            val sepEncodedLen = URLEncoder.encode(BATCH_SEPARATOR, StandardCharsets.UTF_8.name()).length
            val batches = mutableListOf<List<Int>>()
            var current = mutableListOf<Int>()
            var currentEncodedLen = 0

            for (i in cues.indices) {
                val cueEncodedLen = URLEncoder.encode(cues[i].text, StandardCharsets.UTF_8.name()).length
                val projectedLen = if (current.isEmpty()) {
                    cueEncodedLen
                } else {
                    currentEncodedLen + sepEncodedLen + cueEncodedLen
                }

                if (current.isNotEmpty() && (current.size >= maxBatchSize || projectedLen > maxEncodedQueryLength)) {
                    batches.add(current)
                    current = mutableListOf(i)
                    currentEncodedLen = cueEncodedLen
                } else {
                    current.add(i)
                    currentEncodedLen = projectedLen
                }
            }
            if (current.isNotEmpty()) {
                batches.add(current)
            }
            return batches
        }

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }
}
