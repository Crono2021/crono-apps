package com.cineflix.android.ui.player

import android.util.Log
import com.cineflix.android.TelegramEngine
import com.cineflix.android.ui.player.cast.DlnaDevice
import com.cineflix.android.ui.player.cast.DlnaSoapBuilder
import com.cineflix.android.ui.player.cast.MatroskaEbmlTrackPatcher
import com.cineflix.android.ui.player.cast.MatroskaSubtitleSrtExtractor
import com.cineflix.android.ui.player.cast.transcode.LiveTranscodeManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * LocalStreamServer — Ultra-lightweight local HTTP server inspired by Oliyo.
 *
 * Uses raw Java ServerSocket to serve byte-range requests directly to ExoPlayer/LibVLC,
 * Google Cast (Chromecast / Android TV), and native UPnP/DLNA Smart TVs (Samsung Tizen,
 * Samsung Orsay 2010-2014, LG webOS, Sony Bravia, Hisense, Roku).
 *
 * Optimizations for Instant Startup & Smart TV Casting:
 *  1. Initial probe/header requests (<512KB) use fast 256KB-512KB chunks for instant response (<100ms).
 *  2. Checks TDLib cache (readFilePartSync) before downloading to serve repeat ranges in 0ms.
 *  3. Binds to wildcard (0.0.0.0) on a free dynamic port, allowing local ExoPlayer (127.0.0.1),
 *     Google Cast ($wifiIp), and DLNA Smart TVs ($wifiIp) to use the same fast server.
 *  4. Serves full DLNA 1.5 headers (transferMode.dlna.org, contentFeatures.dlna.org), Samsung Orsay
 *     legacy `video/x-mkv` compatibility (`/stream/cineflix_orsay.mkv`), CORS headers, proper HTTP 200
 *     vs HTTP 206, magic-byte container detection, parallel tail-probe tolerance, and zero-transcoding
 *     in-place Matroska EBML `<Tracks>` patching so Audio & Subtitle selection from the phone controls
 *     what the Smart TV plays with 0 byte-size change.
 */
class LocalStreamServer internal constructor(
    private val engine: TelegramEngine?,
    private val localPrefetchBufferBytes: Long = DEFAULT_LOCAL_PREFETCH_BUFFER_BYTES,
    private val customRangeReader: ((fileId: Int, offset: Long, count: Long, fileSizeHint: Long, isCancelled: (() -> Boolean)?) -> ByteArray?)? = null,
    private val customSlotReleaser: ((fileId: Int) -> Unit)? = null,
    private val customCacheBudgetProvider: (() -> Pair<Long, Long>)? = null
) {

    constructor(
        engine: TelegramEngine,
        localPrefetchBufferBytes: Long = DEFAULT_LOCAL_PREFETCH_BUFFER_BYTES
    ) : this(engine, localPrefetchBufferBytes, null, null, null)

    data class ContainerSpec(
        val extension: String,
        val mimeType: String
    )

    data class DlnaStreamPlan(
        val primaryUrl: String,
        val primaryMime: String,
        val isPrimaryLiveTranscode: Boolean = false,
        val primaryBaseOffsetMs: Long = 0L,
        val subtitleSrtUrl: String? = null,
        val fallbackUrl: String? = null,
        val fallbackMime: String? = null,
        val isFallbackLiveTranscode: Boolean = false,
        val fallbackBaseOffsetMs: Long = 0L,
        val isHevcVideo: Boolean = false
    )

    companion object {
        private const val TAG = "LocalStreamServer"
        private const val PROBE_CHUNK_SIZE = 256L * 1024L        // 256 KB for instant header / probe reads
        private const val FIRST_CHUNK_SIZE = 512L * 1024L        // 512 KB for instant initial video frame
        private const val SECOND_CHUNK_SIZE = 1024L * 1024L      // 1 MB fast second chunk after initial frame
        private const val STREAM_CHUNK_SIZE = 2097152L           // 2 MB warm-up step
        private const val STEADY_PREFETCH_CHUNK_SIZE = 4L * 1024L * 1024L // 4 MB universal steady-state read-ahead chunk
        private const val DEFAULT_LOCAL_PREFETCH_BUFFER_BYTES = 4L * 1024L * 1024L // 4 MB base local double-buffer
        private const val MAX_PREFETCH_BUFFER_BYTES = 16L * 1024L * 1024L // 16 MB RAM read-ahead queue (~14s of 1080p video for Chromecast/DLNA)
        private const val SOCKET_WRITE_SLICE_BYTES = 256 * 1024  // 256 KB sub-slices for smooth non-bursty TCP streaming
        private const val ALIGNMENT = 131072L                   // 128 KB (TDLib MTProto block alignment)
        private const val STORAGE_SAMPLE_BYTES = 8L * 1024L * 1024L
        private const val PARALLEL_PROBE_MAX_BYTES = 16L * 1024L * 1024L // <= 16 MB tail/moov/Cues probes run in parallel without killing stream socket
        private const val NON_EOF_BOUNDED_PROBE_MAX_BYTES = 4L * 1024L * 1024L // <= 4 MB non-EOF bounded probes (e.g. header / index sniff)
        private const val MAX_PINNED_TAIL_SLICE_BYTES = 8L * 1024L * 1024L // <= 8 MB tail moov/Cues pinned in RAM
        private const val MAX_MATROSKA_HEADER_INSPECT_BYTES = 1024L * 1024L // 1 MB max EBML Tracks scan
        const val GOOGLE_CAST_SUBTITLE_SLOT_COUNT = 24
        const val VIRTUAL_LIVE_TS_SIZE_BYTES = LiveTranscodeManager.MAX_SAFE_32BIT_TS_SIZE_BYTES // 11,422,784 * 188 bytes (< INT32_MAX)

        internal fun isSuffixRangeHeader(rangeHeader: String?): Boolean {
            if (rangeHeader.isNullOrBlank()) return false
            if (!rangeHeader.startsWith("bytes=", ignoreCase = true)) return false
            return rangeHeader.substringAfter("=").trim().substringBefore(",").startsWith("-")
        }

        internal fun isOpenEndedRangeHeader(rangeHeader: String?): Boolean {
            if (rangeHeader.isNullOrBlank()) return false
            if (!rangeHeader.startsWith("bytes=", ignoreCase = true)) return false
            val firstRange = rangeHeader.substringAfter("=").trim().substringBefore(",")
            val dashIdx = firstRange.indexOf('-')
            if (dashIdx <= 0) return false
            return firstRange.substring(dashIdx + 1).trim().isEmpty()
        }

        /**
         * Universal double-buffer sizing across ALL single-part and multipart videos regardless of file size:
         *  - Remote Wi-Fi Cast / DLNA: up to 16 MB (`MAX_PREFETCH_BUFFER_BYTES`)
         *  - Local loopback on `>= 2 GB` RAM devices (`localPrefetchBufferBytes >= 4 MB`): 8 MB (`2 x 4 MB`)
         *  - Local loopback on `<= 1.65 GB` RAM TVs (`localPrefetchBufferBytes == 2 MB`): 4 MB (`2 x 2 MB`)
         * Always capped to [remainingStreamBytes] so tiny clips never reserve more capacity than needed.
         */
        internal fun computeEffectivePrefetchBufferBytes(
            isRemoteCastRoute: Boolean,
            localPrefetchBufferBytes: Long,
            remainingStreamBytes: Long = Long.MAX_VALUE
        ): Long {
            if (remainingStreamBytes <= 0L) return 0L
            val targetCap = when {
                isRemoteCastRoute -> MAX_PREFETCH_BUFFER_BYTES
                localPrefetchBufferBytes >= 4L * 1024L * 1024L ->
                    maxOf(localPrefetchBufferBytes, 8L * 1024L * 1024L).coerceAtMost(MAX_PREFETCH_BUFFER_BYTES)
                else ->
                    maxOf(localPrefetchBufferBytes, 4L * 1024L * 1024L).coerceAtMost(MAX_PREFETCH_BUFFER_BYTES)
            }
            return minOf(targetCap, remainingStreamBytes)
        }

        /**
         * Universal fast chunk ramp (`1 MB -> 2 MB -> 4 MB`) for local playback (after the synchronous
         * `512 KB` initial frame) and `4 MB` steady chunks for remote Cast/DLNA, strictly bounded by
         * [remainingBytes] (`requestedEnd - prefetchPos + 1`) so short videos never over-download.
         */
        internal fun computePrefetchChunkTarget(
            isRemoteCastRoute: Boolean,
            prefetchStep: Int,
            remainingBytes: Long,
            cacheReadAheadBytes: Long = -1L,
            cacheLimitBytes: Long = -1L
        ): Long {
            if (remainingBytes <= 0L) return 0L
            var rawTarget = when {
                isRemoteCastRoute -> STEADY_PREFETCH_CHUNK_SIZE
                prefetchStep <= 0 -> SECOND_CHUNK_SIZE
                prefetchStep == 1 -> STREAM_CHUNK_SIZE
                else -> STEADY_PREFETCH_CHUNK_SIZE
            }
            if (cacheLimitBytes in 1L until (48L * 1024L * 1024L)) {
                val lowDiskSteadyCap = if (cacheReadAheadBytes >= FIRST_CHUNK_SIZE) {
                    com.cineflix.android.BoundedVideoCache.alignDownToTdlibChunk((cacheReadAheadBytes * 2L) / 3L)
                        .coerceAtLeast(FIRST_CHUNK_SIZE)
                } else {
                    com.cineflix.android.BoundedVideoCache.alignDownToTdlibChunk(cacheLimitBytes / 2L)
                        .coerceAtLeast(ALIGNMENT)
                }
                rawTarget = minOf(rawTarget, lowDiskSteadyCap)
            }
            return minOf(rawTarget, remainingBytes)
        }

        /**
         * Distinguishes bounded metadata probes (`Range: bytes=0-65535`, suffix `bytes=-524288`, or
         * tail `<Cues>`/`moov` probes near EOF while a header stream is open) from open-ended playback
         * seeks (including near-EOF / post-credits seeks and segmented multi-MB media chunks).
         */
        internal fun isParallelBoundedProbeRequest(
            hasRangeHeader: Boolean,
            isSuffixRange: Boolean,
            globalStart: Long,
            requestedEnd: Long,
            activeSize: Long,
            isOpenEndedRange: Boolean = false,
            hasActiveHeaderStream: Boolean = true
        ): Boolean {
            if (!hasRangeHeader || activeSize <= 0L) return false
            val totalLength = (requestedEnd - globalStart) + 1L
            if (totalLength !in 1L..PARALLEL_PROBE_MAX_BYTES || totalLength >= activeSize) return false
            if (isSuffixRange) return true
            val reachesEof = requestedEnd >= activeSize - 1L
            if (!reachesEof) {
                return !isOpenEndedRange && totalLength <= NON_EOF_BOUNDED_PROBE_MAX_BYTES
            }
            if (isOpenEndedRange && !hasActiveHeaderStream) return false
            return globalStart > 0L && totalLength <= maxOf(PROBE_CHUNK_SIZE, activeSize / 4L)
        }

        internal fun extractMp4MvhdDurationMs(header: ByteArray?): Long {
            if (header == null || header.size < 32) return 0L
            val limit = header.size
            var pos = 0
            while (pos + 8 <= limit) {
                val rawSize = readBeU32(header, pos)
                val boxType = String(header, pos + 4, 4, StandardCharsets.ISO_8859_1)
                val headerLen: Int
                val boxEndLong: Long
                when (rawSize) {
                    1L -> {
                        if (pos + 16 > limit) break
                        headerLen = 16
                        boxEndLong = pos.toLong() + readBeU64(header, pos + 8)
                    }
                    0L -> {
                        headerLen = 8
                        boxEndLong = limit.toLong()
                    }
                    else -> {
                        if (rawSize < 8L) break
                        headerLen = 8
                        boxEndLong = pos.toLong() + rawSize
                    }
                }
                if (boxType == "moov") {
                    val moovEnd = minOf(limit.toLong(), boxEndLong).toInt()
                    var childPos = pos + headerLen
                    while (childPos + 8 <= moovEnd) {
                        val cSize = readBeU32(header, childPos)
                        val cType = String(header, childPos + 4, 4, StandardCharsets.ISO_8859_1)
                        val cHeadLen = if (cSize == 1L) 16 else 8
                        val cEndLong = when (cSize) {
                            1L -> if (childPos + 16 <= moovEnd) childPos.toLong() + readBeU64(header, childPos + 8) else break
                            0L -> moovEnd.toLong()
                            else -> if (cSize >= 8L) childPos.toLong() + cSize else break
                        }
                        val cPayload = childPos + cHeadLen
                        if (cType == "mvhd" && cPayload + 20 <= minOf(moovEnd.toLong(), cEndLong).toInt()) {
                            val version = header[cPayload].toInt() and 0xFF
                            if (version == 0 && cPayload + 20 <= limit) {
                                val timescale = readBeU32(header, cPayload + 12)
                                val duration = readBeU32(header, cPayload + 16)
                                if (timescale > 0L && duration > 0L && duration != 0xFFFFFFFFL) {
                                    return (duration * 1000L) / timescale
                                }
                            } else if (version == 1 && cPayload + 32 <= limit) {
                                val timescale = readBeU32(header, cPayload + 20)
                                val duration = readBeU64(header, cPayload + 24)
                                if (timescale > 0L && duration > 0L) {
                                    return (duration * 1000L) / timescale
                                }
                            }
                        }
                        if (cEndLong <= childPos || cEndLong > moovEnd) break
                        childPos = cEndLong.toInt()
                    }
                    return 0L
                }
                if (boxEndLong <= pos || boxEndLong > limit) break
                pos = boxEndLong.toInt()
            }
            return 0L
        }

        private fun readBeU32(b: ByteArray, off: Int): Long {
            return ((b[off].toLong() and 0xFFL) shl 24) or
                ((b[off + 1].toLong() and 0xFFL) shl 16) or
                ((b[off + 2].toLong() and 0xFFL) shl 8) or
                (b[off + 3].toLong() and 0xFFL)
        }

        private fun readBeU64(b: ByteArray, off: Int): Long {
            return (readBeU32(b, off) shl 32) or (readBeU32(b, off + 4) and 0xFFFFFFFFL)
        }

        fun sniffContainerFromHeader(header: ByteArray?, fallbackMime: String = "video/mp4"): ContainerSpec {
            if (header != null && header.size >= 12) {
                // 1. Matroska / WebM EBML magic: 1A 45 DF A3
                if (header[0] == 0x1A.toByte() &&
                    header[1] == 0x45.toByte() &&
                    header[2] == 0xDF.toByte() &&
                    header[3] == 0xA3.toByte()
                ) {
                    val asciiHead = String(header, 0, minOf(header.size, 64), StandardCharsets.ISO_8859_1)
                        .lowercase(Locale.ROOT)
                    return if (asciiHead.contains("webm")) {
                        ContainerSpec("webm", "video/webm")
                    } else {
                        ContainerSpec("mkv", "video/x-matroska")
                    }
                }
                // 2. ISO BMFF (MP4 / MOV / M4V): bytes 4..7 == "ftyp" or "moov" / "mdat"
                val boxType = String(header, 4, 4, StandardCharsets.US_ASCII)
                if (boxType == "ftyp" || boxType == "moov" || boxType == "mdat" || boxType == "wide") {
                    return ContainerSpec("mp4", "video/mp4")
                }
                // 3. AVI: "RIFF" .... "AVI "
                val riff = String(header, 0, 4, StandardCharsets.US_ASCII)
                val avi = String(header, 8, 4, StandardCharsets.US_ASCII)
                if (riff == "RIFF" && avi == "AVI ") {
                    return ContainerSpec("avi", "video/x-msvideo")
                }
                // 4. MPEG-TS: 0x47 sync byte
                if (header[0] == 0x47.toByte() && (header.size <= 188 || header[188] == 0x47.toByte())) {
                    return ContainerSpec("ts", "video/mp2t")
                }
            }

            val lower = fallbackMime.lowercase(Locale.ROOT)
            return when {
                lower.contains("matroska") || lower.contains("mkv") -> ContainerSpec("mkv", "video/x-matroska")
                lower.contains("webm") -> ContainerSpec("webm", "video/webm")
                lower.contains("avi") -> ContainerSpec("avi", "video/x-msvideo")
                lower.contains("mp2t") -> ContainerSpec("ts", "video/mp2t")
                else -> ContainerSpec("mp4", "video/mp4")
            }
        }
    }

    private var serverSocket: ServerSocket? = null
    @Volatile private var executor: ExecutorService = Executors.newCachedThreadPool()
    private val clients = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()

    @Volatile private var activeFileId: Int = -1
    @Volatile private var activeSize: Long = 0L
    @Volatile private var isSizeEstimated: Boolean = false
    @Volatile private var activeMime: String = "video/mp4"
    @Volatile private var detectedContainer: ContainerSpec? = null
    @Volatile private var activeParts: List<FilePart>? = null
    private val bytesStreamedSinceGc = AtomicLong(0L)
    @Volatile private var isRunning: Boolean = false
    @Volatile private var knownDurationMs: Long = 0L
    @Volatile var onDurationDiscovered: ((Long) -> Unit)? = null
    @Volatile var onRemoteTvLiveSeek: ((Long) -> Unit)? = null

    fun getKnownDurationMs(): Long = knownDurationMs

    fun updateKnownDurationMs(durMs: Long) {
        if (durMs <= 0L) return
        val prev = knownDurationMs
        knownDurationMs = durMs
        if (prev != durMs) {
            try {
                onDurationDiscovered?.invoke(durMs)
            } catch (_: Throwable) {}
        }
    }

    private class TailCacheSlice(
        val startOffset: Long,
        val bytes: ByteArray
    )

    private class PrefetchedSlice(
        val globalStart: Long,
        val buffer: ByteArray,
        val offset: Int,
        val length: Int,
        val partFileId: Int,
        val fromRamFastPath: Boolean
    )

    // Matroska EBML exact-size track selection state & RAM header/Cues caches for instant TV track switching
    private val trackPatchLock = Any()
    @Volatile private var matroskaHeaderAttempted: Boolean = false
    @Volatile private var matroskaHeaderInfo: MatroskaEbmlTrackPatcher.MatroskaHeaderInfo? = null
    @Volatile private var selectedCastAudioTrackNum: Int? = null
    @Volatile private var selectedCastAudioOrdinal: Int? = null
    @Volatile private var selectedCastSubtitleMode: MatroskaEbmlTrackPatcher.SubtitlePatchMode =
        MatroskaEbmlTrackPatcher.SubtitlePatchMode.DISABLE_ALL
    @Volatile private var selectedCastSubtitleTrackNum: Int? = null
    @Volatile private var selectedCastSubtitleOrdinal: Int? = null
    @Volatile private var forceStereoCompatibility: Boolean = false
    @Volatile private var activeCastRegionPatch: MatroskaEbmlTrackPatcher.EbmlRegionPatch? = null
    @Volatile private var activeCastClusterBlockSwapper: MatroskaEbmlTrackPatcher.ClusterBlockSwapper? = null
    @Volatile private var activeCastSubtitleSrtUrl: String? = null
    @Volatile private var activeCastSubtitleTrackNum: Int = -1
    @Volatile private var activeCastSubtitleStartMs: Long = 0L
    private val currentGoogleCastVttSlot = AtomicLong(1L)
    @Volatile private var lastServedGoogleCastVttTrackNum: Int = -1
    @Volatile private var lastServedGoogleCastVttCueCount: Int = 0
    @Volatile private var lastServedGoogleCastVttStartMs: Long = 0L
    @Volatile private var lastServedGoogleCastVttCoveredUntilMs: Long = 0L
    @Volatile private var lastGoogleCastSlotSwitchAtMs: Long = 0L
    @Volatile private var pendingGoogleCastSlotAdvance: Boolean = false
    private val asyncSubtitlePrewarmBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var cachedHeadPrefix: ByteArray? = null
    @Volatile private var cachedTailSlice: TailCacheSlice? = null
    private val castTrackEpoch = AtomicLong(0L)
    private val liveTranscodeEpoch = AtomicLong(0L)

    private val matroskaSubtitleExtractor = MatroskaSubtitleSrtExtractor(
        totalLogicalSizeProvider = {
            if (prepareArchive()) activeSize else 0L
        },
        directByteReader = { logicalOffset, dst, dstOffset, length ->
            readLogicalRangeDirect(logicalOffset, dst, dstOffset, length) { !isRunning }
        },
        isLogicalOffsetInActivePart = { logicalOffset ->
            val parts = activeParts
            val curPart = currentStreamingPartFileId
            val streamSock = currentStreamingSocket
            val hasOpenStreamSocket = streamSock != null && !streamSock.isClosed
            if (parts.isNullOrEmpty() || curPart <= 0 || !hasOpenStreamSocket) {
                true
            } else {
                resolvePart(logicalOffset.coerceAtLeast(0L) + videoOffset).first == curPart
            }
        },
        partIdForLogicalOffset = { logicalOffset ->
            val parts = activeParts
            if (parts.isNullOrEmpty()) {
                activeFileId
            } else {
                resolvePart(logicalOffset.coerceAtLeast(0L) + videoOffset).first
            }
        }
    )

    private val liveTranscodeManager = LiveTranscodeManager(
        totalLogicalSizeProvider = {
            if (prepareArchive()) activeSize else 0L
        },
        directByteReader = ::readLogicalRangeDirect,
        onDurationDiscovered = { durMs ->
            updateKnownDurationMs(durMs)
        }
    )

    private val requestSwapLock = Any()
    private val activeRequestId = AtomicLong(0L)
    private val activeBoundedProbeCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val lastRemoteMediaWriteAtMs = AtomicLong(0L)
    private val totalRemoteMediaBytesSent = AtomicLong(0L)
    @Volatile private var currentStreamingSocket: Socket? = null
    @Volatile private var currentStreamingStartOffset: Long = -1L
    @Volatile private var currentStreamingPartFileId: Int = -1
    private val currentStreamingBytesDelivered = AtomicLong(0L)
    private val activeProbeSockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    private val ownerToken = "lss_${System.nanoTime()}"
    private var storedSevenZip = false
    private var archiveError: ((String) -> Unit)? = null
    @Volatile private var archiveReady = false
    @Volatile private var archiveFailure: String? = null
    @Volatile private var archiveTotal = 0L
    @Volatile private var videoOffset = 0L

    @Volatile
    var listeningPort: Int = 0
        private set

    fun start(
        fileId: Int,
        totalSize: Long,
        mimeType: String = "video/mp4",
        multipartParts: List<FilePart>? = null,
        storedSevenZip: Boolean = false,
        archiveError: ((String) -> Unit)? = null
    ): String {
        // Close previous sockets without wiping cache during startup
        isRunning = false
        liveTranscodeManager.stopActiveSession()
        cancelActiveDirectStreamSockets()
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        clients.clear()
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null

        if (executor.isShutdown || executor.isTerminated) {
            executor = Executors.newCachedThreadPool()
        }

        activeFileId = fileId
        isSizeEstimated = totalSize <= 0L
        activeSize = if (totalSize > 0) totalSize else 2_000_000_000L
        activeMime = if (mimeType.isNotBlank()) mimeType else "video/mp4"
        detectedContainer = null
        activeParts = multipartParts
        this.storedSevenZip = storedSevenZip
        this.archiveError = archiveError
        archiveReady = false
        archiveFailure = null
        archiveTotal = activeSize
        videoOffset = 0L
        bytesStreamedSinceGc.set(0L)
        knownDurationMs = 0L
        estimatedBitrateHintBps = 0L
        lastRemoteMediaWriteAtMs.set(0L)
        totalRemoteMediaBytesSent.set(0L)

        synchronized(trackPatchLock) {
            matroskaHeaderAttempted = false
            matroskaHeaderInfo = null
            selectedCastAudioTrackNum = null
            selectedCastAudioOrdinal = null
            selectedCastSubtitleMode = MatroskaEbmlTrackPatcher.SubtitlePatchMode.DISABLE_ALL
            selectedCastSubtitleTrackNum = null
            selectedCastSubtitleOrdinal = null
            forceStereoCompatibility = false
            activeCastRegionPatch = null
            activeCastClusterBlockSwapper = null
            activeCastSubtitleSrtUrl = null
            activeCastSubtitleTrackNum = -1
            activeCastSubtitleStartMs = 0L
            currentGoogleCastVttSlot.set(1L)
            lastServedGoogleCastVttTrackNum = -1
            lastServedGoogleCastVttCueCount = 0
            lastServedGoogleCastVttStartMs = 0L
            lastServedGoogleCastVttCoveredUntilMs = 0L
            lastGoogleCastSlotSwitchAtMs = 0L
            pendingGoogleCastSlotAdvance = false
            asyncSubtitlePrewarmBusy.set(false)
            cachedHeadPrefix = null
            cachedTailSlice = null
            castTrackEpoch.set(0L)
        }
        matroskaSubtitleExtractor.reset()

        // Bind to all local interfaces (0.0.0.0) so 127.0.0.1, Google Cast, and DLNA Smart TVs all work
        val s = ServerSocket(0, 24)
        serverSocket = s
        listeningPort = s.localPort
        isRunning = true
        runCatching { engine?.onStreamOwnerStarted(ownerToken) }

        val streamUrl = "http://127.0.0.1:$listeningPort/stream"
        activeRequestId.set(0L)
        activeBoundedProbeCount.set(0)
        currentStreamingSocket = null
        currentStreamingStartOffset = -1L
        currentStreamingPartFileId = multipartParts?.firstOrNull()?.fileId ?: fileId
        currentStreamingBytesDelivered.set(0L)
        activeProbeSockets.clear()
        com.cineflix.android.util.ErrorLogCollector.log(TAG, "start: fileId=$fileId size=$activeSize port=$listeningPort parts=${multipartParts?.size ?: 1}")
        Log.i(TAG, "🚀 LocalStreamServer iniciado en $streamUrl (size=$activeSize, mime=$activeMime, parts=${multipartParts?.size ?: 1})")

        val exec = executor
        exec.execute {
            while (isRunning && !s.isClosed) {
                try {
                    val client = s.accept()
                    clients.add(client)
                    try {
                        exec.execute {
                            try { handleClient(client) } finally { clients.remove(client) }
                        }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        clients.remove(client)
                        try { client.close() } catch (_: Exception) {}
                    }
                } catch (e: Exception) {
                    if (isRunning) {
                        Log.d(TAG, "Accept loop info: ${e.message}")
                    }
                }
            }
        }

        return streamUrl
    }

    /**
     * Updates the Audio and/or Subtitle track filter applied to remote Smart TV / Cast HTTP streams
     * (leaving local `127.0.0.1` `/stream` unpatched so ExoPlayer always retains all tracks).
     * Returns the new monotonic `castTrackEpoch` used to cache-bust TV URLs (`?te=<epoch>`).
     */
    fun updateCastTrackSelection(
        audioTrackNumber: Int?,
        audioOrdinal: Int?,
        subtitleMode: MatroskaEbmlTrackPatcher.SubtitlePatchMode,
        subtitleTrackNumber: Int?,
        subtitleOrdinal: Int?,
        forceStereo: Boolean = false
    ): Long {
        val epoch = castTrackEpoch.incrementAndGet()
        synchronized(trackPatchLock) {
            selectedCastAudioTrackNum = audioTrackNumber
            selectedCastAudioOrdinal = audioOrdinal
            selectedCastSubtitleMode = subtitleMode
            selectedCastSubtitleTrackNum = subtitleTrackNumber
            selectedCastSubtitleOrdinal = subtitleOrdinal
            forceStereoCompatibility = forceStereo
            rebuildRegionPatchLocked()
        }
        Log.i(
            TAG,
            "🎛️ Cast track filter updated (epoch=$epoch): audio=#${audioTrackNumber ?: "?"}/ord=${audioOrdinal ?: "?"}, " +
            "subMode=$subtitleMode (#${subtitleTrackNumber ?: "?"}/ord=${subtitleOrdinal ?: "?"}), forceStereo=$forceStereo"
        )
        return epoch
    }

    private fun hasActiveTrackOverride(): Boolean {
        val info = matroskaHeaderInfo
        val hasSubOverride = when (selectedCastSubtitleMode) {
            MatroskaEbmlTrackPatcher.SubtitlePatchMode.UNCHANGED -> false
            MatroskaEbmlTrackPatcher.SubtitlePatchMode.DISABLE_ALL -> info == null || info.subtitleTracks.isNotEmpty()
            MatroskaEbmlTrackPatcher.SubtitlePatchMode.SELECT_SINGLE -> true
        }
        return selectedCastAudioTrackNum != null ||
            selectedCastAudioOrdinal != null ||
            hasSubOverride
    }

    private fun rebuildRegionPatchLocked() {
        val info = matroskaHeaderInfo
        if (info == null || !hasActiveTrackOverride()) {
            activeCastRegionPatch = null
            activeCastClusterBlockSwapper = null
            return
        }
        val swapPair = MatroskaEbmlTrackPatcher.resolveAudioTrackNumberSwap(
            info = info,
            selectedAudioTrackNumber = selectedCastAudioTrackNum,
            selectedAudioOrdinal = selectedCastAudioOrdinal
        )
        val subSwapPair = if (selectedCastSubtitleMode == MatroskaEbmlTrackPatcher.SubtitlePatchMode.SELECT_SINGLE) {
            MatroskaEbmlTrackPatcher.resolveSubtitleTrackNumberSwap(
                info = info,
                subtitleMode = selectedCastSubtitleMode,
                selectedSubtitleTrackNumber = selectedCastSubtitleTrackNum,
                selectedSubtitleOrdinal = selectedCastSubtitleOrdinal
            )
        } else {
            null
        }
        activeCastRegionPatch = MatroskaEbmlTrackPatcher.buildTracksRegionPatch(
            info = info,
            selectedAudioTrackNumber = selectedCastAudioTrackNum,
            selectedAudioOrdinal = selectedCastAudioOrdinal,
            subtitleMode = selectedCastSubtitleMode,
            selectedSubtitleTrackNumber = selectedCastSubtitleTrackNum,
            selectedSubtitleOrdinal = selectedCastSubtitleOrdinal,
            swapAudioTrackNumbers = (swapPair != null),
            swapSubtitleTrackNumbers = (subSwapPair != null)
        )
        val prevKnownBoundaries = activeCastClusterBlockSwapper?.exportKnownBoundaries()
        activeCastClusterBlockSwapper = if (activeCastRegionPatch != null && (swapPair != null || subSwapPair != null)) {
            MatroskaEbmlTrackPatcher.ClusterBlockSwapper(
                tracksElementEnd = info.tracksElementEnd,
                firstClusterOffset = info.firstClusterOffset,
                trackA = swapPair?.first ?: -1,
                trackB = swapPair?.second ?: -1,
                subTrackA = subSwapPair?.first ?: -1,
                subTrackB = subSwapPair?.second ?: -1
            ).apply {
                if (!prevKnownBoundaries.isNullOrEmpty()) {
                    seedBoundaries(prevKnownBoundaries)
                }
                val cuesClusters = matroskaSubtitleExtractor.getDiscoveredClusterOffsets()
                if (cuesClusters.isNotEmpty()) {
                    seedBoundaries(cuesClusters)
                }
            }
        } else {
            null
        }
        Log.i(
            TAG,
            "🧬 Rebuilt exact-size EBML <Tracks> region patch (${activeCastRegionPatch?.replacementBytes?.size ?: 0} bytes, " +
                "audioSwap=${swapPair?.let { "${it.first}<->${it.second}" } ?: "none"}, " +
                "subSwap=${subSwapPair?.let { "${it.first}<->${it.second}" } ?: "none"}) for Smart TV"
        )
    }

    /**
     * Parses and returns the Matroska `<Tracks>` metadata (cached after first inspection).
     * Must be called from a background thread / coroutine.
     */
    fun getOrParseMatroskaHeaderInfo(): MatroskaEbmlTrackPatcher.MatroskaHeaderInfo? {
        return ensureMatroskaHeaderParsed()
    }

    /**
     * Pre-warms the 512 KB `cachedHeadPrefix` in RAM before ExoPlayer opens its first socket
     * (preventing concurrent `BoundedVideoCache` contention) and returns the discovered container
     * duration in milliseconds (`> 0L` for MKV and faststart MP4; `0L` if `moov` is at EOF).
     */
    fun inspectInitialDurationMs(): Long {
        if (!isRunning || activeSize <= 0L) return 0L
        try {
            val spec = ensureContainerSpecDetected()
            if (spec.extension == "mkv") {
                val info = ensureMatroskaHeaderParsed()
                if (info != null && info.durationMs > 0L) {
                    updateKnownDurationMs(info.durationMs)
                }
            } else if (spec.extension == "mp4") {
                val head = readLogicalVideoPrefix(minOf(FIRST_CHUNK_SIZE, activeSize).toInt())
                if (head != null) {
                    val mp4Dur = extractMp4MvhdDurationMs(head)
                    if (mp4Dur > 0L) {
                        updateKnownDurationMs(mp4Dur)
                    }
                }
            } else {
                readLogicalVideoPrefix(minOf(FIRST_CHUNK_SIZE, activeSize).toInt())
            }
        } catch (e: Exception) {
            Log.w(TAG, "inspectInitialDurationMs note: ${e.message}")
        }
        return knownDurationMs.coerceAtLeast(0L)
    }

    fun stopLiveTranscode() {
        liveTranscodeManager.stopActiveSession()
    }

    fun getCurrentStreamingPartFileId(): Int = currentStreamingPartFileId

    private fun releasePartSlotFromCache(fileId: Int) {
        if (fileId <= 0) return
        val releaser = customSlotReleaser
        if (releaser != null) {
            releaser(fileId)
        } else {
            engine?.releaseVideoCacheSlotAsync(fileId)
        }
    }

    /**
     * Releases an inactive multipart slot from `BoundedVideoCache` once its metadata (`cachedTailSlice`
     * for the EOF `<Cues>`/`moov` part, or `cachedHeadPrefix` for a finished/skipped earlier part) is
     * already pinned in RAM, freeing disk space and leaving cache slots open for active video streaming.
     */
    private fun maybeReleaseInactivePinnedPartSlot(candidateFileId: Int) {
        if (candidateFileId <= 0) return
        val parts = activeParts ?: return
        if (parts.size < 2) return
        val curPartId = currentStreamingPartFileId
        if (candidateFileId == curPartId) return

        val candIdx = parts.indexOfFirst { it.fileId == candidateFileId }
        val curIdx = parts.indexOfFirst { it.fileId == curPartId }
        if (candIdx < 0) return

        // Do not evict the immediate next part on tiny <32 MB synthetic clips when playback is about to cross into it
        if (curIdx >= 0 && candIdx == curIdx + 1 && parts[curIdx].size < 32L * 1024L * 1024L) {
            return
        }
        // Only release Part #0 once its 512 KB header is safely pinned in cachedHeadPrefix
        if (candIdx == 0 && cachedHeadPrefix == null) {
            return
        }
        releasePartSlotFromCache(candidateFileId)
    }

    private fun cancelActiveDirectStreamSockets() {
        activeRequestId.incrementAndGet()
        val oldSocket = currentStreamingSocket
        currentStreamingSocket = null
        currentStreamingStartOffset = -1L
        currentStreamingBytesDelivered.set(0L)
        if (oldSocket != null && !oldSocket.isClosed) {
            try {
                oldSocket.close()
            } catch (_: Exception) {}
        }
        closeActiveProbeSockets()
    }

    private fun closeActiveProbeSockets() {
        val snapshot = activeProbeSockets.toList()
        activeProbeSockets.clear()
        for (probeSock in snapshot) {
            if (!probeSock.isClosed) {
                try {
                    probeSock.close()
                } catch (_: Exception) {}
            }
        }
    }

    /**
     * Builds a live on-phone transcoded `MPEG-TS` (`video/mp2t`, `H.264 <= 1080p + Stereo AAC-LC`) URL
     * starting at [startPositionMs], optionally pre-warming the phone's hardware `MediaCodec` + FFmpeg
     * transcode pipeline so `PAT + PMT + IDR Keyframe #1` are ready in RAM before the TV's `GET` arrives.
     */
    fun buildLiveTranscodeUrl(
        lanIp: String,
        startPositionMs: Long,
        isOrsayTv: Boolean = false,
        forceVideoTranscode: Boolean = false,
        prewarmSession: Boolean = true
    ): String {
        val safeStartMs = startPositionMs.coerceAtLeast(0L)
        val sid = liveTranscodeEpoch.incrementAndGet()
        val te = castTrackEpoch.get()
        val vFlag = if (forceVideoTranscode) 1 else 0
        val orsayFlag = if (isOrsayTv) 1 else 0

        if (prewarmSession) {
            cancelActiveDirectStreamSockets()
            val spec = buildCurrentTranscodeSpec(
                startPositionMs = safeStartMs,
                forceVideoTranscode = forceVideoTranscode,
                isOrsayTv = isOrsayTv
            )
            liveTranscodeManager.getOrStartSession(spec)
        }
        return "http://$lanIp:$listeningPort/stream/live_transcode.ts?sid=$sid&te=$te&startMs=$safeStartMs&v=$vFlag&orsay=$orsayFlag"
    }

    @Volatile private var estimatedBitrateHintBps: Long = 0L

    fun setEstimatedBitrateHintBps(bitrateBps: Long) {
        if (bitrateBps > 0L) {
            estimatedBitrateHintBps = bitrateBps
        }
    }

    private fun estimateActiveSourceBitrateBps(): Long {
        if (activeSize <= 0L) return estimatedBitrateHintBps.coerceAtLeast(0L)
        if (knownDurationMs >= 10_000L) {
            return ((activeSize.toDouble() * 8_000.0) / knownDurationMs.toDouble()).toLong().coerceAtLeast(0L)
        }
        if (estimatedBitrateHintBps > 0L) {
            return estimatedBitrateHintBps
        }
        // Large >= 16 GB containers whose MP4 moov / duration is at EOF still exceed 18.5 Mbps over a 110m baseline
        if (activeSize >= 16L * 1024L * 1024L * 1024L) {
            return ((activeSize.toDouble() * 8_000.0) / 6_600_000.0).toLong().coerceAtLeast(0L)
        }
        return 0L
    }

    private fun buildCurrentTranscodeSpec(
        startPositionMs: Long,
        forceVideoTranscode: Boolean,
        baseByteOffset: Long = 0L,
        tsPtsOffsetMs: Long = 0L,
        isOrsayTv: Boolean = false
    ): LiveTranscodeManager.SessionSpec {
        val estBitrate = estimateActiveSourceBitrateBps()
        return synchronized(trackPatchLock) {
            LiveTranscodeManager.SessionSpec(
                startPositionMs = startPositionMs.coerceAtLeast(0L),
                audioOrdinal = selectedCastAudioOrdinal,
                audioTrackNumber = selectedCastAudioTrackNum,
                subtitleMode = selectedCastSubtitleMode,
                subtitleOrdinal = selectedCastSubtitleOrdinal,
                subtitleTrackNumber = selectedCastSubtitleTrackNum,
                forceVideoTranscode = forceVideoTranscode,
                baseByteOffset = baseByteOffset.coerceAtLeast(0L),
                tsPtsOffsetMs = tsPtsOffsetMs.coerceAtLeast(0L),
                durationHintMs = knownDurationMs,
                isOrsayTv = isOrsayTv,
                sourceBitrateBps = estBitrate
            )
        }
    }

    /**
     * Builds the optimal DLNA URL + MIME plan for [targetDevice]:
     *  1. **On-Phone Real-Time Decoding / `MPEG-TS` Live Transcoding (`/stream/live_transcode.ts`)** when:
     *     - [forceLiveTranscode] is explicitly requested, OR
     *     - [targetDevice] is a 2010-2014 legacy Samsung Orsay TV (`UE40F6400`), guaranteeing 100% playback
     *       of `HEVC/H.265`, `4K`, `10-bit`, `MKV`, and `MP4` with full Audio & Subtitle selection, OR
     *     - Container/video is `WebM` / `AVI` / `AV1` / `VP9`, OR
     *     - Selected audio track requires FFmpeg decoding (`DTS`, `TrueHD`, `FLAC`, `Opus`, `Vorbis`, `PCM`)
     *       or the user explicitly switched Audio language from the phone on a multi-audio file, OR
     *     - Selected subtitle requires GPU burn-in (e.g. Blu-ray `PGS`/`VobSub` or embedded MP4 subtitles).
     *  2. **Zero-CPU Direct Stream (`/stream/cineflix.mkv` or `.mp4`)** for modern Smart TVs (`Samsung S95B`,
     *     `LG webOS`, `Sony Bravia`, `Hisense`) when video & default audio are natively supported, WITH
     *     automatic safety-net `fallbackUrl` pointing to on-phone live `MPEG-TS` transcoding!
     */
    fun buildLanDlnaStreamPlan(
        lanIp: String,
        targetDevice: DlnaDevice? = null,
        durationHintMs: Long = 0L,
        startPositionMs: Long = 0L,
        forceLiveTranscode: Boolean = false,
        forceAudioTranscode: Boolean = false,
        forceSubtitleBurnIn: Boolean = false
    ): DlnaStreamPlan {
        if (durationHintMs > 0L) {
            updateKnownDurationMs(durationHintMs)
        }
        val safeStartMs = startPositionMs.coerceAtLeast(0L)
        val spec = ensureContainerSpecDetected()
        val mkvInfo = if (spec.extension == "mkv") {
            ensureMatroskaHeaderParsed()
        } else {
            if (spec.extension == "mp4" && knownDurationMs <= 0L) {
                try {
                    val head = readLogicalVideoPrefix(minOf(FIRST_CHUNK_SIZE, activeSize).toInt())
                    val mp4Dur = extractMp4MvhdDurationMs(head)
                    if (mp4Dur > 0L) {
                        updateKnownDurationMs(mp4Dur)
                    }
                } catch (_: Exception) {}
            }
            null
        }
        val isHevc = mkvInfo?.hasHevcVideo == true
        val isOrsay = targetDevice?.isLegacySamsungOrsay == true

        val defaultMkvAudio = mkvInfo?.let { info ->
            info.audioTracks.firstOrNull { it.isDefault } ?: info.audioTracks.firstOrNull()
        }
        val activeMkvAudio = mkvInfo?.let { info ->
            val wantNum = selectedCastAudioTrackNum
            val wantOrd = selectedCastAudioOrdinal
            when {
                wantNum != null -> info.audioTracks.firstOrNull { it.trackNumber == wantNum }
                    ?: wantOrd?.let { info.audioTracks.getOrNull(it) }
                wantOrd != null -> info.audioTracks.getOrNull(wantOrd)
                else -> defaultMkvAudio
            }
        }
        val activeMkvSub = when (selectedCastSubtitleMode) {
            MatroskaEbmlTrackPatcher.SubtitlePatchMode.DISABLE_ALL -> null
            MatroskaEbmlTrackPatcher.SubtitlePatchMode.SELECT_SINGLE -> {
                mkvInfo?.let { info ->
                    val wantNum = selectedCastSubtitleTrackNum
                    val wantOrd = selectedCastSubtitleOrdinal
                    when {
                        wantNum != null -> info.subtitleTracks.firstOrNull { it.trackNumber == wantNum }
                            ?: wantOrd?.let { info.subtitleTracks.getOrNull(it) }
                        wantOrd != null -> info.subtitleTracks.getOrNull(wantOrd)
                        else -> info.subtitleTracks.firstOrNull { !it.isImageSubtitle }
                    }
                }
            }
            MatroskaEbmlTrackPatcher.SubtitlePatchMode.UNCHANGED -> null
        }

        // For MKV containers, MatroskaEbmlTrackPatcher + ClusterBlockSwapper rewrites both the
        // <Tracks> header and every <Cluster> <SimpleBlock>/<Block> TrackNumber in-place at 0% CPU,
        // so switching between TV-compatible 5.1 AC3 / E-AC3 / AAC audio tracks stays on Direct Stream
        // with TRUE 5.1 Surround! Only MP4/non-MKV secondary audio tracks, exotic codecs (DTS/TrueHD/FLAC/Opus),
        // or user-enabled Stereo Compatibility ("Compatibilidad Estéreo") trigger live MPEG-TS transcoding.
        val hasNonMkvMultiAudioSelection = if (mkvInfo != null) {
            false
        } else {
            val ord = selectedCastAudioOrdinal
            ord != null && ord > 0
        }

        val audioNeedsPhoneDecode = forceAudioTranscode ||
            forceStereoCompatibility ||
            hasNonMkvMultiAudioSelection ||
            (activeMkvAudio?.requiresTvAudioTranscode == true)

        // For MKV text subtitles (S_TEXT/UTF8, S_TEXT/ASS), MatroskaEbmlTrackPatcher + ClusterBlockSwapper
        // patches <Tracks> and swaps the subtitle TrackNumber in <Cluster> in-place at 0% CPU on Direct Stream!
        // Only bitmap subtitles (Blu-ray PGS / VobSub) or explicit forceSubtitleBurnIn require GPU burn-in.
        val subNeedsGpuBurnIn = forceSubtitleBurnIn ||
            (activeMkvSub?.isImageSubtitle == true)

        val estimatedBitrateBps = estimateActiveSourceBitrateBps()
        val isHighBitrateForWifiCast =
            estimatedBitrateBps >= LiveTranscodeManager.HIGH_CAST_WIFI_BITRATE_THRESHOLD_BPS

        val containerOrVideoNeedsTranscode = isOrsay ||
            spec.extension == "webm" ||
            spec.extension == "avi" ||
            (mkvInfo?.hasExoticVideoCodec == true) ||
            isHighBitrateForWifiCast

        val usePrimaryLiveTranscode = forceLiveTranscode ||
            containerOrVideoNeedsTranscode ||
            audioNeedsPhoneDecode ||
            subNeedsGpuBurnIn

        val epoch = castTrackEpoch.get()
        val hasActiveTextSub = mkvInfo != null && activeMkvSub != null && !activeMkvSub.isImageSubtitle
        val directBaseName = when {
            hasActiveTextSub -> "cineflix_e${epoch}_t${activeMkvSub!!.trackNumber}"
            epoch > 0L -> "cineflix_e${epoch}"
            else -> "cineflix"
        }
        val primaryDirectUrl = "http://$lanIp:$listeningPort/stream/$directBaseName.${spec.extension}"

        if (usePrimaryLiveTranscode) {
            val needGpuVideoEncode = isHevc ||
                (mkvInfo?.hasExoticVideoCodec == true) ||
                spec.extension == "webm" ||
                (activeMkvSub?.isImageSubtitle == true) ||
                forceSubtitleBurnIn ||
                isHighBitrateForWifiCast

            val liveUrl = buildLiveTranscodeUrl(
                lanIp = lanIp,
                startPositionMs = safeStartMs,
                isOrsayTv = isOrsay,
                forceVideoTranscode = needGpuVideoEncode,
                prewarmSession = true
            )
            // If primary used H.264 passthrough (v=0) and TV still had trouble (e.g. Level 5.1 / 10-bit H.264),
            // fallback forces full GPU H.264 Level 4.0 hardware re-encode (v=1).
            // Otherwise, if full GPU encode (v=1) was already primary and the TV wasn't Orsay, keep Direct Stream
            // as a last-resort fallback so playback never dead-ends.
            val fallbackUrl: String?
            val fallbackMime: String?
            val isFallbackLive: Boolean
            if (!needGpuVideoEncode) {
                fallbackUrl = buildLiveTranscodeUrl(
                    lanIp = lanIp,
                    startPositionMs = safeStartMs,
                    isOrsayTv = isOrsay,
                    forceVideoTranscode = true,
                    prewarmSession = false
                )
                fallbackMime = "video/mp2t"
                isFallbackLive = true
            } else if (!isOrsay && !containerOrVideoNeedsTranscode) {
                fallbackUrl = primaryDirectUrl
                fallbackMime = spec.mimeType
                isFallbackLive = false
            } else {
                fallbackUrl = null
                fallbackMime = null
                isFallbackLive = false
            }

            return DlnaStreamPlan(
                primaryUrl = liveUrl,
                primaryMime = "video/mp2t",
                isPrimaryLiveTranscode = true,
                primaryBaseOffsetMs = safeStartMs,
                fallbackUrl = fallbackUrl,
                fallbackMime = fallbackMime,
                isFallbackLiveTranscode = isFallbackLive,
                fallbackBaseOffsetMs = if (isFallbackLive) safeStartMs else 0L,
                isHevcVideo = isHevc
            )
        }

        // Fast 0-CPU Direct Stream path for modern Smart TVs with universal Phone Live Transcode fallback!
        liveTranscodeManager.stopActiveSession()

        val subtitleSrtUrl: String? = if (hasActiveTextSub && activeMkvSub != null) {
            // Stop any previous Direct Stream socket before pre-warming SRT cues so there is zero lock contention on BoundedVideoCache
            cancelActiveDirectStreamSockets()
            val srtBytes = run {
                activeBoundedProbeCount.incrementAndGet()
                try {
                    matroskaSubtitleExtractor.prewarmAndBuildSrtBytes(
                        info = mkvInfo!!,
                        targetTrackNumber = activeMkvSub.trackNumber,
                        startPositionMs = safeStartMs,
                        baseOffsetMs = 0L,
                        maxBudgetMs = 3000L
                    )
                } finally {
                    activeBoundedProbeCount.decrementAndGet()
                }
            }
            activeCastClusterBlockSwapper?.seedBoundaries(matroskaSubtitleExtractor.getDiscoveredClusterOffsets())
            // Share the exact same base filename as primaryDirectUrl (`cineflix_eX_tY.mkv` <-> `cineflix_eX_tY.srt`)
            val subUrl = "http://$lanIp:$listeningPort/stream/$directBaseName.srt"
            activeCastSubtitleSrtUrl = subUrl
            activeCastSubtitleTrackNum = activeMkvSub.trackNumber
            activeCastSubtitleStartMs = safeStartMs
            Log.i(
                TAG,
                "💬 Prepared external DLNA SRT for track #${activeMkvSub.trackNumber} ('${activeMkvSub.name}', " +
                    "lang='${activeMkvSub.language}', forced=${activeMkvSub.isForced}, " +
                    "cues=${matroskaSubtitleExtractor.getHarvestedCueCount(activeMkvSub.trackNumber)}): ${srtBytes.size} bytes -> $subUrl"
            )
            subUrl
        } else {
            cancelActiveDirectStreamSockets()
            activeCastSubtitleSrtUrl = null
            activeCastSubtitleTrackNum = -1
            activeCastSubtitleStartMs = 0L
            null
        }

        val safetyFallbackLiveUrl = buildLiveTranscodeUrl(
            lanIp = lanIp,
            startPositionMs = safeStartMs,
            isOrsayTv = false,
            forceVideoTranscode = true,
            prewarmSession = false
        )

        return DlnaStreamPlan(
            primaryUrl = primaryDirectUrl,
            primaryMime = spec.mimeType,
            isPrimaryLiveTranscode = false,
            primaryBaseOffsetMs = 0L,
            subtitleSrtUrl = subtitleSrtUrl,
            fallbackUrl = safetyFallbackLiveUrl,
            fallbackMime = "video/mp2t",
            isFallbackLiveTranscode = true,
            fallbackBaseOffsetMs = safeStartMs,
            isHevcVideo = isHevc
        )
    }

    /**
     * Sniffs the real container magic bytes (0ms cache hit if first block was already read by ExoPlayer)
     * and returns the standard `(streamUrl, mimeType)` pair for DLNA Smart TVs.
     */
    fun resolveLanDlnaStreamSpec(lanIp: String): Pair<String, String> {
        val plan = buildLanDlnaStreamPlan(lanIp)
        return Pair(plan.primaryUrl, plan.primaryMime)
    }

    /**
     * Returns the LAN URL tailored for Google Cast's Default Media Receiver (`cast.mp4` route
     * serves `Content-Type: video/mp4` + CORS headers so Chromium's HTMLMediaElement passes
     * `canPlayType` while FFmpegDemuxer natively demuxes both MP4 and MKV).
     */
    fun resolveLanGoogleCastUrl(lanIp: String): String {
        cancelActiveDirectStreamSockets()
        val epoch = castTrackEpoch.get()
        val query = if (epoch > 0L) "?te=$epoch" else ""
        return "http://$lanIp:$listeningPort/stream/cast.mp4$query"
    }

    /**
     * Returns the 24 dynamic WebVTT (`text/vtt`) track slots registered on `MediaInfo` for Google Cast.
     * Having pre-registered slots (`1L..24L`) allows `RemoteMediaClient.setActiveMediaTracks` to
     * toggle subtitles on/off, switch subtitle tracks, or push newly harvested subtitle cues across
     * an entire movie in 0ms without ever calling `load()` or interrupting video/audio playback!
     */
    fun buildGoogleCastSubtitleTrackSlots(lanIp: String): List<Pair<Long, String>> {
        val epoch = castTrackEpoch.get()
        return (1L..GOOGLE_CAST_SUBTITLE_SLOT_COUNT.toLong()).map { slot ->
            Pair(slot, "http://$lanIp:$listeningPort/stream/cineflix_e${epoch}_s${slot}.vtt")
        }
    }

    /**
     * Pre-warms and returns a WebVTT (`.vtt`) subtitle URL for Google Cast's Default Media Receiver
     * when an embedded Matroska text subtitle track is active, or `null` if subtitles are disabled.
     */
    fun resolveLanGoogleCastSubtitleVttUrl(lanIp: String, startPositionMs: Long = 0L): String? {
        val mkvInfo = ensureMatroskaHeaderParsed() ?: run {
            activeCastSubtitleTrackNum = -1
            return null
        }
        val subMode: MatroskaEbmlTrackPatcher.SubtitlePatchMode
        val subNum: Int?
        val subOrd: Int?
        synchronized(trackPatchLock) {
            subMode = selectedCastSubtitleMode
            subNum = selectedCastSubtitleTrackNum
            subOrd = selectedCastSubtitleOrdinal
        }
        val activeMkvSub = when (subMode) {
            MatroskaEbmlTrackPatcher.SubtitlePatchMode.DISABLE_ALL -> null
            MatroskaEbmlTrackPatcher.SubtitlePatchMode.SELECT_SINGLE -> {
                mkvInfo.subtitleTracks.firstOrNull { subNum != null && it.trackNumber == subNum }
                    ?: subOrd?.let { mkvInfo.subtitleTracks.getOrNull(it) }
                    ?: mkvInfo.subtitleTracks.firstOrNull { !it.isImageSubtitle && it.isDefault }
                    ?: mkvInfo.subtitleTracks.firstOrNull { !it.isImageSubtitle }
            }
            MatroskaEbmlTrackPatcher.SubtitlePatchMode.UNCHANGED -> null
        } ?: run {
            activeCastSubtitleTrackNum = -1
            return null
        }
        if (activeMkvSub.isImageSubtitle) {
            activeCastSubtitleTrackNum = -1
            return null
        }

        val safeStartMs = startPositionMs.coerceAtLeast(0L)
        val epoch = castTrackEpoch.get()
        // Pause background 4 MB video prefetching while pre-warming subtitle cues so there is zero lock contention!
        activeBoundedProbeCount.incrementAndGet()
        try {
            matroskaSubtitleExtractor.prewarmAndBuildSrtBytes(
                info = mkvInfo,
                targetTrackNumber = activeMkvSub.trackNumber,
                startPositionMs = safeStartMs,
                baseOffsetMs = 0L,
                maxBudgetMs = 2200L
            )
        } finally {
            activeBoundedProbeCount.decrementAndGet()
        }
        activeCastClusterBlockSwapper?.seedBoundaries(matroskaSubtitleExtractor.getDiscoveredClusterOffsets())
        activeCastSubtitleTrackNum = activeMkvSub.trackNumber
        activeCastSubtitleStartMs = safeStartMs
        currentGoogleCastVttSlot.set(1L)
        lastServedGoogleCastVttTrackNum = -1
        lastServedGoogleCastVttCoveredUntilMs = 0L
        pendingGoogleCastSlotAdvance = false
        lastGoogleCastSlotSwitchAtMs = System.currentTimeMillis()
        return "http://$lanIp:$listeningPort/stream/cineflix_e${epoch}_s1.vtt"
    }

    private fun advanceGoogleCastVttSlot(): Long {
        while (true) {
            val prev = currentGoogleCastVttSlot.get()
            val next = (prev % GOOGLE_CAST_SUBTITLE_SLOT_COUNT.toLong()) + 1L
            if (currentGoogleCastVttSlot.compareAndSet(prev, next)) return next
        }
    }

    /**
     * Updates the active Google Cast subtitle track in-place without closing the video socket or
     * reloading `MediaInfo`. Pre-warms cues around [currentPositionMs] on a background worker and
     * invokes [onSlotReady] with the new active slot ID (`1L..24L`), or `null` when disabling subtitles.
     */
    fun updateCastSubtitleSelectionInPlace(
        subtitleMode: MatroskaEbmlTrackPatcher.SubtitlePatchMode,
        subtitleTrackNumber: Int?,
        subtitleOrdinal: Int?,
        currentPositionMs: Long,
        onSlotReady: (Long?) -> Unit
    ) {
        synchronized(trackPatchLock) {
            selectedCastSubtitleMode = subtitleMode
            selectedCastSubtitleTrackNum = subtitleTrackNumber
            selectedCastSubtitleOrdinal = subtitleOrdinal
            rebuildRegionPatchLocked()
        }
        val safePos = currentPositionMs.coerceAtLeast(0L)
        activeCastSubtitleStartMs = safePos
        lastServedGoogleCastVttTrackNum = -1
        lastServedGoogleCastVttCoveredUntilMs = 0L

        if (subtitleMode != MatroskaEbmlTrackPatcher.SubtitlePatchMode.SELECT_SINGLE) {
            activeCastSubtitleTrackNum = -1
            pendingGoogleCastSlotAdvance = false
            onSlotReady(null)
            return
        }

        val exec = executor
        if (!isRunning || exec.isShutdown) {
            onSlotReady(null)
            return
        }
        try {
            exec.execute {
                if (!isRunning) {
                    onSlotReady(null)
                    return@execute
                }
                val mkvInfo = ensureMatroskaHeaderParsed()
                val activeMkvSub = mkvInfo?.let { info ->
                    info.subtitleTracks.firstOrNull { subtitleTrackNumber != null && it.trackNumber == subtitleTrackNumber }
                        ?: subtitleOrdinal?.let { info.subtitleTracks.getOrNull(it) }
                        ?: info.subtitleTracks.firstOrNull { !it.isImageSubtitle && it.isDefault }
                        ?: info.subtitleTracks.firstOrNull { !it.isImageSubtitle }
                }
                if (mkvInfo == null || activeMkvSub == null || activeMkvSub.isImageSubtitle) {
                    activeCastSubtitleTrackNum = -1
                    onSlotReady(null)
                    return@execute
                }

                activeBoundedProbeCount.incrementAndGet()
                try {
                    matroskaSubtitleExtractor.prewarmAndBuildSrtBytes(
                        info = mkvInfo,
                        targetTrackNumber = activeMkvSub.trackNumber,
                        startPositionMs = safePos,
                        baseOffsetMs = 0L,
                        maxBudgetMs = 1800L
                    )
                } finally {
                    activeBoundedProbeCount.decrementAndGet()
                }
                if (!isRunning) return@execute
                activeCastClusterBlockSwapper?.seedBoundaries(matroskaSubtitleExtractor.getDiscoveredClusterOffsets())
                activeCastSubtitleTrackNum = activeMkvSub.trackNumber
                activeCastSubtitleStartMs = safePos
                val nextSlot = advanceGoogleCastVttSlot()
                lastGoogleCastSlotSwitchAtMs = System.currentTimeMillis()
                pendingGoogleCastSlotAdvance = false
                onSlotReady(nextSlot)
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            onSlotReady(null)
        }
    }

    /**
     * Called when the user seeks on Google Cast (`performEffectiveSeek`). If subtitles are enabled and
     * [targetPositionMs] lies outside the coverage of the `.vtt` currently loaded on Chromecast,
     * pre-warms cues at [targetPositionMs] in the background and invokes [onSlotReady] with the next
     * `.vtt` slot ID so Chromecast displays subtitles at the seek target without reloading the video!
     */
    fun notifyGoogleCastSeekForSubtitles(
        targetPositionMs: Long,
        onSlotReady: (Long) -> Unit
    ) {
        val safeTarget = targetPositionMs.coerceAtLeast(0L)
        activeCastSubtitleStartMs = safeTarget
        val trackNum = activeCastSubtitleTrackNum
        if (selectedCastSubtitleMode != MatroskaEbmlTrackPatcher.SubtitlePatchMode.SELECT_SINGLE || trackNum <= 0) {
            return
        }
        val alreadyCovered = lastServedGoogleCastVttTrackNum == trackNum &&
            safeTarget >= (lastServedGoogleCastVttStartMs - 10_000L) &&
            (lastServedGoogleCastVttCoveredUntilMs == Long.MAX_VALUE ||
                safeTarget + 30_000L < lastServedGoogleCastVttCoveredUntilMs)
        if (alreadyCovered) {
            return
        }

        val exec = executor
        if (!isRunning || exec.isShutdown) return
        try {
            exec.execute {
                val mkvInfo = matroskaHeaderInfo ?: ensureMatroskaHeaderParsed() ?: return@execute
                // Wait briefly (250ms) so Chromecast's video seek Range request gets its first 512 KB chunk first
                try {
                    Thread.sleep(250L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@execute
                }
                if (!isRunning || activeCastSubtitleTrackNum != trackNum) return@execute
                activeBoundedProbeCount.incrementAndGet()
                try {
                    matroskaSubtitleExtractor.prewarmAndBuildSrtBytes(
                        info = mkvInfo,
                        targetTrackNumber = trackNum,
                        startPositionMs = safeTarget,
                        baseOffsetMs = 0L,
                        maxBudgetMs = 1600L
                    )
                } finally {
                    activeBoundedProbeCount.decrementAndGet()
                }
                if (!isRunning || activeCastSubtitleTrackNum != trackNum) return@execute
                activeCastClusterBlockSwapper?.seedBoundaries(matroskaSubtitleExtractor.getDiscoveredClusterOffsets())
                val nextSlot = advanceGoogleCastVttSlot()
                lastGoogleCastSlotSwitchAtMs = System.currentTimeMillis()
                pendingGoogleCastSlotAdvance = false
                onSlotReady(nextSlot)
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    /**
     * Polled once per second by `CastSessionCoordinator` during Google Cast playback.
     * Returns the next WebVTT track slot ID (`1L..24L`) when playback is within 45 seconds of the
     * end of the previously served `.vtt` coverage window so Chromecast seamlessly fetches the newly
     * harvested subtitle cues without ever running out of subtitles or reloading the video!
     */
    fun pollNextGoogleCastSubtitleSlotIfNeeded(currentPositionMs: Long): Long {
        val safePos = currentPositionMs.coerceAtLeast(0L)
        activeCastSubtitleStartMs = safePos
        val trackNum = activeCastSubtitleTrackNum
        if (selectedCastSubtitleMode != MatroskaEbmlTrackPatcher.SubtitlePatchMode.SELECT_SINGLE || trackNum <= 0) {
            return -1L
        }
        val now = System.currentTimeMillis()
        if (now - lastGoogleCastSlotSwitchAtMs < 6_000L) {
            return -1L
        }
        val coveredUntil = lastServedGoogleCastVttCoveredUntilMs
        val needRefresh = pendingGoogleCastSlotAdvance ||
            lastServedGoogleCastVttTrackNum != trackNum ||
            safePos < (lastServedGoogleCastVttStartMs - 15_000L) ||
            (coveredUntil < Long.MAX_VALUE && safePos + 45_000L >= coveredUntil)

        if (!needRefresh) {
            return -1L
        }

        val info = matroskaHeaderInfo
        val availableUntil = matroskaSubtitleExtractor.getFirstUnextractedCueTimeMsAfter(
            info = info,
            targetTrackNumber = trackNum,
            positionMs = safePos
        )
        if (availableUntil > safePos + 20_000L &&
            (availableUntil > coveredUntil || pendingGoogleCastSlotAdvance || safePos < lastServedGoogleCastVttStartMs - 15_000L)
        ) {
            pendingGoogleCastSlotAdvance = false
            val nextSlot = advanceGoogleCastVttSlot()
            lastGoogleCastSlotSwitchAtMs = now
            return nextSlot
        }

        if (info != null &&
            isRunning &&
            matroskaSubtitleExtractor.hasUnextractedCueInActivePartAfter(info, trackNum, safePos) &&
            asyncSubtitlePrewarmBusy.compareAndSet(false, true)
        ) {
            val exec = executor
            if (!isRunning || exec.isShutdown) {
                asyncSubtitlePrewarmBusy.set(false)
                return -1L
            }
            try {
                exec.execute {
                    try {
                        if (!isRunning) return@execute
                        val beforeCount = matroskaSubtitleExtractor.getHarvestedCueCount(trackNum)
                        activeBoundedProbeCount.incrementAndGet()
                        try {
                            matroskaSubtitleExtractor.prewarmAndBuildSrtBytes(
                                info = info,
                                targetTrackNumber = trackNum,
                                startPositionMs = safePos,
                                baseOffsetMs = 0L,
                                maxBudgetMs = 1400L
                            )
                        } finally {
                            activeBoundedProbeCount.decrementAndGet()
                        }
                        activeCastClusterBlockSwapper?.seedBoundaries(matroskaSubtitleExtractor.getDiscoveredClusterOffsets())
                        if (matroskaSubtitleExtractor.getHarvestedCueCount(trackNum) > beforeCount) {
                            pendingGoogleCastSlotAdvance = true
                        }
                    } catch (_: Exception) {
                    } finally {
                        asyncSubtitlePrewarmBusy.set(false)
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                asyncSubtitlePrewarmBusy.set(false)
            }
        }
        return -1L
    }

    fun getEffectiveSizeBytes(): Long = activeSize

    fun getActiveFileId(): Int = activeFileId

    fun getActiveMultipartParts(): List<FilePart>? = activeParts

    private fun recordRemoteMediaBytesSent(byteCount: Int) {
        if (byteCount > 0) {
            totalRemoteMediaBytesSent.addAndGet(byteCount.toLong())
            lastRemoteMediaWriteAtMs.set(System.currentTimeMillis())
        }
    }

    /**
     * Returns true when a remote Smart TV / Cast client has consumed > 256 KB of media bytes
     * from this server and received payload data within the last [windowMs] milliseconds.
     */
    fun isRemoteClientActivelyStreaming(windowMs: Long = 10_000L): Boolean {
        if (!isRunning) return false
        val lastWrite = lastRemoteMediaWriteAtMs.get()
        if (lastWrite <= 0L) return false
        return totalRemoteMediaBytesSent.get() > 256L * 1024L &&
            (System.currentTimeMillis() - lastWrite) <= windowMs
    }

    private fun ensureContainerSpecDetected(): ContainerSpec {
        detectedContainer?.let { return it }
        if (!prepareArchive()) {
            return sniffContainerFromHeader(null, activeMime)
        }
        try {
            val head = readLogicalVideoPrefix(minOf(FIRST_CHUNK_SIZE, activeSize).toInt())
            if (head != null && head.size >= 12) {
                val sniffed = sniffContainerFromHeader(head, activeMime)
                detectedContainer = sniffed
                activeMime = sniffed.mimeType
                Log.i(TAG, "🔍 Container auto-detected: .${sniffed.extension} (${sniffed.mimeType})")
                return sniffed
            }
        } catch (e: Exception) {
            Log.w(TAG, "Container sniff fallback to activeMime=$activeMime: ${e.message}")
        }
        // Do not permanently cache fallback when TDLib has not delivered the first 256 bytes yet!
        return sniffContainerFromHeader(null, activeMime)
    }

    private fun ensureMatroskaHeaderParsed(): MatroskaEbmlTrackPatcher.MatroskaHeaderInfo? {
        matroskaHeaderInfo?.let { return it }
        if (matroskaHeaderAttempted) return null

        val spec = ensureContainerSpecDetected()
        if (spec.extension != "mkv") {
            if (detectedContainer != null) {
                synchronized(trackPatchLock) {
                    matroskaHeaderAttempted = true
                }
            }
            return null
        }

        try {
            val initialLen = minOf(FIRST_CHUNK_SIZE, activeSize).toInt()
            var prefix = readLogicalVideoPrefix(initialLen)
            if (prefix != null) {
                val neededBytes = MatroskaEbmlTrackPatcher.getRequiredBytesIfTruncated(prefix)
                if (neededBytes != null &&
                    neededBytes > prefix.size &&
                    neededBytes <= minOf(MAX_MATROSKA_HEADER_INSPECT_BYTES, activeSize)
                ) {
                    prefix = readLogicalVideoPrefix(neededBytes.toInt()) ?: prefix
                }
                val parsed = MatroskaEbmlTrackPatcher.parseHeader(prefix)
                if (parsed != null) {
                    if (parsed.durationMs > 0L) {
                        updateKnownDurationMs(parsed.durationMs)
                    }
                    if ((isSizeEstimated || parsed.segmentEndOffset > activeSize) &&
                        parsed.segmentEndOffset > 0L &&
                        activeParts.isNullOrEmpty() &&
                        !storedSevenZip
                    ) {
                        activeSize = parsed.segmentEndOffset
                        isSizeEstimated = false
                        Log.i(TAG, "📏 Updated exact Matroska file size from EBML <Segment>: activeSize=$activeSize bytes")
                    }
                    matroskaSubtitleExtractor.harvestFromRawSlice(
                        sourceBuffer = prefix,
                        sliceOffset = 0,
                        sliceLength = prefix.size,
                        rangeGlobalStart = 0L,
                        info = parsed
                    )
                }
                synchronized(trackPatchLock) {
                    matroskaHeaderAttempted = true
                    matroskaHeaderInfo = parsed
                    if (parsed != null) {
                        Log.i(
                            TAG,
                            "🎬 Matroska EBML Tracks parsed: video=${parsed.videoTracks.size} (hevc=${parsed.hasHevcVideo}), " +
                            "audio=${parsed.audioTracks.size}, subs=${parsed.subtitleTracks.size}, endOffset=${parsed.tracksElementEnd}"
                        )
                        rebuildRegionPatchLocked()
                    }
                }
                return parsed
            }
        } catch (e: Exception) {
            Log.w(TAG, "Matroska header parse skipped: ${e.message}")
        }

        return null
    }

    /**
     * Reads [requestedBytes] starting at logical video byte 0 (`videoOffset + 0`) across part boundaries
     * using 128 KB TDLib alignment, pinning up to 512 KB in `cachedHeadPrefix` for 0ms TV reloads.
     */
    private fun readLogicalVideoPrefix(requestedBytes: Int): ByteArray? {
        if (!isRunning || activeSize <= 0L || requestedBytes <= 0) return null
        val targetLen = minOf(requestedBytes.toLong(), activeSize).toInt()
        val existingHead = cachedHeadPrefix
        if (existingHead != null && existingHead.size >= targetLen) {
            return if (existingHead.size == targetLen) existingHead else existingHead.copyOf(targetLen)
        }

        val out = ByteArray(targetLen)
        var done = 0
        while (done < targetLen && isRunning) {
            val (partFileId, localOffset) = resolvePart(videoOffset + done)
            val partSize = activeParts?.find { it.fileId == partFileId }?.size ?: activeSize
            val rawCanTake = minOf((targetLen - done).toLong(), partSize - localOffset).toInt()
            if (rawCanTake <= 0) break

            val alignedOffset = localOffset - (localOffset % ALIGNMENT)
            val skip = (localOffset - alignedOffset).toInt()
            val canTake = clampPayloadCountForCacheBudget(rawCanTake.toLong(), skip).toInt()
            val blocks = ((skip + canTake + ALIGNMENT - 1) / ALIGNMENT)
            val fetchSize = min(blocks * ALIGNMENT, partSize - alignedOffset)
            if (fetchSize <= skip) break

            val data = readBoundedRange(
                fileId = partFileId,
                offset = alignedOffset,
                count = fetchSize,
                isCancelled = { !isRunning },
                fileSizeHint = partSize
            ) ?: return null
            val available = data.size - skip
            if (available <= 0) return null
            val copyCount = minOf(canTake, available)
            data.copyInto(out, done, skip, skip + copyCount)
            done += copyCount
            if (copyCount < canTake) break
        }
        val result = if (done == targetLen) out else if (done > 0) out.copyOf(done) else null
        if (result != null && result.isNotEmpty()) {
            val cap = minOf(result.size, FIRST_CHUNK_SIZE.toInt())
            val prev = cachedHeadPrefix
            if (prev == null || cap > prev.size) {
                cachedHeadPrefix = if (result.size == cap) result.copyOf() else result.copyOf(cap)
            }
        }
        return result
    }

    private fun currentCacheLimitBytes(): Long =
        customCacheBudgetProvider?.invoke()?.first ?: (engine?.getCurrentVideoCacheLimitBytes() ?: -1L)

    private fun currentCacheReadAheadBytes(): Long =
        customCacheBudgetProvider?.invoke()?.second ?: (engine?.getCurrentVideoReadAheadBytes() ?: -1L)

    private fun maxSafeAlignedFetchBytes(): Long {
        val limit = currentCacheLimitBytes()
        if (limit <= 0L || limit >= 48L * 1024L * 1024L) return Long.MAX_VALUE
        val halfAligned = com.cineflix.android.BoundedVideoCache.alignDownToTdlibChunk(limit / 2L)
        if (halfAligned >= ALIGNMENT) return halfAligned
        return com.cineflix.android.BoundedVideoCache.alignDownToTdlibChunk(limit).coerceAtLeast(ALIGNMENT)
    }

    private fun clampPayloadCountForCacheBudget(requestedPayloadBytes: Long, offsetInsideBlock: Int): Long {
        val maxFetch = maxSafeAlignedFetchBytes()
        if (maxFetch == Long.MAX_VALUE) return requestedPayloadBytes
        val maxPayload = (maxFetch - offsetInsideBlock.toLong()).coerceAtLeast(1L)
        return minOf(requestedPayloadBytes, maxPayload)
    }

    private fun readBoundedRange(
        fileId: Int,
        offset: Long,
        count: Long,
        fileSizeHint: Long,
        isCancelled: (() -> Boolean)? = null
    ): ByteArray? {
        customRangeReader?.let { return it(fileId, offset, count, fileSizeHint, isCancelled) }
        return engine?.readBoundedVideoRange(
            fileId = fileId,
            offset = offset,
            count = count,
            fileSizeHint = fileSizeHint,
            isCancelled = isCancelled
        )
    }

    /**
     * Direct in-process unpatched logical video reader for [LiveTranscodeManager].
     * Reuses `cachedHeadPrefix` (`0ms` RAM `<Tracks>`) and `cachedTailSlice` (`0ms` RAM `<Cues>`/`moov`)
     * and pins tail reads near EOF so Media3's `MatroskaExtractor` / `Mp4Extractor` seeks instantaneously.
     */
    private fun readLogicalRangeDirect(
        logicalOffset: Long,
        dst: ByteArray,
        dstOffset: Int,
        length: Int,
        isCancelled: () -> Boolean
    ): Int {
        if (!isRunning || isCancelled() || activeSize <= 0L || logicalOffset < 0L || logicalOffset >= activeSize || length <= 0) {
            return -1
        }
        val targetLen = minOf(length.toLong(), activeSize - logicalOffset).toInt()
        var done = 0

        while (done < targetLen && isRunning && !isCancelled()) {
            val curPos = logicalOffset + done
            val rem = targetLen - done

            // Fast-path 1: Pinned 512 KB RAM header prefix (return immediately in 0ms without blocking on TDLib!)
            val headMem = cachedHeadPrefix
            if (headMem != null && curPos < headMem.size) {
                val take = minOf(rem.toLong(), headMem.size.toLong() - curPos).toInt()
                if (take > 0) {
                    headMem.copyInto(dst, dstOffset + done, curPos.toInt(), curPos.toInt() + take)
                    done += take
                    return done
                }
            }

            // Fast-path 2: Pinned <=4 MB RAM EOF <Cues> / moov tail slice
            val tailMem = cachedTailSlice
            if (tailMem != null && curPos >= tailMem.startOffset && curPos < tailMem.startOffset + tailMem.bytes.size) {
                val inTail = (curPos - tailMem.startOffset).toInt()
                val take = minOf(rem.toLong(), (tailMem.bytes.size - inTail).toLong()).toInt()
                if (take > 0) {
                    tailMem.bytes.copyInto(dst, dstOffset + done, inTail, inTail + take)
                    done += take
                    return done
                }
            }

            val (partFileId, localOffset) = resolvePart(curPos + videoOffset)
            val partSize = activeParts?.find { it.fileId == partFileId }?.size ?: activeSize
            val rawCanTake = minOf(rem.toLong(), partSize - localOffset).toInt()
            if (rawCanTake <= 0) break

            val alignedOffset = localOffset - (localOffset % ALIGNMENT)
            val skip = (localOffset - alignedOffset).toInt()
            val canTake = clampPayloadCountForCacheBudget(rawCanTake.toLong(), skip).toInt()
            val blocks = ((skip + canTake + ALIGNMENT - 1) / ALIGNMENT)
            val fetchSize = min(blocks * ALIGNMENT, partSize - alignedOffset)
            if (fetchSize <= skip) break

            var chunk: ByteArray? = null
            var attempts = 0
            while (attempts < 20 && isRunning && !isCancelled()) {
                attempts++
                chunk = readBoundedRange(
                    fileId = partFileId,
                    offset = alignedOffset,
                    count = fetchSize,
                    isCancelled = { !isRunning || isCancelled() },
                    fileSizeHint = partSize
                )
                if (chunk != null && chunk.size > skip) break
                if (!isRunning || isCancelled()) break
                try {
                    Thread.sleep(minOf(250L, 60L * attempts))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (chunk == null || chunk.size <= skip) break

            val copyCount = minOf(canTake, chunk.size - skip)
            chunk.copyInto(dst, dstOffset + done, skip, skip + copyCount)

            if (curPos == 0L) {
                val cap = minOf(copyCount, FIRST_CHUNK_SIZE.toInt())
                val prevHead = cachedHeadPrefix
                if (prevHead == null || cap > prevHead.size) {
                    cachedHeadPrefix = chunk.copyOfRange(skip, skip + cap)
                }
            } else if (curPos >= maxOf(0L, activeSize - MAX_PINNED_TAIL_SLICE_BYTES) &&
                curPos + copyCount == activeSize &&
                copyCount <= MAX_PINNED_TAIL_SLICE_BYTES.toInt()
            ) {
                val prevTail = cachedTailSlice
                if (prevTail == null || curPos < prevTail.startOffset) {
                    cachedTailSlice = TailCacheSlice(
                        startOffset = curPos,
                        bytes = chunk.copyOfRange(skip, skip + copyCount)
                    )
                    maybeReleaseInactivePinnedPartSlot(partFileId)
                }
            }

            done += copyCount
            if (copyCount < canTake) break
        }
        if (done in 17..MAX_PINNED_TAIL_SLICE_BYTES.toInt() &&
            logicalOffset >= maxOf(0L, activeSize - MAX_PINNED_TAIL_SLICE_BYTES)
        ) {
            val fullSlice = dst.copyOfRange(dstOffset, dstOffset + done)
            val prevTail = cachedTailSlice
            if (prevTail == null ||
                (logicalOffset + done == activeSize && logicalOffset < prevTail.startOffset) ||
                fullSlice.size > prevTail.bytes.size
            ) {
                cachedTailSlice = TailCacheSlice(
                    startOffset = logicalOffset,
                    bytes = fullSlice
                )
                val (tailPartFileId, _) = resolvePart((logicalOffset + done - 1L).coerceAtLeast(0L) + videoOffset)
                maybeReleaseInactivePinnedPartSlot(tailPartFileId)
            }
            matroskaHeaderInfo?.let { mkvInfo ->
                matroskaSubtitleExtractor.onPotentialCuesSliceRead(
                    sourceBuffer = fullSlice,
                    sliceOffset = 0,
                    sliceLength = fullSlice.size,
                    rangeGlobalStart = logicalOffset,
                    info = mkvInfo
                )
            }
        }
        return if (done > 0) done else -1
    }

    fun stop() {
        isRunning = false
        runCatching { engine?.onStreamOwnerStopped(ownerToken) }
        liveTranscodeManager.stopActiveSession()
        activeRequestId.incrementAndGet()
        lastRemoteMediaWriteAtMs.set(0L)
        totalRemoteMediaBytesSent.set(0L)
        currentStreamingSocket = null
        currentStreamingStartOffset = -1L
        currentStreamingPartFileId = -1
        currentStreamingBytesDelivered.set(0L)
        closeActiveProbeSockets()
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        clients.clear()
        executor.shutdownNow()
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
        listeningPort = 0
        activeFileId = -1
        activeSize = 0L
        detectedContainer = null
        activeParts = null
        onDurationDiscovered = null
        onRemoteTvLiveSeek = null
        archiveError = null
        synchronized(trackPatchLock) {
            matroskaHeaderInfo = null
            activeCastRegionPatch = null
            activeCastClusterBlockSwapper = null
            activeCastSubtitleSrtUrl = null
            activeCastSubtitleTrackNum = -1
            activeCastSubtitleStartMs = 0L
            forceStereoCompatibility = false
            cachedHeadPrefix = null
            cachedTailSlice = null
        }
        matroskaSubtitleExtractor.reset()

        // Storage optimization is handled centrally by purgeAllStreamingCaches() on idle exit
        // (never between rapid switchStreamInPlace / prepareForMovieReplacement handoffs).
        com.cineflix.android.util.ErrorLogCollector.log(TAG, "stop: LocalStreamServer stopped")
        Log.i(TAG, "🛑 LocalStreamServer detenido")
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.tcpNoDelay = true
                s.soTimeout = 25000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                val requestLine = reader.readLine() ?: return

                val parts = requestLine.split(" ")
                if (parts.size < 2) {
                    sendSimple(s, 400, "Bad Request")
                    return
                }

                val method = parts[0].uppercase(Locale.ROOT)
                val rawPath = parts[1]
                val path = rawPath.substringBefore('?')

                var rangeHeader: String? = null
                var wantsSamsungMediaInfo = false
                var wantsSamsungCaptionInfo = false
                var line: String? = reader.readLine()
                while (!line.isNullOrEmpty()) {
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(":").trim()
                    } else if (line.startsWith("getMediaInfo.sec:", ignoreCase = true)) {
                        wantsSamsungMediaInfo = true
                    } else if (line.startsWith("getCaptionInfo.sec:", ignoreCase = true)) {
                        wantsSamsungCaptionInfo = true
                    }
                    line = reader.readLine()
                }

                val isOrsayMkvRoute = path.endsWith("_orsay.mkv", ignoreCase = true)
                val isLiveTranscodeRoute = path.startsWith("/stream/live_transcode", ignoreCase = true)
                val isSubtitleSrtRoute = path.endsWith(".srt", ignoreCase = true) ||
                    path.endsWith(".vtt", ignoreCase = true) ||
                    path.endsWith(".smi", ignoreCase = true)
                val isRemoteCastRoute = !path.equals("/stream", ignoreCase = true)
                val captionSrtUrl = if (isRemoteCastRoute && !isLiveTranscodeRoute && !isSubtitleSrtRoute) {
                    activeCastSubtitleSrtUrl
                } else {
                    null
                }

                if (method == "OPTIONS") {
                    val queryParams = parseQueryParams(rawPath)
                    val isOrsayLive = queryParams["orsay"] == "1"
                    val header = "HTTP/1.1 204 No Content\r\n" +
                                 (if (isLiveTranscodeRoute) {
                                     buildLiveTranscodeDlnaHeaders(isOrsayLive, wantsSamsungMediaInfo)
                                 } else {
                                     buildCommonDlnaAndCorsHeaders(isOrsayMkvRoute, wantsSamsungMediaInfo, captionSrtUrl)
                                 }) +
                                 "Connection: close\r\n\r\n"
                    val out = s.getOutputStream()
                    out.write(header.toByteArray(StandardCharsets.US_ASCII))
                    out.flush()
                    return
                }

                if (!path.startsWith("/stream")) {
                    sendSimple(s, 404, "Not Found")
                    return
                }

                if (!prepareArchive()) {
                    sendSimple(s, 422, "Unsupported Archive")
                    return
                }
                val total = activeSize
                if (total <= 0) {
                    sendSimple(s, 503, "Stream Not Ready")
                    return
                }

                if (isSubtitleSrtRoute) {
                    handleSubtitleSrtHttpClient(
                        socket = s,
                        method = method,
                        path = path,
                        rawPath = rawPath,
                        rangeHeader = rangeHeader
                    )
                    return
                }

                if (isLiveTranscodeRoute) {
                    handleLiveTranscodeHttpClient(
                        socket = s,
                        method = method,
                        rawPath = rawPath,
                        rangeHeader = rangeHeader,
                        wantsSamsungMediaInfo = wantsSamsungMediaInfo
                    )
                    return
                }

                val responseMime = resolveResponseMimeForPath(path)

                if (method == "HEAD") {
                    val header = "HTTP/1.1 200 OK\r\n" +
                                 "Content-Type: $responseMime\r\n" +
                                 "Content-Length: $total\r\n" +
                                 "Accept-Ranges: bytes\r\n" +
                                 buildCommonDlnaAndCorsHeaders(isOrsayMkvRoute, wantsSamsungMediaInfo, captionSrtUrl) +
                                 "Connection: close\r\n\r\n"
                    val out = s.getOutputStream()
                    out.write(header.toByteArray(StandardCharsets.US_ASCII))
                    out.flush()
                    Log.d(
                        TAG,
                        "HEAD 200 OK path=$path mime=$responseMime (size=$total, captionSec=$wantsSamsungCaptionInfo, srt=${captionSrtUrl != null})"
                    )
                    return
                }

                if (method != "GET") {
                    sendSimple(s, 405, "Method Not Allowed")
                    return
                }

                val hasRangeHeader = rangeHeader != null
                val range = if (hasRangeHeader) {
                    parseRange(rangeHeader!!, total)
                } else {
                    Pair(0L, total - 1)
                }

                if (range == null) {
                    val err = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                              "Content-Range: bytes */$total\r\n" +
                              buildCommonDlnaAndCorsHeaders(isOrsayMkvRoute, wantsSamsungMediaInfo, captionSrtUrl) +
                              "Connection: close\r\n\r\n"
                    s.getOutputStream().write(err.toByteArray(StandardCharsets.US_ASCII))
                    s.getOutputStream().flush()
                    return
                }

                val start = range.first
                val requestedEnd = range.second

                if (start < 0L || start >= total || requestedEnd < start) {
                    val err = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                              "Content-Range: bytes */$total\r\n" +
                              buildCommonDlnaAndCorsHeaders(isOrsayMkvRoute, wantsSamsungMediaInfo, captionSrtUrl) +
                              "Connection: close\r\n\r\n"
                    s.getOutputStream().write(err.toByteArray(StandardCharsets.US_ASCII))
                    s.getOutputStream().flush()
                    return
                }

                serveStream(
                    socket = s,
                    globalStart = start,
                    requestedEnd = requestedEnd,
                    hasRangeHeader = hasRangeHeader,
                    isSuffixRange = isSuffixRangeHeader(rangeHeader),
                    isOpenEndedRange = isOpenEndedRangeHeader(rangeHeader),
                    responseMime = responseMime,
                    isRemoteCastRoute = isRemoteCastRoute,
                    isOrsayMkvRoute = isOrsayMkvRoute,
                    wantsSamsungMediaInfo = wantsSamsungMediaInfo,
                    captionInfoSrtUrl = captionSrtUrl
                )
            } catch (e: Exception) {
                // Client disconnection or socket timeout is normal during seeking
                Log.d(TAG, "Client socket closed: ${e.message}")
            }
        }
    }

    private fun handleLiveTranscodeHttpClient(
        socket: Socket,
        method: String,
        rawPath: String,
        rangeHeader: String?,
        wantsSamsungMediaInfo: Boolean
    ) {
        val params = parseQueryParams(rawPath)
        val startMs = params["startMs"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val forceVideoTranscode = params["v"] == "1"
        val isOrsay = params["orsay"] == "1"
        if (knownDurationMs <= 0L) {
            ensureMatroskaHeaderParsed()
        }
        val remainingDurMs = if (knownDurationMs > startMs) knownDurationMs - startMs else knownDurationMs
        val dlnaHeaders = buildLiveTranscodeDlnaHeaders(isOrsay, wantsSamsungMediaInfo, remainingDurMs)
        val virtualTotalSize = LiveTranscodeManager.computeVirtualLiveTsSizeBytes(
            remainingDurationMs = remainingDurMs,
            is1080p = true,
            isOrsayTv = isOrsay,
            sourceBitrateBps = estimateActiveSourceBitrateBps()
        )

        val out = socket.getOutputStream()
        if (method == "HEAD") {
            val headResp = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: video/mp2t\r\n" +
                "Content-Length: $virtualTotalSize\r\n" +
                "Accept-Ranges: bytes\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                dlnaHeaders +
                "Connection: close\r\n\r\n"
            out.write(headResp.toByteArray(StandardCharsets.US_ASCII))
            out.flush()
            Log.d(TAG, "HEAD 200 OK live_transcode.ts (startMs=$startMs, v=$forceVideoTranscode, orsay=$isOrsay, size=$virtualTotalSize)")
            return
        }

        if (method != "GET") {
            sendSimple(socket, 405, "Method Not Allowed")
            return
        }

        // Stop any previous Direct Stream HTTP worker so it stops competing for BoundedVideoCache / TDLib
        cancelActiveDirectStreamSockets()

        // Disable socket read timeout while streaming live TS (allows indefinite TV Pause without drop)
        try {
            socket.soTimeout = 0
        } catch (_: Exception) {}

        val parsedRange = if (rangeHeader != null) parseRange(rangeHeader, virtualTotalSize) else null
        val hasRange = parsedRange != null
        val reqStart = parsedRange?.first ?: 0L
        val reqEnd = parsedRange?.second ?: (virtualTotalSize - 1L)
        val contentLen = (reqEnd - reqStart + 1L).coerceAtLeast(1L)
        val maxBytesToDeliver = if (contentLen <= 4L * 1024L * 1024L && contentLen < virtualTotalSize) {
            contentLen
        } else {
            null
        }
        val isFarEofProbe = reqStart > 4L * 1024L * 1024L && maxBytesToDeliver != null

        // Detect TV-remote-initiated HTTP byte-range seeks (open-ended GET with Range: bytes=reqStart- outside current produced window)
        val activeSession = liveTranscodeManager.getActiveSession()
        val isTvRemoteByteSeek = if (hasRange && maxBytesToDeliver == null && remainingDurMs > 0L && virtualTotalSize > 0L) {
            if (activeSession != null) {
                val (curBase, curEnd) = activeSession.getProducedStreamRange()
                reqStart > curEnd + 2L * 1024L * 1024L || (curBase > 0L && reqStart + 512L * 1024L < curBase)
            } else {
                reqStart > 4L * 1024L * 1024L
            }
        } else {
            false
        }

        val effectiveStartMs: Long
        val effectiveBaseByteOffset: Long
        val effectiveTsPtsOffsetMs: Long
        if (isTvRemoteByteSeek) {
            val seekRatio = (reqStart.toDouble() / virtualTotalSize.toDouble()).coerceIn(0.0, 0.985)
            val seekDeltaMs = (seekRatio * remainingDurMs.toDouble()).toLong().coerceAtLeast(0L)
            effectiveStartMs = if (knownDurationMs > 10_000L) {
                (startMs + seekDeltaMs).coerceIn(0L, knownDurationMs - 5_000L)
            } else {
                startMs + seekDeltaMs
            }
            effectiveBaseByteOffset = reqStart
            effectiveTsPtsOffsetMs = (effectiveStartMs - startMs).coerceAtLeast(0L)
            Log.i(
                TAG,
                "⏩ TV-remote byte-range seek detected on live_transcode.ts: reqStart=$reqStart/$virtualTotalSize " +
                    "(${String.format(Locale.US, "%.1f%%", seekRatio * 100.0)}) -> moviePos=${effectiveStartMs}ms"
            )
            try {
                onRemoteTvLiveSeek?.invoke(effectiveStartMs)
            } catch (_: Throwable) {}
        } else {
            effectiveStartMs = activeSession?.spec?.startPositionMs ?: startMs
            effectiveBaseByteOffset = activeSession?.baseByteOffset ?: 0L
            effectiveTsPtsOffsetMs = activeSession?.spec?.tsPtsOffsetMs ?: 0L
        }

        var spec = buildCurrentTranscodeSpec(
            startPositionMs = effectiveStartMs,
            forceVideoTranscode = forceVideoTranscode,
            baseByteOffset = effectiveBaseByteOffset,
            tsPtsOffsetMs = effectiveTsPtsOffsetMs,
            isOrsayTv = isOrsay
        )
        var session = liveTranscodeManager.getOrStartSession(spec)
        if (!isFarEofProbe) {
            if (!session.awaitInitialBytes() && !forceVideoTranscode) {
                Log.w(TAG, "⚠️ Live MPEG-TS passthrough session produced 0 initial bytes; retrying with full hardware video transcode (v=1)")
                spec = buildCurrentTranscodeSpec(
                    startPositionMs = effectiveStartMs,
                    forceVideoTranscode = true,
                    baseByteOffset = effectiveBaseByteOffset,
                    tsPtsOffsetMs = effectiveTsPtsOffsetMs,
                    isOrsayTv = isOrsay
                )
                session = liveTranscodeManager.getOrStartSession(spec)
            }
            if (!session.awaitInitialBytes()) {
                Log.e(
                    TAG,
                    "❌ Live MPEG-TS session produced 0 initial bytes (startMs=$effectiveStartMs, v=${spec.forceVideoTranscode}): " +
                        "${session.getFatalError()?.message ?: "timeout"}",
                    session.getFatalError()
                )
                sendSimple(socket, 500, "Live Transcode Failed")
                return
            }
        }

        val getHeader = if (hasRange) {
            "HTTP/1.1 206 Partial Content\r\n" +
                "Content-Type: video/mp2t\r\n" +
                "Content-Length: $contentLen\r\n" +
                "Content-Range: bytes $reqStart-$reqEnd/$virtualTotalSize\r\n" +
                "Accept-Ranges: bytes\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                dlnaHeaders +
                "Connection: close\r\n\r\n"
        } else {
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: video/mp2t\r\n" +
                "Content-Length: $virtualTotalSize\r\n" +
                "Accept-Ranges: bytes\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                dlnaHeaders +
                "Connection: close\r\n\r\n"
        }

        out.write(getHeader.toByteArray(StandardCharsets.US_ASCII))
        out.flush()

        Log.i(
            TAG,
            "⚡ Serving live MPEG-TS transcode to Smart TV (startMs=$startMs, v=$forceVideoTranscode, " +
                "orsay=$isOrsay, clientRange=${rangeHeader ?: "none"}, reqStart=$reqStart, maxBytes=${maxBytesToDeliver ?: "unlimited"})"
        )
        val trackedOut = object : java.io.OutputStream() {
            override fun write(b: Int) {
                out.write(b)
                if (!isFarEofProbe) recordRemoteMediaBytesSent(1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
                if (!isFarEofProbe) recordRemoteMediaBytesSent(len)
            }

            override fun flush() {
                out.flush()
            }
        }
        liveTranscodeManager.streamToHttpClient(
            spec = spec,
            requestedStartByte = reqStart,
            requestedMaxBytes = maxBytesToDeliver,
            clientOut = trackedOut
        )
    }

    private fun buildLiveTranscodeDlnaHeaders(
        isOrsay: Boolean,
        wantsSamsungMediaInfo: Boolean,
        durationMs: Long = knownDurationMs
    ): String {
        val dlnaFlags = if (isOrsay) {
            DlnaSoapBuilder.DLNA_ORSAY_LIVE_TS_FLAGS
        } else {
            DlnaSoapBuilder.DLNA_LIVE_TS_FLAGS
        }
        val secMediaInfo = if (durationMs > 0L) {
            "MediaInfo.sec: SEC_Duration=$durationMs;\r\n"
        } else {
            ""
        }
        return "Access-Control-Allow-Origin: *\r\n" +
               "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
               "Access-Control-Allow-Headers: Range, Accept-Encoding, Origin, User-Agent, getcontentFeatures.dlna.org, transferMode.dlna.org, getMediaInfo.sec\r\n" +
               "Access-Control-Expose-Headers: Content-Length, Content-Range, Content-Type, Accept-Ranges\r\n" +
               "transferMode.dlna.org: Streaming\r\n" +
               "contentFeatures.dlna.org: $dlnaFlags\r\n" +
               secMediaInfo
    }

    private fun parseQueryParams(rawPath: String): Map<String, String> {
        val qIdx = rawPath.indexOf('?')
        if (qIdx < 0 || qIdx + 1 >= rawPath.length) return emptyMap()
        val query = rawPath.substring(qIdx + 1)
        val map = HashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                map[pair.substring(0, eq)] = pair.substring(eq + 1)
            }
        }
        return map
    }

    private fun resolveResponseMimeForPath(path: String): String {
        val lower = path.lowercase(Locale.ROOT)
        return when {
            lower.endsWith("/cast.mp4") -> "video/mp4"
            lower.endsWith("_orsay.mkv") -> "video/x-mkv"
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".avi") -> "video/x-msvideo"
            lower.endsWith(".ts") -> "video/mp2t"
            lower.endsWith(".mp4") -> "video/mp4"
            else -> detectedContainer?.mimeType ?: activeMime
        }
    }

    private fun handleSubtitleSrtHttpClient(
        socket: Socket,
        method: String,
        path: String,
        rawPath: String,
        rangeHeader: String?
    ) {
        val params = parseQueryParams(rawPath)
        val pathTrackMatch = Regex("""_t(\d+)(?:_|\.)""", RegexOption.IGNORE_CASE)
            .find(path)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val info = ensureMatroskaHeaderParsed()
        val targetTrackNum = params["track"]?.toIntOrNull()
            ?: pathTrackMatch
            ?: activeCastSubtitleTrackNum.takeIf { it > 0 }
            ?: selectedCastSubtitleTrackNum
            ?: selectedCastSubtitleOrdinal?.let { info?.subtitleTracks?.getOrNull(it)?.trackNumber }
            ?: info?.subtitleTracks?.firstOrNull { !it.isImageSubtitle && it.isForced }?.trackNumber
            ?: info?.subtitleTracks?.firstOrNull { !it.isImageSubtitle && it.isDefault }?.trackNumber
            ?: info?.subtitleTracks?.firstOrNull { !it.isImageSubtitle }?.trackNumber
            ?: -1

        val startMs = params["startMs"]?.toLongOrNull()?.coerceAtLeast(0L)
            ?: activeCastSubtitleStartMs.coerceAtLeast(0L)
        val baseOffsetMs = params["baseOffsetMs"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val isWebVtt = path.endsWith(".vtt", ignoreCase = true)
        val isSami = path.endsWith(".smi", ignoreCase = true)
        val contentType = when {
            isWebVtt -> "text/vtt; charset=utf-8"
            isSami -> "smi/caption"
            else -> "text/srt"
        }

        val subBytes = run {
            activeBoundedProbeCount.incrementAndGet()
            try {
                when {
                    isWebVtt -> matroskaSubtitleExtractor.getOrBuildVttBytes(
                        info = info,
                        targetTrackNumber = targetTrackNum,
                        startPositionMs = startMs,
                        baseOffsetMs = baseOffsetMs
                    )
                    isSami -> matroskaSubtitleExtractor.getOrBuildSmiBytes(
                        info = info,
                        targetTrackNumber = targetTrackNum,
                        startPositionMs = startMs,
                        baseOffsetMs = baseOffsetMs
                    )
                    else -> matroskaSubtitleExtractor.getOrBuildSrtBytes(
                        info = info,
                        targetTrackNumber = targetTrackNum,
                        startPositionMs = startMs,
                        baseOffsetMs = baseOffsetMs
                    )
                }
            } finally {
                activeBoundedProbeCount.decrementAndGet()
            }
        }
        if (isWebVtt && method == "GET" && targetTrackNum > 0) {
            lastServedGoogleCastVttTrackNum = targetTrackNum
            lastServedGoogleCastVttCueCount = matroskaSubtitleExtractor.getHarvestedCueCount(targetTrackNum)
            lastServedGoogleCastVttStartMs = if (lastServedGoogleCastVttStartMs > 0L) {
                minOf(startMs, lastServedGoogleCastVttStartMs)
            } else {
                startMs
            }
            lastServedGoogleCastVttCoveredUntilMs = matroskaSubtitleExtractor.getFirstUnextractedCueTimeMsAfter(
                info = info,
                targetTrackNumber = targetTrackNum,
                positionMs = startMs
            )
        }
        val totalLen = subBytes.size.toLong()
        val out = socket.getOutputStream()
        val subDlnaHeaders =
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: Range, Accept-Encoding, Origin, User-Agent, getcontentFeatures.dlna.org, transferMode.dlna.org\r\n" +
            "Access-Control-Expose-Headers: Content-Length, Content-Range, Content-Type, Accept-Ranges\r\n" +
            "transferMode.dlna.org: Interactive\r\n" +
            "contentFeatures.dlna.org: ${DlnaSoapBuilder.DLNA_STREAMING_FLAGS}\r\n"

        if (method == "HEAD") {
            val headResp = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: $totalLen\r\n" +
                "Accept-Ranges: bytes\r\n" +
                subDlnaHeaders +
                "Connection: close\r\n\r\n"
            out.write(headResp.toByteArray(StandardCharsets.US_ASCII))
            out.flush()
            Log.d(TAG, "HEAD 200 OK $path (track=$targetTrackNum, size=$totalLen bytes)")
            return
        }

        if (method != "GET") {
            sendSimple(socket, 405, "Method Not Allowed")
            return
        }

        val parsedRange = if (rangeHeader != null && totalLen > 0L) parseRange(rangeHeader, totalLen) else null
        if (parsedRange != null) {
            val rStart = parsedRange.first.toInt()
            val rEnd = parsedRange.second.toInt()
            val rLen = (rEnd - rStart + 1).coerceAtLeast(0)
            val getHeader = "HTTP/1.1 206 Partial Content\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: $rLen\r\n" +
                "Content-Range: bytes $rStart-$rEnd/$totalLen\r\n" +
                "Accept-Ranges: bytes\r\n" +
                subDlnaHeaders +
                "Connection: close\r\n\r\n"
            out.write(getHeader.toByteArray(StandardCharsets.US_ASCII))
            if (rLen > 0) {
                out.write(subBytes, rStart, rLen)
            }
            out.flush()
            Log.i(TAG, "💬 Served Subtitle 206 $path (track=$targetTrackNum, range=$rStart-$rEnd/$totalLen)")
        } else {
            val getHeader = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: $totalLen\r\n" +
                "Accept-Ranges: bytes\r\n" +
                subDlnaHeaders +
                "Connection: close\r\n\r\n"
            out.write(getHeader.toByteArray(StandardCharsets.US_ASCII))
            out.write(subBytes)
            out.flush()
            Log.i(TAG, "💬 Served Subtitle 200 $path (track=$targetTrackNum, size=$totalLen bytes)")
        }
    }

    private fun buildCommonDlnaAndCorsHeaders(
        isOrsayMkvRoute: Boolean = false,
        wantsSamsungMediaInfo: Boolean = false,
        captionInfoSrtUrl: String? = null
    ): String {
        val dlnaFlags = if (isOrsayMkvRoute) {
            DlnaSoapBuilder.DLNA_ORSAY_STREAMING_FLAGS
        } else {
            DlnaSoapBuilder.DLNA_STREAMING_FLAGS
        }
        val secMediaInfo = if ((wantsSamsungMediaInfo || isOrsayMkvRoute) && knownDurationMs > 0L) {
            "MediaInfo.sec: SEC_Duration=$knownDurationMs;\r\n"
        } else {
            ""
        }
        val secCaptionInfo = if (!captionInfoSrtUrl.isNullOrBlank()) {
            "CaptionInfo.sec: $captionInfoSrtUrl\r\n"
        } else {
            ""
        }
        return "Access-Control-Allow-Origin: *\r\n" +
               "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
               "Access-Control-Allow-Headers: Range, Accept-Encoding, Origin, User-Agent, getcontentFeatures.dlna.org, transferMode.dlna.org, getMediaInfo.sec, getCaptionInfo.sec\r\n" +
               "Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges, CaptionInfo.sec\r\n" +
               "transferMode.dlna.org: Streaming\r\n" +
               "contentFeatures.dlna.org: $dlnaFlags\r\n" +
               secMediaInfo +
               secCaptionInfo
    }

    private fun resolvePart(globalOffset: Long): Pair<Int, Long> {
        val parts = activeParts
        if (parts.isNullOrEmpty()) return Pair(activeFileId, globalOffset)
        var accumulated = 0L
        for (p in parts) {
            if (globalOffset < accumulated + p.size) {
                return Pair(p.fileId, globalOffset - accumulated)
            }
            accumulated += p.size
        }
        val lastPart = parts.last()
        return Pair(lastPart.fileId, globalOffset - (accumulated - lastPart.size))
    }

    // Runs on HTTP workers, never the UI thread. Header reads use the same bounded cache
    // and TDLib alignment as playback; no full extraction or second disk cache is created.
    @Synchronized
    private fun prepareArchive(): Boolean {
        if (!storedSevenZip || archiveReady) return true
        if (archiveFailure != null || !isRunning) return false
        try {
            val video = StoredSevenZip.inspect(archiveTotal, ::readArchiveBytes)
            if (!isRunning) return false
            videoOffset = video.offset
            activeSize = video.size
            activeMime = when (video.name.substringAfterLast('.').lowercase(Locale.ROOT)) {
                "mkv" -> "video/x-matroska"
                "avi" -> "video/x-msvideo"
                "ts" -> "video/mp2t"
                "mov" -> "video/quicktime"
                else -> "video/mp4"
            }
            archiveReady = true
            Log.i(TAG, "7z Copy mapped: offset=$videoOffset videoBytes=$activeSize archiveBytes=$archiveTotal")
            return true
        } catch (e: Exception) {
            archiveFailure = e.message ?: "No se pudo leer el índice 7z"
            Log.e(TAG, "7z preflight failed", e)
            archiveError?.invoke(archiveFailure!!)
            return false
        }
    }

    private fun readArchiveBytes(offset: Long, count: Int): ByteArray {
        require(offset >= 0 && count > 0 && offset <= archiveTotal - count)
        val result = ByteArray(count)
        var done = 0
        while (done < count) {
            check(isRunning) { "Reproducción cancelada" }
            val (id, local) = resolvePart(offset + done)
            val size = activeParts?.first { it.fileId == id }?.size ?: archiveTotal
            val rawTake = minOf((count - done).toLong(), size - local).toInt()
            check(rawTake > 0) { "Parte 7z incompleta" }
            val aligned = local - local % ALIGNMENT
            val skip = (local - aligned).toInt()
            val take = clampPayloadCountForCacheBudget(rawTake.toLong(), skip).toInt()
            val fetch = minOf(((skip + take + ALIGNMENT - 1) / ALIGNMENT) * ALIGNMENT, size - aligned)
            val data = readBoundedRange(
                fileId = id,
                offset = aligned,
                count = fetch,
                isCancelled = { !isRunning },
                fileSizeHint = size
            )
                ?: throw java.io.IOException("No se pudo descargar el índice 7z; comprueba la conexión y las partes")
            check(data.size >= skip + take) { "Lectura 7z incompleta" }
            data.copyInto(result, done, skip, skip + take)
            done += take
        }
        return result
    }

    private fun serveStream(
        socket: Socket,
        globalStart: Long,
        requestedEnd: Long,
        hasRangeHeader: Boolean,
        isSuffixRange: Boolean = false,
        isOpenEndedRange: Boolean = false,
        responseMime: String,
        isRemoteCastRoute: Boolean,
        isOrsayMkvRoute: Boolean,
        wantsSamsungMediaInfo: Boolean,
        captionInfoSrtUrl: String? = null
    ) {
        val totalLength = (requestedEnd - globalStart) + 1
        if (totalLength <= 0) {
            sendSimple(socket, 416, "Range Not Satisfiable")
            return
        }

        // Ensure EBML track region patch is ready if this is a remote TV header request and user selected a track
        if (isRemoteCastRoute && hasActiveTrackOverride() && !matroskaHeaderAttempted) {
            ensureMatroskaHeaderParsed()
        }
        val requestRegionPatch = if (isRemoteCastRoute) activeCastRegionPatch else null
        val requestClusterSwapper = if (isRemoteCastRoute) activeCastClusterBlockSwapper else null

        // Smart TV DLNA players (Samsung Tizen, Samsung Orsay, LG webOS, Sony) and ExoPlayer often issue
        // a bounded tail/header Range probe (e.g. 64KB..16MB near EOF to parse MKV Cues / MP4 moov)
        // in parallel with their primary open-ended video stream. Do NOT kill the primary
        // stream socket when serving a bounded metadata probe!
        val activeStreamSock = currentStreamingSocket
        val hasActiveHeaderStream = activeStreamSock != null &&
            !activeStreamSock.isClosed &&
            currentStreamingStartOffset in 0L until FIRST_CHUNK_SIZE &&
            currentStreamingBytesDelivered.get() <= MAX_PINNED_TAIL_SLICE_BYTES

        val isParallelBoundedProbe = isParallelBoundedProbeRequest(
            hasRangeHeader = hasRangeHeader,
            isSuffixRange = isSuffixRange,
            globalStart = globalStart,
            requestedEnd = requestedEnd,
            activeSize = activeSize,
            isOpenEndedRange = isOpenEndedRange,
            hasActiveHeaderStream = hasActiveHeaderStream
        )

        val myRequestId: Long
        if (isParallelBoundedProbe) {
            myRequestId = activeRequestId.get()
            activeProbeSockets.add(socket)
        } else {
            var oldSocket: Socket? = null
            var prevPartToRelease = -1
            var shouldCloseProbes = false
            synchronized(requestSwapLock) {
                val prevReqId = activeRequestId.get()
                oldSocket = currentStreamingSocket
                currentStreamingSocket = socket
                currentStreamingStartOffset = globalStart
                val prevPartFileId = currentStreamingPartFileId
                val newPartFileId = resolvePart(globalStart.coerceAtLeast(0L) + videoOffset).first
                currentStreamingPartFileId = newPartFileId
                if (prevPartFileId > 0 && prevPartFileId != newPartFileId) {
                    prevPartToRelease = prevPartFileId
                }
                currentStreamingBytesDelivered.set(0L)
                myRequestId = activeRequestId.incrementAndGet()
                shouldCloseProbes = prevReqId > 0L
            }
            if (prevPartToRelease > 0) {
                maybeReleaseInactivePinnedPartSlot(prevPartToRelease)
            }
            if (oldSocket != null && oldSocket !== socket && !oldSocket!!.isClosed) {
                try {
                    oldSocket!!.close()
                } catch (_: Exception) {}
            }
            if (shouldCloseProbes) {
                closeActiveProbeSockets()
            }
        }

        val reqStartTime = System.currentTimeMillis()
        com.cineflix.android.util.ErrorLogCollector.log(
            TAG,
            "Req #$myRequestId (probe=$isParallelBoundedProbe, cast=$isRemoteCastRoute) start: range=$globalStart-$requestedEnd ($totalLength bytes)"
        )

        val out = socket.getOutputStream()
        val commonHeaders = buildCommonDlnaAndCorsHeaders(isOrsayMkvRoute, wantsSamsungMediaInfo, captionInfoSrtUrl)
        val header = if (hasRangeHeader) {
            "HTTP/1.1 206 Partial Content\r\n" +
            "Content-Type: $responseMime\r\n" +
            "Content-Length: $totalLength\r\n" +
            "Content-Range: bytes $globalStart-$requestedEnd/$activeSize\r\n" +
            "Accept-Ranges: bytes\r\n" +
            commonHeaders +
            "Connection: close\r\n\r\n"
        } else {
            "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $responseMime\r\n" +
            "Content-Length: $totalLength\r\n" +
            "Accept-Ranges: bytes\r\n" +
            commonHeaders +
            "Connection: close\r\n\r\n"
        }

        try {
            out.write(header.toByteArray(StandardCharsets.US_ASCII))
            out.flush()
        } catch (e: Exception) {
            if (isParallelBoundedProbe) activeProbeSockets.remove(socket)
            Log.d(TAG, "Socket closed before writing header: ${e.message}")
            com.cineflix.android.util.ErrorLogCollector.log(TAG, "Req #$myRequestId closed before header: ${e.message}")
            return
        }

        Log.d(TAG, "HTTP ${if (hasRangeHeader) 206 else 200} stream start (probe=$isParallelBoundedProbe, mime=$responseMime): $globalStart-$requestedEnd/$activeSize ($totalLength bytes)")

        var currentPos = globalStart
        var isFirstChunk = true
        val streamStopped = java.util.concurrent.atomic.AtomicBoolean(false)

        fun shouldContinue(): Boolean {
            if (!isRunning || streamStopped.get()) return false
            val currentActiveId = activeRequestId.get()
            return if (isParallelBoundedProbe) {
                if (myRequestId == 0L) currentActiveId <= 1L else currentActiveId == myRequestId
            } else {
                myRequestId == currentActiveId
            }
        }

        fun fetchLogicalSlice(pos: Long, targetChunkSize: Long): PrefetchedSlice? {
            if (pos > requestedEnd || !shouldContinue()) return null
            val remainingInRequest = requestedEnd - pos + 1
            if (remainingInRequest <= 0L) return null

            // 0ms RAM Fast-Path #1: Pinned 512 KB header prefix (serves TV <Tracks> reloads without moving TDLib window!)
            val headMem = cachedHeadPrefix
            if (headMem != null && pos < headMem.size) {
                val availInHead = headMem.size.toLong() - pos
                val take = minOf(remainingInRequest, minOf(availInHead, targetChunkSize)).toInt()
                if (take > 0) {
                    return PrefetchedSlice(
                        globalStart = pos,
                        buffer = headMem,
                        offset = pos.toInt(),
                        length = take,
                        partFileId = activeFileId,
                        fromRamFastPath = true
                    )
                }
            }

            // 0ms RAM Fast-Path #2: Pinned EOF <Cues> / moov tail slice (serves TV seek-table probes instantly!)
            val tailMem = cachedTailSlice
            if (tailMem != null &&
                pos >= tailMem.startOffset &&
                pos < tailMem.startOffset + tailMem.bytes.size
            ) {
                val localOff = (pos - tailMem.startOffset).toInt()
                val availInTail = (tailMem.bytes.size - localOff).toLong()
                val take = minOf(remainingInRequest, minOf(availInTail, targetChunkSize)).toInt()
                if (take > 0) {
                    return PrefetchedSlice(
                        globalStart = pos,
                        buffer = tailMem.bytes,
                        offset = localOff,
                        length = take,
                        partFileId = activeFileId,
                        fromRamFastPath = true
                    )
                }
            }

            val (partFileId, localOffset) = resolvePart(pos + videoOffset)
            val partSize = activeParts?.find { it.fileId == partFileId }?.size ?: activeSize
            val availableInPart = maxOf(0L, partSize - localOffset)
            val maxCanReadFromPart = minOf(remainingInRequest, availableInPart)
            if (maxCanReadFromPart <= 0L || !shouldContinue()) return null

            // Align offset to 128KB (131072 bytes) as required by Telegram TDLib
            val alignedOffset = localOffset - (localOffset % ALIGNMENT)
            val offsetInsideBlock = (localOffset - alignedOffset).toInt()
            val bytesToReadThisRound = clampPayloadCountForCacheBudget(
                minOf(targetChunkSize, maxCanReadFromPart),
                offsetInsideBlock
            )
            val neededBytes = offsetInsideBlock + bytesToReadThisRound
            val blocks = (neededBytes + ALIGNMENT - 1) / ALIGNMENT
            val fetchSize = min(blocks * ALIGNMENT, partSize - alignedOffset)
            if (fetchSize <= offsetInsideBlock) return null

            val requestPartLimit = localOffset + maxCanReadFromPart
            val effectiveSizeHint = minOf(partSize, ((requestPartLimit + ALIGNMENT - 1) / ALIGNMENT) * ALIGNMENT)

            var chunk: ByteArray? = null
            var attempts = 0
            if (isParallelBoundedProbe) {
                activeBoundedProbeCount.incrementAndGet()
            }
            try {
                while (attempts < 4 && shouldContinue()) {
                    attempts++
                    chunk = readBoundedRange(
                        fileId = partFileId,
                        offset = alignedOffset,
                        count = fetchSize,
                        isCancelled = { !shouldContinue() },
                        fileSizeHint = effectiveSizeHint
                    )
                    if (chunk != null && chunk.size > offsetInsideBlock) {
                        break
                    }
                    if (!shouldContinue()) break
                    try {
                        Thread.sleep(80L * attempts)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            } finally {
                if (isParallelBoundedProbe) {
                    activeBoundedProbeCount.decrementAndGet()
                }
            }

            if (!shouldContinue()) return null

            if (chunk == null || chunk.size <= offsetInsideBlock) {
                Log.e(TAG, "❌ Error al descargar chunk TDLib: offset=$alignedOffset fetchSize=$fetchSize")
                com.cineflix.android.util.ErrorLogCollector.log(TAG, "Req #$myRequestId fetch error: offset=$alignedOffset fetchSize=$fetchSize")
                return null
            }

            // Opportunistically cache true container type from offset 0 read at zero cost
            if (detectedContainer == null && pos == 0L && chunk.size >= offsetInsideBlock + 16) {
                val headLen = minOf(256, chunk.size - offsetInsideBlock)
                val head = chunk.copyOfRange(offsetInsideBlock, offsetInsideBlock + headLen)
                val sniffed = sniffContainerFromHeader(head, activeMime)
                detectedContainer = sniffed
                activeMime = sniffed.mimeType
            }

            val sliceEnd = minOf(chunk.size.toLong(), offsetInsideBlock + bytesToReadThisRound).toInt()
            val sliceSize = sliceEnd - offsetInsideBlock
            if (sliceSize <= 0) return null

            // Pin first 512 KB header prefix & last <=8 MB EOF <Cues>/moov slice in RAM for 0ms reloads
            if (pos == 0L) {
                val cap = minOf(sliceSize, FIRST_CHUNK_SIZE.toInt())
                val prevHead = cachedHeadPrefix
                if (prevHead == null || cap > prevHead.size) {
                    cachedHeadPrefix = chunk.copyOfRange(offsetInsideBlock, offsetInsideBlock + cap)
                }
            } else if (pos >= maxOf(0L, activeSize - MAX_PINNED_TAIL_SLICE_BYTES) &&
                sliceSize <= MAX_PINNED_TAIL_SLICE_BYTES.toInt()
            ) {
                val prevTail = cachedTailSlice
                if (prevTail == null ||
                    (pos + sliceSize == activeSize && pos < prevTail.startOffset) ||
                    sliceSize > prevTail.bytes.size
                ) {
                    cachedTailSlice = TailCacheSlice(
                        startOffset = pos,
                        bytes = chunk.copyOfRange(offsetInsideBlock, offsetInsideBlock + sliceSize)
                    )
                    if (pos + sliceSize == activeSize) {
                        maybeReleaseInactivePinnedPartSlot(partFileId)
                    }
                }
            }

            if (!isParallelBoundedProbe) {
                val prevPart = currentStreamingPartFileId
                if (partFileId > 0 && partFileId != prevPart) {
                    currentStreamingPartFileId = partFileId
                    if (prevPart > 0) {
                        maybeReleaseInactivePinnedPartSlot(prevPart)
                    }
                }
            }

            return PrefetchedSlice(
                globalStart = pos,
                buffer = chunk,
                offset = offsetInsideBlock,
                length = sliceSize,
                partFileId = partFileId,
                fromRamFastPath = false
            )
        }

        fun writeSliceToSocket(slice: PrefetchedSlice): Boolean {
            if (!slice.fromRamFastPath) {
                // Passively harvest any Matroska subtitle cues (and <Cues> index near EOF) in this slice at 0 extra I/O cost
                matroskaHeaderInfo?.let { mkvInfo ->
                    if (slice.globalStart >= maxOf(0L, activeSize - PARALLEL_PROBE_MAX_BYTES) ||
                        (mkvInfo.cuesOffset > 0L &&
                            slice.globalStart + slice.length > mkvInfo.cuesOffset &&
                            slice.globalStart <= mkvInfo.cuesOffset + 512_000L)
                    ) {
                        matroskaSubtitleExtractor.onPotentialCuesSliceRead(
                            sourceBuffer = slice.buffer,
                            sliceOffset = slice.offset,
                            sliceLength = slice.length,
                            rangeGlobalStart = slice.globalStart,
                            info = mkvInfo
                        )
                    }
                    matroskaSubtitleExtractor.harvestFromRawSlice(
                        sourceBuffer = slice.buffer,
                        sliceOffset = slice.offset,
                        sliceLength = slice.length,
                        rangeGlobalStart = slice.globalStart,
                        info = mkvInfo
                    )
                }
            }

            val patchedCopy = applyCastMatroskaPatches(
                sourceBuffer = slice.buffer,
                sliceOffset = slice.offset,
                sliceLength = slice.length,
                rangeGlobalStart = slice.globalStart,
                regionPatch = requestRegionPatch,
                clusterSwapper = requestClusterSwapper
            )

            val writeBuf = patchedCopy ?: slice.buffer
            val writeStart = if (patchedCopy != null) 0 else slice.offset
            val writeLen = patchedCopy?.size ?: slice.length

            try {
                var written = 0
                while (written < writeLen) {
                    if (!shouldContinue()) {
                        com.cineflix.android.util.ErrorLogCollector.log(
                            TAG,
                            "Req #$myRequestId superseded during write at pos=${slice.globalStart + written}"
                        )
                        return false
                    }
                    val step = minOf(SOCKET_WRITE_SLICE_BYTES, writeLen - written)
                    out.write(writeBuf, writeStart + written, step)
                    written += step
                    if (!isParallelBoundedProbe) {
                        currentStreamingBytesDelivered.addAndGet(step.toLong())
                        if (isRemoteCastRoute) {
                            recordRemoteMediaBytesSent(step)
                        }
                    }
                }
                out.flush()
            } catch (e: Exception) {
                streamStopped.set(true)
                Log.d(TAG, "Client socket closed during stream: ${e.message}")
                com.cineflix.android.util.ErrorLogCollector.log(
                    TAG,
                    "Req #$myRequestId client disconnected at pos=${slice.globalStart}: ${e.message}"
                )
                return false
            }

            if (isFirstChunk) {
                val elapsed = System.currentTimeMillis() - reqStartTime
                com.cineflix.android.util.ErrorLogCollector.log(
                    TAG,
                    "Req #$myRequestId first chunk delivered (${slice.length} bytes) in ${elapsed}ms"
                )
            }

            currentPos = slice.globalStart + slice.length
            isFirstChunk = false

            if (!slice.fromRamFastPath) {
                val streamed = bytesStreamedSinceGc.addAndGet(slice.length.toLong())
                if (streamed >= STORAGE_SAMPLE_BYTES && bytesStreamedSinceGc.compareAndSet(streamed, 0L)) {
                    engine?.logStreamStorage("delivered fileId=${slice.partFileId} offset=$currentPos")
                }
            }
            return true
        }

        val prefetchLock = Object()
        val prefetchQueue = java.util.ArrayDeque<PrefetchedSlice>()
        var queuedBytes = 0L
        var producerDone = false

        try {
            if (isParallelBoundedProbe) {
                val existingTail = cachedTailSlice
                val shouldAssembleTailCache = globalStart >= maxOf(0L, activeSize - MAX_PINNED_TAIL_SLICE_BYTES) &&
                    totalLength in 1..MAX_PINNED_TAIL_SLICE_BYTES &&
                    (existingTail == null || totalLength.toInt() > existingTail.bytes.size)
                val assembledTail = if (shouldAssembleTailCache) {
                    java.io.ByteArrayOutputStream(minOf(totalLength.toInt(), FIRST_CHUNK_SIZE.toInt()))
                } else {
                    null
                }
                var probeStep = 0
                while (currentPos <= requestedEnd && shouldContinue()) {
                    val probeSliceTarget = when {
                        totalLength <= PROBE_CHUNK_SIZE -> PROBE_CHUNK_SIZE
                        probeStep == 0 && isOpenEndedRange -> FIRST_CHUNK_SIZE
                        probeStep == 1 && isOpenEndedRange -> SECOND_CHUNK_SIZE
                        totalLength <= SECOND_CHUNK_SIZE -> SECOND_CHUNK_SIZE
                        else -> STREAM_CHUNK_SIZE
                    }
                    val slice = fetchLogicalSlice(currentPos, probeSliceTarget)
                    if (slice == null) {
                        if (!shouldContinue()) {
                            com.cineflix.android.util.ErrorLogCollector.log(TAG, "Req #$myRequestId superseded after fetch at pos=$currentPos")
                        }
                        break
                    }
                    if (assembledTail != null && assembledTail.size().toLong() + slice.length <= totalLength) {
                        assembledTail.write(slice.buffer, slice.offset, slice.length)
                    }
                    if (!writeSliceToSocket(slice)) break
                    probeStep++
                }
                if (assembledTail != null && assembledTail.size().toLong() == totalLength) {
                    cachedTailSlice = TailCacheSlice(startOffset = globalStart, bytes = assembledTail.toByteArray())
                    val (tailPartFileId, _) = resolvePart(requestedEnd.coerceAtLeast(0L) + videoOffset)
                    maybeReleaseInactivePinnedPartSlot(tailPartFileId)
                }
            } else {
                // Step 1: Deliver initial frame / RAM-pinned header synchronously for 0ms startup latency.
                // When a remote Cast/Smart TV seeks past the header (currentPos >= 512 KB), deliver a full 2 MB
                // initial cushion in a single TDLib call so the TV buffer does not run dry while the 4 MB prefetcher starts.
                var initialStepFailed = false
                while (currentPos <= requestedEnd && shouldContinue()) {
                    val headMem = cachedHeadPrefix
                    val canServeHeadFromRam = headMem != null && currentPos < headMem.size
                    if (!isFirstChunk && !canServeHeadFromRam) break
                    val initialTargetSize = if (isRemoteCastRoute && !canServeHeadFromRam && currentPos >= FIRST_CHUNK_SIZE) {
                        STREAM_CHUNK_SIZE
                    } else {
                        FIRST_CHUNK_SIZE
                    }
                    val slice = fetchLogicalSlice(currentPos, initialTargetSize)
                    if (slice == null) {
                        if (!shouldContinue()) {
                            com.cineflix.android.util.ErrorLogCollector.log(TAG, "Req #$myRequestId superseded after fetch at pos=$currentPos")
                        }
                        initialStepFailed = true
                        break
                    }
                    if (!writeSliceToSocket(slice)) {
                        initialStepFailed = true
                        break
                    }
                }
                if (initialStepFailed) {
                    return
                }

                // Step 2: Header-Settle Guard
                // When a player opens a connection at offset 0..512KB to inspect EBML <Tracks>, it almost always
                // sends a parallel <Cues> EOF probe or a resume-seek request within 100-175ms. Waiting briefly
                // here avoids locking BoundedVideoCache for 1.1s on a dead 0- header connection.
                // Skip the 180ms settle sleep when ExoPlayer has already probed <Cues>/moov into cachedTailSlice
                // and re-connected past byte 0 to start real playback.
                if (globalStart < FIRST_CHUNK_SIZE && currentPos <= FIRST_CHUNK_SIZE && currentPos <= requestedEnd && shouldContinue()) {
                    if (globalStart == 0L || cachedTailSlice == null) {
                        var settleWaitMs = 0L
                        while (settleWaitMs < 180L && shouldContinue()) {
                            try {
                                Thread.sleep(15L)
                                settleWaitMs += 15L
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                break
                            }
                        }
                    }
                    var probeWaitMs = 0L
                    while (activeBoundedProbeCount.get() > 0 && probeWaitMs < 1200L && shouldContinue()) {
                        try {
                            Thread.sleep(15L)
                            probeWaitMs += 15L
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                }

                // Step 3: Universal Asynchronous Read-Ahead Producer + Consumer Pipeline
                // Applies across ALL single-part and multipart videos of any size:
                //  - 16 MB buffer / 4 MB chunks for Wi-Fi Cast/DLNA resilience
                //  - 8 MB double-buffer on >=2 GB RAM devices / 4 MB double-buffer on <=1.65 GB RAM TVs
                //  - Fast 1 MB -> 2 MB -> 4 MB chunk ramp bounded strictly by remaining bytes
                val remainingStreamBytes = (requestedEnd - currentPos) + 1L
                val effectiveMaxPrefetchBytes = computeEffectivePrefetchBufferBytes(
                    isRemoteCastRoute = isRemoteCastRoute,
                    localPrefetchBufferBytes = localPrefetchBufferBytes,
                    remainingStreamBytes = remainingStreamBytes
                )
                if (currentPos <= requestedEnd && shouldContinue()) {
                    val initialPrefetchStart = currentPos
                    val exec = executor
                    if (!isRunning || exec.isShutdown) return
                    try {
                    exec.execute {
                        var prefetchPos = initialPrefetchStart
                        var prefetchStep = 0
                        try {
                            while (prefetchPos <= requestedEnd && shouldContinue()) {
                                var queueFull = false
                                synchronized(prefetchLock) {
                                    queueFull = queuedBytes >= effectiveMaxPrefetchBytes
                                }
                                if (queueFull && shouldContinue()) {
                                    // While the video read-ahead buffer is completely full, use idle TDLib time
                                    // to progressively harvest remaining <Cues> subtitle blocks into RAM!
                                    val subTrack = activeCastSubtitleTrackNum
                                    val mkvInfo = matroskaHeaderInfo
                                    if (isRemoteCastRoute &&
                                        subTrack > 0 &&
                                        mkvInfo != null &&
                                        activeBoundedProbeCount.get() == 0
                                    ) {
                                        val harvested = matroskaSubtitleExtractor.harvestNextCueBatchIfNeeded(
                                            info = mkvInfo,
                                            targetTrackNumber = subTrack,
                                            fromPositionMs = activeCastSubtitleStartMs,
                                            maxBatches = 1,
                                            maxBudgetMs = 220L
                                        )
                                        if (harvested > 0) {
                                            activeCastClusterBlockSwapper?.seedBoundaries(
                                                matroskaSubtitleExtractor.getDiscoveredClusterOffsets()
                                            )
                                            continue
                                        }
                                    }
                                    synchronized(prefetchLock) {
                                        if (queuedBytes >= effectiveMaxPrefetchBytes && shouldContinue()) {
                                            try {
                                                prefetchLock.wait(200L)
                                            } catch (_: InterruptedException) {
                                                Thread.currentThread().interrupt()
                                                return@execute
                                            }
                                        }
                                    }
                                    continue
                                }
                                if (!shouldContinue()) break

                                var probeWaitMs = 0L
                                while (activeBoundedProbeCount.get() > 0 && probeWaitMs < 1000L && shouldContinue()) {
                                    try {
                                        Thread.sleep(15L)
                                        probeWaitMs += 15L
                                    } catch (_: InterruptedException) {
                                        Thread.currentThread().interrupt()
                                        break
                                    }
                                }
                                if (!shouldContinue()) break

                                val remainingToEnd = (requestedEnd - prefetchPos) + 1L
                                val chunkTarget = computePrefetchChunkTarget(
                                    isRemoteCastRoute = isRemoteCastRoute,
                                    prefetchStep = prefetchStep,
                                    remainingBytes = remainingToEnd,
                                    cacheReadAheadBytes = currentCacheReadAheadBytes(),
                                    cacheLimitBytes = currentCacheLimitBytes()
                                )
                                if (chunkTarget <= 0L) break
                                val slice = fetchLogicalSlice(prefetchPos, chunkTarget) ?: break
                                prefetchPos += slice.length
                                prefetchStep++

                                var keepPrefetching = true
                                synchronized(prefetchLock) {
                                    if (shouldContinue()) {
                                        prefetchQueue.addLast(slice)
                                        queuedBytes += slice.length
                                        prefetchLock.notifyAll()
                                    } else {
                                        keepPrefetching = false
                                    }
                                }
                                if (!keepPrefetching) break
                            }
                        } finally {
                            synchronized(prefetchLock) {
                                producerDone = true
                                prefetchLock.notifyAll()
                            }
                        }
                    }

                    while (currentPos <= requestedEnd && shouldContinue()) {
                        val nextSlice: PrefetchedSlice?
                        synchronized(prefetchLock) {
                            while (prefetchQueue.isEmpty() && !producerDone && shouldContinue()) {
                                try {
                                    prefetchLock.wait(200L)
                                } catch (_: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    break
                                }
                            }
                            nextSlice = if (prefetchQueue.isNotEmpty()) {
                                val s = prefetchQueue.removeFirst()
                                queuedBytes -= s.length
                                prefetchLock.notifyAll()
                                s
                            } else {
                                null
                            }
                        }
                        if (nextSlice == null) {
                            if (!shouldContinue()) {
                                com.cineflix.android.util.ErrorLogCollector.log(TAG, "Req #$myRequestId superseded after fetch at pos=$currentPos")
                            }
                            break
                        }
                        if (!writeSliceToSocket(nextSlice)) {
                            break
                        }
                    }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        return
                    }
                } else if (!shouldContinue()) {
                    com.cineflix.android.util.ErrorLogCollector.log(TAG, "Req #$myRequestId superseded before fetch at pos=$currentPos")
                }
            }
        } finally {
            streamStopped.set(true)
            if (isParallelBoundedProbe) {
                activeProbeSockets.remove(socket)
            }
            synchronized(prefetchLock) {
                prefetchQueue.clear()
                queuedBytes = 0L
                prefetchLock.notifyAll()
            }
            if (!isParallelBoundedProbe && currentStreamingSocket == socket) {
                currentStreamingSocket = null
                currentStreamingStartOffset = -1L
            }
        }
    }

    private fun applyCastMatroskaPatches(
        sourceBuffer: ByteArray,
        sliceOffset: Int,
        sliceLength: Int,
        rangeGlobalStart: Long,
        regionPatch: MatroskaEbmlTrackPatcher.EbmlRegionPatch?,
        clusterSwapper: MatroskaEbmlTrackPatcher.ClusterBlockSwapper?
    ): ByteArray? {
        val headerPatched = if (regionPatch != null) {
            MatroskaEbmlTrackPatcher.applyRegionPatchToRange(
                sourceBuffer = sourceBuffer,
                sliceOffset = sliceOffset,
                sliceLength = sliceLength,
                rangeGlobalStart = rangeGlobalStart,
                patch = regionPatch
            )
        } else {
            null
        }
        if (clusterSwapper == null) return headerPatched

        return if (headerPatched != null) {
            clusterSwapper.patchSliceIfNeeded(
                sourceBuffer = headerPatched,
                sliceOffset = 0,
                sliceLength = headerPatched.size,
                rangeGlobalStart = rangeGlobalStart
            ) ?: headerPatched
        } else {
            clusterSwapper.patchSliceIfNeeded(
                sourceBuffer = sourceBuffer,
                sliceOffset = sliceOffset,
                sliceLength = sliceLength,
                rangeGlobalStart = rangeGlobalStart
            )
        }
    }

    private fun parseRange(rangeHeader: String, totalSize: Long): Pair<Long, Long>? {
        if (totalSize <= 0L || !rangeHeader.startsWith("bytes=", ignoreCase = true)) return null
        val clean = rangeHeader.substringAfter("=").trim().substringBefore(",")
        val dashIdx = clean.indexOf('-')
        if (dashIdx < 0) return null

        val startStr = clean.substring(0, dashIdx).trim()
        val endStr = clean.substring(dashIdx + 1).trim()

        if (startStr.isEmpty()) {
            // Suffix range: bytes=-500000 (last 500000 bytes)
            val suffix = endStr.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            val start = maxOf(0L, totalSize - suffix)
            return Pair(start, totalSize - 1)
        }

        val start = startStr.toLongOrNull() ?: return null
        if (start < 0L || start >= totalSize) return null
        val end = if (endStr.isNotBlank()) {
            val parsedEnd = endStr.toLongOrNull() ?: return null
            if (parsedEnd < start) return null
            parsedEnd
        } else {
            totalSize - 1
        }

        return Pair(start, min(end, totalSize - 1))
    }

    private fun sendSimple(socket: Socket, code: Int, reason: String) {
        try {
            val body = "$code $reason\r\n"
            val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
            val header = "HTTP/1.1 $code $reason\r\n" +
                         "Content-Type: text/plain; charset=utf-8\r\n" +
                         "Content-Length: ${bodyBytes.size}\r\n" +
                         buildCommonDlnaAndCorsHeaders() +
                         "Connection: close\r\n\r\n"
            val out = socket.getOutputStream()
            out.write(header.toByteArray(StandardCharsets.US_ASCII))
            out.write(bodyBytes)
            out.flush()
        } catch (_: Exception) {}
    }
}
