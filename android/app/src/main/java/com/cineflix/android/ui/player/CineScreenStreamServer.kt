package com.cineflix.android.ui.player

import android.util.Log
import com.cineflix.android.TelegramEngine
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * CineScreenStreamServer — Dedicated lightweight streaming server for the 16-bit retro cinema screen in WebView.
 *
 * Runs completely isolated from the main PlayerActivity / LocalStreamServer to guarantee 100% stability
 * of normal full playback while providing direct HTTP Range streaming to Android WebView's HTML5 video element.
 */
class CineScreenStreamServer internal constructor(
    private val engine: TelegramEngine?,
    private val localPrefetchBufferBytes: Long = DEFAULT_LOCAL_PREFETCH_BUFFER_BYTES,
    private val customRangeReader: ((fileId: Int, offset: Long, count: Long, fileSizeHint: Long, isCancelled: (() -> Boolean)?) -> ByteArray?)? = null,
    private val customCacheBudgetProvider: (() -> Pair<Long, Long>)? = null
) {

    constructor(
        engine: TelegramEngine,
        localPrefetchBufferBytes: Long = DEFAULT_LOCAL_PREFETCH_BUFFER_BYTES
    ) : this(engine, localPrefetchBufferBytes, null, null)

    private class PrefetchedSlice(
        val globalStart: Long,
        val buffer: ByteArray,
        val offset: Int,
        val length: Int
    )

    companion object {
        private const val TAG = "CineScreenStream"
        private const val PROBE_CHUNK_SIZE = 256L * 1024L        // 256 KB for tiny bounded header/index probes
        private const val FIRST_CHUNK_SIZE = 512L * 1024L        // 512 KB for instant initial video frame
        private const val SECOND_CHUNK_SIZE = 1024L * 1024L      // 1 MB fast second step
        private const val STREAM_CHUNK_SIZE = 2097152L           // 2 MB warm-up / bounded probe step
        private const val DEFAULT_LOCAL_PREFETCH_BUFFER_BYTES = 4L * 1024L * 1024L // 4 MB base local double-buffer
        private const val MAX_PINNED_TAIL_SLICE_BYTES = 8L * 1024L * 1024L
        private const val SOCKET_WRITE_SLICE_BYTES = 256 * 1024  // 256 KB smooth TCP slices
        private const val ALIGNMENT = 131072L                   // 128 KB (TDLib MTProto block alignment)
    }

    private var serverSocket: ServerSocket? = null
    @Volatile private var executor: ExecutorService = Executors.newCachedThreadPool()
    private val clients = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()

    @Volatile private var activeFileId: Int = -1
    @Volatile private var activeSize: Long = 0L
    @Volatile private var activeMime: String = "video/mp4"
    @Volatile private var activeParts: List<FilePart>? = null
    @Volatile private var isRunning: Boolean = false

    private val ownerToken = "cine_${System.nanoTime()}"
    private val requestSwapLock = Any()
    private val activeRequestId = java.util.concurrent.atomic.AtomicLong(0L)
    private val activeBoundedProbeCount = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var currentStreamingSocket: Socket? = null
    @Volatile private var currentStreamingStartOffset: Long = -1L
    private val currentStreamingBytesDelivered = java.util.concurrent.atomic.AtomicLong(0L)
    private val activeProbeSockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()

    @Volatile
    var listeningPort: Int = 0
        private set

    fun start(
        fileId: Int,
        totalSize: Long,
        mimeType: String = "video/mp4",
        multipartParts: List<FilePart>? = null
    ): String {
        isRunning = false
        activeRequestId.incrementAndGet()
        closeActiveProbeSockets()
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        clients.clear()
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null

        if (executor.isShutdown || executor.isTerminated) {
            executor = Executors.newCachedThreadPool()
        }

        activeParts = multipartParts
        activeFileId = fileId
        val effectiveSize = multipartParts?.sumOf { it.size }?.takeIf { it > 0 } ?: totalSize
        activeSize = if (effectiveSize > 0) effectiveSize else 2_000_000_000L
        activeMime = if (mimeType.isNotBlank()) mimeType else "video/mp4"

        val s = ServerSocket(0, 16)
        serverSocket = s
        listeningPort = s.localPort
        isRunning = true
        runCatching { engine?.onStreamOwnerStarted(ownerToken) }

        val streamUrl = "http://127.0.0.1:$listeningPort/stream"
        activeRequestId.set(0L)
        activeBoundedProbeCount.set(0)
        currentStreamingSocket = null
        currentStreamingStartOffset = -1L
        currentStreamingBytesDelivered.set(0L)
        activeProbeSockets.clear()
        Log.i(TAG, "🍿 CineScreenStreamServer iniciado en $streamUrl (fileId=$fileId, size=$activeSize, mime=$activeMime, parts=${multipartParts?.size ?: 1})")

        val exec = executor
        exec.execute {
            while (isRunning && !s.isClosed) {
                try {
                    val client = s.accept()
                    clients.add(client)
                    exec.execute {
                        try { handleClient(client) } finally { clients.remove(client) }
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

    fun isActivelyRunning(): Boolean = isRunning && listeningPort > 0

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

    fun stop(keepCacheForImmediateHandoff: Boolean = false, replacingWithNewStream: Boolean = false) {
        val fileToPurge = activeFileId
        val partsToPurge = activeParts
        isRunning = false
        runCatching { engine?.onStreamOwnerStopped(ownerToken) }
        activeRequestId.incrementAndGet()
        currentStreamingSocket = null
        currentStreamingStartOffset = -1L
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
        activeParts = null
        if (!keepCacheForImmediateHandoff && engine != null) {
            val idsToPurge = buildSet {
                if (fileToPurge > 0) add(fileToPurge)
                partsToPurge?.forEach { if (it.fileId > 0) add(it.fileId) }
            }
            if (replacingWithNewStream ||
                com.cineflix.android.ui.player.cast.CastSessionCoordinator.isCastingActive ||
                PlayerActivity.isPlaybackOrLaunchActive()
            ) {
                engine.releaseSpecificVideoFiles(idsToPurge)
            } else {
                engine.purgeAllStreamingCaches(idsToPurge)
            }
            Log.i(TAG, "🛑 CineScreenStreamServer detenido y caché de streaming vaciada (ids=${idsToPurge.size}, replace=$replacingWithNewStream)")
        } else {
            Log.i(TAG, "🔄 CineScreenStreamServer detenido preservando caché para paso inmediato a pantalla completa")
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.tcpNoDelay = true
                s.soTimeout = 20000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                val requestLine = reader.readLine() ?: return

                val parts = requestLine.split(" ")
                if (parts.size < 2) {
                    sendSimple(s, 400, "Bad Request")
                    return
                }

                val method = parts[0].uppercase(Locale.ROOT)
                val path = parts[1]

                var rangeHeader: String? = null
                var line: String? = reader.readLine()
                while (!line.isNullOrEmpty()) {
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(":").trim()
                    }
                    line = reader.readLine()
                }

                if (method == "OPTIONS") {
                    val header = "HTTP/1.1 204 No Content\r\n" +
                                 "Access-Control-Allow-Origin: *\r\n" +
                                 "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                                 "Access-Control-Allow-Headers: Range, Accept-Encoding, Origin, User-Agent\r\n" +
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

                val total = activeSize
                if (total <= 0) {
                    sendSimple(s, 503, "Stream Not Ready")
                    return
                }

                if (method == "HEAD") {
                    val header = "HTTP/1.1 200 OK\r\n" +
                                 "Access-Control-Allow-Origin: *\r\n" +
                                 "Content-Type: $activeMime\r\n" +
                                 "Content-Length: $total\r\n" +
                                 "Accept-Ranges: bytes\r\n" +
                                 "Connection: close\r\n\r\n"
                    val out = s.getOutputStream()
                    out.write(header.toByteArray(StandardCharsets.US_ASCII))
                    out.flush()
                    return
                }

                if (method != "GET") {
                    sendSimple(s, 405, "Method Not Allowed")
                    return
                }

                // GET handling
                val range = if (rangeHeader != null) {
                    parseRange(rangeHeader, total)
                } else {
                    Pair(0L, total - 1)
                }

                if (range == null) {
                    val err = "HTTP/1.1 416 Range Not Satisfiable\r\nAccess-Control-Allow-Origin: *\r\nContent-Range: bytes */$total\r\nConnection: close\r\n\r\n"
                    s.getOutputStream().write(err.toByteArray(StandardCharsets.US_ASCII))
                    s.getOutputStream().flush()
                    return
                }

                val start = range.first
                val requestedEnd = range.second

                if (start >= total || requestedEnd < start) {
                    val err = "HTTP/1.1 416 Range Not Satisfiable\r\nAccess-Control-Allow-Origin: *\r\nContent-Range: bytes */$total\r\nConnection: close\r\n\r\n"
                    s.getOutputStream().write(err.toByteArray(StandardCharsets.US_ASCII))
                    s.getOutputStream().flush()
                    return
                }

                val hasRangeHeader = rangeHeader != null
                val isSuffixRange = LocalStreamServer.isSuffixRangeHeader(rangeHeader)
                val isOpenEndedRange = LocalStreamServer.isOpenEndedRangeHeader(rangeHeader)
                serveStream(s, start, requestedEnd, hasRangeHeader, isSuffixRange, isOpenEndedRange)
            } catch (e: Exception) {
                Log.d(TAG, "Client socket closed: ${e.message}")
            }
        }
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

    private fun serveStream(
        socket: Socket,
        globalStart: Long,
        requestedEnd: Long,
        hasRangeHeader: Boolean = true,
        isSuffixRange: Boolean = false,
        isOpenEndedRange: Boolean = false
    ) {
        val totalLength = (requestedEnd - globalStart) + 1
        if (totalLength <= 0) {
            sendSimple(socket, 416, "Range Not Satisfiable")
            return
        }

        val activeStreamSock = currentStreamingSocket
        val hasActiveHeaderStream = activeStreamSock != null &&
            !activeStreamSock.isClosed &&
            currentStreamingStartOffset in 0L until FIRST_CHUNK_SIZE &&
            currentStreamingBytesDelivered.get() <= MAX_PINNED_TAIL_SLICE_BYTES

        val isParallelBoundedProbe = LocalStreamServer.isParallelBoundedProbeRequest(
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
            var shouldCloseProbes = false
            synchronized(requestSwapLock) {
                val prevReqId = activeRequestId.get()
                oldSocket = currentStreamingSocket
                currentStreamingSocket = socket
                currentStreamingStartOffset = globalStart
                currentStreamingBytesDelivered.set(0L)
                myRequestId = activeRequestId.incrementAndGet()
                shouldCloseProbes = prevReqId > 0L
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

        val out = socket.getOutputStream()
        val header = if (hasRangeHeader) {
            "HTTP/1.1 206 Partial Content\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Content-Type: $activeMime\r\n" +
            "Content-Length: $totalLength\r\n" +
            "Content-Range: bytes $globalStart-$requestedEnd/$activeSize\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Connection: close\r\n\r\n"
        } else {
            "HTTP/1.1 200 OK\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Content-Type: $activeMime\r\n" +
            "Content-Length: $totalLength\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Connection: close\r\n\r\n"
        }

        try {
            out.write(header.toByteArray(StandardCharsets.US_ASCII))
            out.flush()
        } catch (e: Exception) {
            if (isParallelBoundedProbe) activeProbeSockets.remove(socket)
            Log.d(TAG, "Socket closed before writing header: ${e.message}")
            return
        }

        var currentPos = globalStart

        fun fetchLogicalSlice(pos: Long, targetChunkSize: Long): PrefetchedSlice? {
            if (pos > requestedEnd || !shouldContinue()) return null
            val remainingInRequest = requestedEnd - pos + 1
            if (remainingInRequest <= 0L) return null

            val (partFileId, localOffset) = resolvePart(pos)
            val partSize = activeParts?.find { it.fileId == partFileId }?.size ?: activeSize
            val availableInPart = maxOf(0L, partSize - localOffset)
            val maxCanRead = minOf(remainingInRequest, availableInPart)
            if (maxCanRead <= 0L || !shouldContinue()) return null

            val alignedOffset = localOffset - (localOffset % ALIGNMENT)
            val offsetInsideBlock = (localOffset - alignedOffset).toInt()
            val bytesToReadThisRound = clampPayloadCountForCacheBudget(
                minOf(targetChunkSize, maxCanRead),
                offsetInsideBlock
            )
            val neededBytes = offsetInsideBlock + bytesToReadThisRound
            val blocks = (neededBytes + ALIGNMENT - 1) / ALIGNMENT
            val fetchSize = min(blocks * ALIGNMENT, partSize - alignedOffset)
            if (fetchSize <= offsetInsideBlock) return null

            val effectiveSizeHint = minOf(partSize, ((localOffset + maxCanRead + ALIGNMENT - 1) / ALIGNMENT) * ALIGNMENT)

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
                        fileSizeHint = effectiveSizeHint,
                        isCancelled = { !shouldContinue() }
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
                Log.e(TAG, "❌ Error al descargar chunk TDLib para pantalla cine: partId=$partFileId offset=$alignedOffset fetchSize=$fetchSize")
                return null
            }

            val sliceEnd = minOf(chunk.size.toLong(), offsetInsideBlock + bytesToReadThisRound).toInt()
            val sliceSize = sliceEnd - offsetInsideBlock
            if (sliceSize <= 0) return null

            return PrefetchedSlice(
                globalStart = pos,
                buffer = chunk,
                offset = offsetInsideBlock,
                length = sliceSize
            )
        }

        fun writeSliceToSocket(slice: PrefetchedSlice): Boolean {
            try {
                var written = 0
                while (written < slice.length) {
                    if (!shouldContinue()) return false
                    val step = minOf(SOCKET_WRITE_SLICE_BYTES, slice.length - written)
                    out.write(slice.buffer, slice.offset + written, step)
                    written += step
                    if (!isParallelBoundedProbe) {
                        currentStreamingBytesDelivered.addAndGet(step.toLong())
                    }
                }
                out.flush()
            } catch (e: Exception) {
                streamStopped.set(true)
                Log.d(TAG, "Socket write error at pos=${slice.globalStart}: ${e.message}")
                return false
            }
            currentPos = slice.globalStart + slice.length
            return true
        }

        val prefetchLock = Object()
        val prefetchQueue = java.util.ArrayDeque<PrefetchedSlice>()
        var queuedBytes = 0L
        var producerDone = false

        try {
            if (isParallelBoundedProbe) {
                var probeStep = 0
                while (currentPos <= requestedEnd && shouldContinue()) {
                    val probeTarget = when {
                        totalLength <= PROBE_CHUNK_SIZE -> PROBE_CHUNK_SIZE
                        probeStep == 0 -> FIRST_CHUNK_SIZE
                        probeStep == 1 || totalLength <= SECOND_CHUNK_SIZE -> SECOND_CHUNK_SIZE
                        else -> STREAM_CHUNK_SIZE
                    }
                    val slice = fetchLogicalSlice(currentPos, probeTarget) ?: break
                    if (!writeSliceToSocket(slice)) break
                    probeStep++
                }
            } else {
                // Step 1: Deliver initial 512 KB frame synchronously for instant WebView video startup
                if (currentPos <= requestedEnd && shouldContinue()) {
                    val firstSlice = fetchLogicalSlice(currentPos, FIRST_CHUNK_SIZE)
                    if (firstSlice == null || !writeSliceToSocket(firstSlice)) {
                        return
                    }
                }

                // Step 2: Universal double-buffer (4 MB on <=1.65 GB RAM TVs, 8 MB on >=2 GB RAM devices)
                // and fast 1 MB -> 2 MB -> 4 MB chunk ramp bounded strictly by remaining bytes
                val remainingStreamBytes = (requestedEnd - currentPos) + 1L
                val effectiveMaxPrefetchBytes = LocalStreamServer.computeEffectivePrefetchBufferBytes(
                    isRemoteCastRoute = false,
                    localPrefetchBufferBytes = localPrefetchBufferBytes,
                    remainingStreamBytes = remainingStreamBytes
                )
                if (currentPos <= requestedEnd && shouldContinue()) {
                    val initialPrefetchStart = currentPos
                    val exec = executor
                    if (exec.isShutdown) return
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
                                val chunkTarget = LocalStreamServer.computePrefetchChunkTarget(
                                    isRemoteCastRoute = false,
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
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        return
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
                        if (nextSlice == null) break
                        if (!writeSliceToSocket(nextSlice)) break
                    }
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

    private fun parseRange(rangeHeader: String, totalSize: Long): Pair<Long, Long>? {
        if (!rangeHeader.startsWith("bytes=", ignoreCase = true)) return null
        val clean = rangeHeader.substringAfter("=").trim().substringBefore(",")
        val dashIdx = clean.indexOf('-')
        if (dashIdx < 0) return null

        val startStr = clean.substring(0, dashIdx).trim()
        val endStr = clean.substring(dashIdx + 1).trim()

        if (startStr.isEmpty()) {
            val suffix = endStr.toLongOrNull() ?: return null
            val start = maxOf(0L, totalSize - suffix)
            return Pair(start, totalSize - 1)
        }

        val start = startStr.toLongOrNull() ?: return null
        val end = if (endStr.isNotBlank()) {
            endStr.toLongOrNull() ?: (totalSize - 1)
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
                         "Access-Control-Allow-Origin: *\r\n" +
                         "Content-Type: text/plain; charset=utf-8\r\n" +
                         "Content-Length: ${bodyBytes.size}\r\n" +
                         "Connection: close\r\n\r\n"
            val out = socket.getOutputStream()
            out.write(header.toByteArray(StandardCharsets.US_ASCII))
            out.write(bodyBytes)
            out.flush()
        } catch (_: Exception) {}
    }
}
