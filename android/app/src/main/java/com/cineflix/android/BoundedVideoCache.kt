package com.cineflix.android

/**
 * Bounded disk window shared by HTTP readers, supporting up to [maxActiveFiles] concurrent
 * LRU part windows (eliminating Part 1 + last-part `<Cues>`/`moov` thrashing on multipart remuxes)
 * and optional window-bounded continuous read-ahead ([readAheadBytes]) while strictly guaranteeing
 * total reserved disk bytes across all active slots never exceed [limitBytes].
 *
 * Bytes returned to callers are owned RAM copies; deleting the TDLib cache cannot invalidate them.
 * Never allow another download after an unconfirmed purge.
 */
internal class BoundedVideoCache(
    private val backend: Backend,
    limitBytes: Long = 32L * 1024 * 1024,
    maxActiveFiles: Int = 1,
    readAheadBytes: Long = 0L
) {
    interface Backend {
        fun purge(fileId: Int): Boolean
        fun cached(fileId: Int, offset: Long, count: Long): ByteArray?
        fun download(fileId: Int, offset: Long, count: Long): ByteArray?
        fun downloadWithAhead(
            fileId: Int,
            offset: Long,
            count: Long,
            aheadBytes: Long,
            isCancelled: (() -> Boolean)?
        ): ByteArray? = download(fileId, offset, count)
        fun prefetchAhead(fileId: Int, offset: Long, count: Long) {}
        fun queryDownloadedBytes(fileId: Int): Long = -1L
    }

    private class FileSlot(
        var reservedBytes: Long = 0L,
        var needsPurge: Boolean = true,
        var coveredStart: Long = -1L,
        var coveredEnd: Long = -1L,
        var sequentialReadsInWindow: Int = 0,
        var windowDeliveredBytes: Long = 0L
    )

    companion object {
        private const val MB = 1024L * 1024L
        internal const val ALIGNMENT_BYTES = 131_072L                  // 128 KB TDLib chunk alignment
        private const val MIN_STREAM_READ_FOR_PREFETCH_BYTES = 524_288L // >= 512 KB (skip tiny metadata probes)
        private const val MIN_PREFETCH_GRANT_BYTES = 524_288L          // >= 512 KB minimum ahead extension
        private const val INITIAL_STREAM_AHEAD_BYTES = 2L * MB         // ~2 MB lightweight first-frame burst
        private const val MIN_DELIVERED_BEFORE_FULL_AHEAD_BYTES = 1L * MB // Keep ~2 MB cap until >=1 MB payload is delivered
        private const val LOW_DISK_TIER_THRESHOLD_BYTES = 250L * MB
        private const val CRITICAL_DISK_TIER_THRESHOLD_BYTES = 50L * MB
        private const val LOW_DISK_SAFE_FLOOR_BYTES = 8L * MB          // Safe floor on <50 MB when <= usableSpace / 4

        internal fun alignDownToTdlibChunk(bytes: Long): Long {
            if (bytes < ALIGNMENT_BYTES) return 0L
            return bytes - (bytes % ALIGNMENT_BYTES)
        }

        /**
         * Computes `(limitBytes, readAheadBytes)` dynamically from current real `usableSpace` on disk:
         *  - `< 50 MB`      -> safe floor (`8 MB`) clamped to `<= usableSpaceBytes / 4` (128 KB aligned; min 128 KB block)
         *  - `50–250 MB`    -> proportional `<= 20%` of `usableSpaceBytes` (e.g. `100 MB -> 20 MB` limit / `3.25 MB` 128 KB-aligned read-ahead)
         *  - `250–600 MB`   -> `48 MB` limit  (`8 MB` steady read-ahead)
         *  - `600 MB–2 GB`  -> `96 MB` limit  (`16 MB` steady read-ahead)
         *  - `2–6 GB`       -> `256 MB` limit (`24 MB` steady read-ahead)
         *  - `6–15 GB`      -> `512 MB` limit (`32 MB` steady read-ahead)
         *  - `15–30 GB`     -> `1.0 GB` limit (`32 MB` steady read-ahead)
         *  - `>= 30 GB`     -> `1.5 GB` limit (`32 MB` steady read-ahead)
         */
        fun computeDynamicCacheBudget(usableSpaceBytes: Long): Pair<Long, Long> {
            return when {
                usableSpaceBytes >= 30_720L * MB -> Pair(1_536L * MB, 32L * MB)
                usableSpaceBytes >= 15_360L * MB -> Pair(1_024L * MB, 32L * MB)
                usableSpaceBytes >= 6_144L * MB -> Pair(512L * MB, 32L * MB)
                usableSpaceBytes >= 2_048L * MB -> Pair(256L * MB, 24L * MB)
                usableSpaceBytes >= 600L * MB -> Pair(96L * MB, 16L * MB)
                usableSpaceBytes >= LOW_DISK_TIER_THRESHOLD_BYTES -> Pair(48L * MB, 8L * MB)
                else -> {
                    val safeUsable = usableSpaceBytes.coerceAtLeast(0L)
                    val rawLimit = if (safeUsable >= CRITICAL_DISK_TIER_THRESHOLD_BYTES) {
                        minOf(48L * MB, safeUsable / 5L)
                    } else {
                        maxOf(safeUsable / 5L, minOf(LOW_DISK_SAFE_FLOOR_BYTES, safeUsable / 4L))
                    }
                    val limit = alignDownToTdlibChunk(rawLimit).coerceAtLeast(ALIGNMENT_BYTES)
                    val alignedAhead = alignDownToTdlibChunk(limit / 6L)
                    val ahead = if (alignedAhead >= MIN_PREFETCH_GRANT_BYTES) alignedAhead else 0L
                    Pair(limit, ahead)
                }
            }
        }

        /**
         * Computes TDLib's `storage_max_files_size` option in bytes:
         *  - `>= 250 MB` free: `cacheLimitBytes + 32 MB` while streaming, `32 MB` when idle.
         *  - `< 250 MB` free: proportional margin (`cacheLimitBytes + ~25%` 128 KB-aligned, never exceeding
         *    `25%` of `usableSpace` on `50–250 MB` or `~31.25%` on `< 50 MB`) while streaming, and `<= 10%`
         *    of `usableSpace` (128 KB-aligned, bounded by `cacheLimitBytes`) when idle.
         */
        fun computeDynamicTdlibMaxFilesBytes(
            usableSpaceBytes: Long,
            cacheLimitBytes: Long,
            hasActiveStream: Boolean
        ): Long {
            val safeLimit = cacheLimitBytes.coerceAtLeast(ALIGNMENT_BYTES)
            if (usableSpaceBytes >= LOW_DISK_TIER_THRESHOLD_BYTES) {
                return if (hasActiveStream) safeLimit + 32L * MB else 32L * MB
            }
            val safeUsable = usableSpaceBytes.coerceAtLeast(0L)
            val maxSafeLimitForUsable = computeDynamicCacheBudget(safeUsable).first
            val effectiveLimit = minOf(safeLimit, maxSafeLimitForUsable)
            return if (hasActiveStream) {
                val margin = alignDownToTdlibChunk(effectiveLimit / 4L).coerceAtMost(32L * MB)
                effectiveLimit + margin
            } else {
                val rawIdle = alignDownToTdlibChunk(safeUsable / 10L)
                rawIdle.coerceIn(ALIGNMENT_BYTES, minOf(32L * MB, effectiveLimit))
            }
        }

        /**
         * Absorbs minor (`<= 10%`) mid-stream `usableSpace` fluctuations caused by log/binlog/metadata
         * block writes when ample untouched free disk headroom (`rawFreeBytes >= 3 * currentLimitBytes`)
         * remains, preventing active streaming windows from self-purging on a 128 KB downward tick or
         * flapping across tier boundaries, while shrinking immediately on real disk pressure or when idle.
         */
        internal fun stabilizeEffectiveUsableBytes(
            lastEffectiveUsableBytes: Long,
            candidateEffectiveUsableBytes: Long,
            currentLimitBytes: Long,
            rawFreeBytes: Long,
            hasActiveStream: Boolean
        ): Long {
            val safeCandidate = candidateEffectiveUsableBytes.coerceAtLeast(0L)
            if (!hasActiveStream ||
                lastEffectiveUsableBytes <= 0L ||
                currentLimitBytes <= 0L ||
                safeCandidate >= lastEffectiveUsableBytes
            ) {
                return safeCandidate
            }
            val safeRawFree = rawFreeBytes.coerceAtLeast(0L)
            val minHeadroomBytes = currentLimitBytes * 3L
            val significantDropThreshold = (lastEffectiveUsableBytes * 9L) / 10L
            if (safeRawFree < minHeadroomBytes || safeCandidate <= significantDropThreshold) {
                return safeCandidate
            }
            return lastEffectiveUsableBytes
        }
    }

    @Volatile
    private var limitBytes: Long = limitBytes.coerceAtLeast(1L)

    @Volatile
    private var readAheadBytes: Long = readAheadBytes.coerceAtLeast(0L)

    private val effectiveMaxActiveFiles = maxActiveFiles.coerceAtLeast(1)
    private val slots = LinkedHashMap<Int, FileSlot>(4, 0.75f, true)
    private val unconfirmedPurgeIds = LinkedHashSet<Int>()

    fun getLimitBytes(): Long = limitBytes

    fun getReadAheadBytes(): Long = readAheadBytes

    @Synchronized
    fun getReservedBytesForFile(fileId: Int): Long = slots[fileId]?.reservedBytes ?: 0L

    @Synchronized
    fun getTotalReservedBytes(): Long = totalReservedBytes()

    @Synchronized
    fun updateLimits(newLimitBytes: Long, newReadAheadBytes: Long) {
        limitBytes = newLimitBytes.coerceAtLeast(1L)
        readAheadBytes = newReadAheadBytes.coerceAtLeast(0L)
        while (totalReservedBytes() > limitBytes && slots.size > 1) {
            val eldestId = slots.keys.first()
            if (!evictSlot(eldestId)) break
        }
        if (totalReservedBytes() > limitBytes) {
            slots.values.forEach { it.needsPurge = true }
        }
    }

    private fun totalReservedBytes(): Long = slots.values.sumOf { it.reservedBytes }

    private fun otherReservedBytes(excludingFileId: Int): Long =
        slots.entries.sumOf { (id, s) -> if (id == excludingFileId) 0L else s.reservedBytes }

    private fun evictSlot(targetFileId: Int): Boolean {
        slots[targetFileId]?.needsPurge = true
        val ok = backend.purge(targetFileId)
        if (ok) {
            slots.remove(targetFileId)
            unconfirmedPurgeIds.remove(targetFileId)
        } else {
            unconfirmedPurgeIds.add(targetFileId)
        }
        return ok
    }

    private fun flushUnconfirmedPurges(purgedOut: MutableSet<Int>? = null): Boolean {
        if (unconfirmedPurgeIds.isEmpty()) return true
        val pending = unconfirmedPurgeIds.toList()
        for (fid in pending) {
            if (backend.purge(fid)) {
                unconfirmedPurgeIds.remove(fid)
                slots.remove(fid)
                purgedOut?.add(fid)
            } else {
                slots[fid]?.needsPurge = true
                return false
            }
        }
        return true
    }

    private fun evictIdleOthersUntil(predicate: () -> Boolean, keepFileId: Int): Boolean {
        while (!predicate()) {
            val eldestOther = slots.keys.firstOrNull { it != keepFileId } ?: return false
            if (!evictSlot(eldestOther)) return false
        }
        return true
    }

    private fun computeAheadGrant(slot: FileSlot, desiredExtra: Long, fileSizeHint: Long): Long {
        if (desiredExtra <= 0L) return 0L
        val roomInLimit = (limitBytes - totalReservedBytes()).coerceAtLeast(0L)
        if (roomInLimit <= 0L) return 0L
        val roomInFile = when {
            fileSizeHint > 0L -> (fileSizeHint - slot.coveredEnd).coerceAtLeast(0L)
            fileSizeHint == 0L -> 0L
            else -> Long.MAX_VALUE
        }
        val raw = minOf(desiredExtra, minOf(roomInLimit, roomInFile))
        if (raw <= 0L) return 0L
        if (fileSizeHint > 0L && slot.coveredEnd + raw == fileSizeHint) {
            return raw
        }
        val aligned = if (limitBytes < ALIGNMENT_BYTES) {
            raw
        } else {
            raw - (raw % ALIGNMENT_BYTES)
        }
        val minGrant = if (limitBytes < MIN_PREFETCH_GRANT_BYTES) 1L else MIN_PREFETCH_GRANT_BYTES
        return if (aligned >= minGrant) aligned else 0L
    }

    private fun maybeExtendPrefetch(
        fileId: Int,
        slot: FileSlot,
        readCount: Long,
        readEnd: Long,
        fileSizeHint: Long
    ) {
        if (readAheadBytes <= 0L) return
        val isRealStreamTier = limitBytes >= MIN_STREAM_READ_FOR_PREFETCH_BYTES
        val minRead = if (!isRealStreamTier) 1L else MIN_STREAM_READ_FOR_PREFETCH_BYTES
        if (readCount < minRead) return
        if (slot.coveredStart < 0L || readEnd < slot.coveredStart || readEnd > slot.coveredEnd) return
        if (isRealStreamTier) {
            slot.sequentialReadsInWindow++
            slot.windowDeliveredBytes += readCount
        }
        val effectiveAheadTarget = if (isRealStreamTier && slot.windowDeliveredBytes < MIN_DELIVERED_BEFORE_FULL_AHEAD_BYTES) {
            minOf(readAheadBytes, INITIAL_STREAM_AHEAD_BYTES)
        } else {
            readAheadBytes
        }
        val alreadyAhead = slot.coveredEnd - readEnd
        val watermark = if (isRealStreamTier) (effectiveAheadTarget * 3L) / 4L else effectiveAheadTarget / 2L
        if (alreadyAhead > watermark) return
        val desiredExtra = (effectiveAheadTarget - alreadyAhead).coerceAtLeast(0L)
        val grant = computeAheadGrant(slot, desiredExtra, fileSizeHint)
        if (grant > 0L) {
            slot.reservedBytes += grant
            slot.coveredEnd += grant
            backend.prefetchAhead(fileId, readEnd, slot.coveredEnd - readEnd)
        }
    }

    @Synchronized
    fun release(fileId: Int): Boolean {
        slots[fileId]?.needsPurge = true
        val ok = backend.purge(fileId)
        if (ok) {
            slots.remove(fileId)
            unconfirmedPurgeIds.remove(fileId)
        } else {
            unconfirmedPurgeIds.add(fileId)
        }
        return ok
    }

    @Synchronized
    fun releaseAll(): Boolean {
        val allIds = LinkedHashSet<Int>().apply {
            addAll(unconfirmedPurgeIds)
            addAll(slots.keys)
        }
        slots.values.forEach {
            it.needsPurge = true
            it.reservedBytes = 0L
            it.coveredStart = -1L
            it.coveredEnd = -1L
            it.sequentialReadsInWindow = 0
            it.windowDeliveredBytes = 0L
        }
        if (allIds.isEmpty()) return true
        var allOk = true
        for (fid in allIds) {
            if (backend.purge(fid)) {
                slots.remove(fid)
                unconfirmedPurgeIds.remove(fid)
            } else {
                unconfirmedPurgeIds.add(fid)
                allOk = false
            }
        }
        return allOk
    }

    @Synchronized
    fun read(
        fileId: Int,
        offset: Long,
        count: Long,
        isCancelled: (() -> Boolean)? = null
    ): ByteArray? = read(fileId, offset, count, fileSizeHint = -1L, isCancelled = isCancelled)

    @Synchronized
    fun read(
        fileId: Int,
        offset: Long,
        count: Long,
        fileSizeHint: Long,
        isCancelled: (() -> Boolean)? = null
    ): ByteArray? {
        if (isCancelled?.invoke() == true) return null
        if (fileId <= 0 || offset < 0 || count !in 1..limitBytes) return null

        val flushedNow = HashSet<Int>()
        if (!flushUnconfirmedPurges(flushedNow)) return null

        var slot = slots[fileId]
        if (slot == null) {
            while (slots.size >= effectiveMaxActiveFiles) {
                val eldestId = slots.keys.first()
                if (!evictSlot(eldestId)) return null
            }
            val alreadyPurgedInFlush = fileId in flushedNow
            slot = FileSlot(needsPurge = !alreadyPurgedInFlush)
            slots[fileId] = slot
        }

        if (!slot.needsPurge) {
            backend.cached(fileId, offset, count)?.let {
                if (it.size.toLong() == count) {
                    maybeExtendPrefetch(fileId, slot, count, offset + count, fileSizeHint)
                    return it
                }
            }
        }

        var extraNeeded = if (!slot.needsPurge &&
            slot.coveredStart >= 0L &&
            offset >= slot.coveredStart &&
            offset <= slot.coveredEnd
        ) {
            maxOf(0L, (offset + count) - slot.coveredEnd)
        } else {
            count
        }

        if (!slot.needsPurge && totalReservedBytes() + extraNeeded > limitBytes && slots.size > 1) {
            if (slot.reservedBytes + extraNeeded <= limitBytes) {
                if (!evictIdleOthersUntil({ totalReservedBytes() + extraNeeded <= limitBytes }, keepFileId = fileId)) {
                    return null
                }
            }
        }

        val wasContinuousSteadyWindow = !slot.needsPurge &&
            slot.coveredStart >= 0L &&
            offset >= slot.coveredStart &&
            offset <= slot.coveredEnd &&
            slot.windowDeliveredBytes >= MIN_DELIVERED_BEFORE_FULL_AHEAD_BYTES

        if (slot.needsPurge || totalReservedBytes() + extraNeeded > limitBytes) {
            if (otherReservedBytes(fileId) + count > limitBytes) {
                if (!evictIdleOthersUntil({ otherReservedBytes(fileId) + count <= limitBytes }, keepFileId = fileId)) {
                    return null
                }
            }
            slot.needsPurge = true
            if (!backend.purge(fileId)) {
                unconfirmedPurgeIds.add(fileId)
                return null
            }
            unconfirmedPurgeIds.remove(fileId)
            slot.reservedBytes = 0L
            slot.coveredStart = -1L
            slot.coveredEnd = -1L
            slot.sequentialReadsInWindow = 0
            slot.windowDeliveredBytes = 0L
            slot.needsPurge = false
            extraNeeded = count
        }

        val prevReservedBytes = slot.reservedBytes
        val prevCoveredStart = slot.coveredStart
        val prevCoveredEnd = slot.coveredEnd
        val prevSeqReads = slot.sequentialReadsInWindow
        val prevDeliveredBytes = slot.windowDeliveredBytes

        val isRealStreamTier = limitBytes >= MIN_STREAM_READ_FOR_PREFETCH_BYTES
        val minStreamRead = if (!isRealStreamTier) 1L else MIN_STREAM_READ_FOR_PREFETCH_BYTES
        val isTinyDiscontinuousProbe = isRealStreamTier &&
            count < minStreamRead &&
            slot.coveredStart >= 0L &&
            (slot.coveredEnd - slot.coveredStart) >= minStreamRead &&
            (offset < slot.coveredStart || offset > slot.coveredEnd)

        // Reserve before the request: a failed/timed-out/cancelled download can still write bytes.
        slot.reservedBytes += extraNeeded
        if (!isTinyDiscontinuousProbe) {
            if (slot.coveredStart < 0L) {
                slot.coveredStart = offset
                slot.coveredEnd = offset + count
                if (wasContinuousSteadyWindow) {
                    slot.sequentialReadsInWindow = 1
                    slot.windowDeliveredBytes = MIN_DELIVERED_BEFORE_FULL_AHEAD_BYTES
                } else {
                    slot.sequentialReadsInWindow = 0
                    slot.windowDeliveredBytes = 0L
                }
            } else if (offset >= slot.coveredStart && offset <= slot.coveredEnd) {
                slot.coveredEnd = maxOf(slot.coveredEnd, offset + count)
            } else {
                slot.coveredStart = offset
                slot.coveredEnd = offset + count
                slot.sequentialReadsInWindow = 0
                slot.windowDeliveredBytes = 0L
            }
        }

        var totalAheadFromEnd = 0L
        var aheadGrantReserved = 0L
        if (readAheadBytes > 0L && count >= minStreamRead && !isTinyDiscontinuousProbe) {
            val targetAheadWindow = if (isRealStreamTier &&
                (slot.sequentialReadsInWindow == 0 || slot.windowDeliveredBytes < MIN_DELIVERED_BEFORE_FULL_AHEAD_BYTES)
            ) {
                minOf(readAheadBytes, INITIAL_STREAM_AHEAD_BYTES)
            } else {
                readAheadBytes
            }
            val alreadyAhead = (slot.coveredEnd - (offset + count)).coerceAtLeast(0L)
            val desiredExtra = (targetAheadWindow - alreadyAhead).coerceAtLeast(0L)
            val grant = computeAheadGrant(slot, desiredExtra, fileSizeHint)
            if (grant > 0L) {
                slot.reservedBytes += grant
                slot.coveredEnd += grant
                aheadGrantReserved = grant
            }
            totalAheadFromEnd = alreadyAhead + grant
        }

        val bytes = backend.downloadWithAhead(fileId, offset, count, totalAheadFromEnd, isCancelled)
        if (bytes == null || bytes.size.toLong() != count) {
            if (isCancelled?.invoke() == true) {
                // Caller-initiated seek/supersede: keep already-cached disk chunks warm while
                // reclaiming phantom ahead/cancelled reservations and rolling back unconfirmed coverage.
                slot.coveredStart = prevCoveredStart
                slot.coveredEnd = prevCoveredEnd
                slot.sequentialReadsInWindow = prevSeqReads
                slot.windowDeliveredBytes = prevDeliveredBytes
                val settledDiskBytes = backend.queryDownloadedBytes(fileId)
                if (settledDiskBytes >= 0L) {
                    if (otherReservedBytes(fileId) + settledDiskBytes > limitBytes && slots.size > 1 && settledDiskBytes <= limitBytes) {
                        evictIdleOthersUntil({ otherReservedBytes(fileId) + settledDiskBytes <= limitBytes }, keepFileId = fileId)
                    }
                    if (otherReservedBytes(fileId) + settledDiskBytes > limitBytes) {
                        slot.reservedBytes = settledDiskBytes
                        slot.needsPurge = true
                    } else {
                        slot.reservedBytes = settledDiskBytes
                    }
                } else {
                    slot.reservedBytes = (slot.reservedBytes - aheadGrantReserved).coerceAtLeast(prevReservedBytes)
                }
            } else {
                slot.needsPurge = true
            }
            return null
        }
        if (isRealStreamTier && count >= minStreamRead && !isTinyDiscontinuousProbe) {
            slot.sequentialReadsInWindow++
            slot.windowDeliveredBytes += count
        }
        return bytes
    }
}
