package com.duocinema.cast

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.ArrayDeque

data class LiveTsChunk(
    val sequence: Long,
    val bytes: ByteArray,
    val isKeyframeStart: Boolean
)

/**
 * Keyframe-aligned in-memory ring buffer for `/stream/live.ts`.
 *
 * Why this is essential for DLNA renderers (`奇异果TV投屏` & `Rockchip QuickShare`):
 * 1. Renderers typically open 2-3 consecutive HTTP connections (a quick probe GET of 32-64KB to sniff PAT/PMT/SPS/PPS,
 *    followed immediately by the main playback GET connection).
 * 2. By caching chunks from the most recent IDR keyframe (`PAT + PMT + SPS/PPS + IDR`), EVERY new HTTP client
 *    receives an instant decodable keyframe on byte 0 with zero waiting!
 */
class LiveTsStreamHub(
    private val maxBufferedChunks: Int = 280 // ~5-6 seconds of video+audio chunks (covers >= 2 full 2s GOPs)
) {
    private val lock = Any()
    private val ring = ArrayDeque<LiveTsChunk>(maxBufferedChunks + 8)
    private var nextSeq = 1L

    @Volatile
    private var active = false

    private val signal = MutableSharedFlow<Long>(extraBufferCapacity = 64)

    fun isActive(): Boolean = active

    fun startNewSession() {
        synchronized(lock) {
            ring.clear()
            nextSeq = 1L
            active = true
        }
        signal.tryEmit(0L)
    }

    fun stopSession() {
        synchronized(lock) {
            active = false
            ring.clear()
        }
        signal.tryEmit(-1L)
    }

    fun publishChunk(bytes: ByteArray, isKeyframeStart: Boolean) {
        if (bytes.isEmpty()) return
        val seq: Long
        synchronized(lock) {
            if (!active) return
            seq = nextSeq++
            ring.addLast(LiveTsChunk(seq, bytes, isKeyframeStart))
            while (ring.size > maxBufferedChunks) {
                ring.removeFirst()
            }
        }
        signal.tryEmit(seq)
    }

    fun hasKeyframeReady(): Boolean = synchronized(lock) {
        active && ring.any { it.isKeyframeStart }
    }

    /**
     * Returns the initial burst starting right at the latest IDR keyframe (so the client decodes immediately
     * without macroblock artifacts), or `emptyList()` if the encoder hasn't produced its first keyframe yet.
     */
    fun snapshotFromLatestKeyframe(): List<LiveTsChunk> = synchronized(lock) {
        if (!active || ring.isEmpty()) return emptyList()
        val list = ring.toList()
        val lastKeyIdx = list.indexOfLast { it.isKeyframeStart }
        if (lastKeyIdx >= 0) list.subList(lastKeyIdx, list.size) else emptyList()
    }

    fun pollChunksAfter(lastSeenSeq: Long): List<LiveTsChunk> = synchronized(lock) {
        if (!active || ring.isEmpty()) return emptyList()
        val out = ArrayList<LiveTsChunk>()
        for (c in ring) {
            if (c.sequence > lastSeenSeq) {
                out.add(c)
            }
        }
        out
    }

    suspend fun awaitNextSignal(timeoutMs: Long = 250L) {
        withTimeoutOrNull(timeoutMs) {
            signal.first()
        }
    }
}
