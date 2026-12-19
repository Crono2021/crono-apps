package com.cineflix.android

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class BoundedVideoCacheTest {
    private class FakeBackend : BoundedVideoCache.Backend {
        val disk = mutableMapOf<Int, MutableMap<Long, ByteArray>>()
        var peak = 0
        var downloads = 0
        var purges = 0
        var failPurge = false
        var failDownload = false
        override fun purge(fileId: Int): Boolean {
            purges++
            if (failPurge) return false
            disk.remove(fileId)
            return true
        }
        override fun cached(fileId: Int, offset: Long, count: Long) = disk[fileId]?.get(offset)
        override fun download(fileId: Int, offset: Long, count: Long): ByteArray? {
            downloads++
            val data = ByteArray(count.toInt()) { ((offset + it) % 251).toByte() }
            disk.getOrPut(fileId) { mutableMapOf() }[offset] = data
            peak = maxOf(peak, disk.values.sumOf { chunks -> chunks.values.sumOf { it.size } })
            return if (failDownload) null else data.copyOf()
        }
    }

    @Test fun longPlaybackIsBoundedAndReturnedBytesSurvivePurges() {
        val backend = FakeBackend()
        val cache = BoundedVideoCache(backend, 32)
        val first = cache.read(1, 0, 8)!!
        repeat(200) { assertNotNull(cache.read(1, (it + 1) * 8L, 8)) }
        assertTrue(backend.peak <= 32)
        assertArrayEquals(ByteArray(8) { it.toByte() }, first)
    }

    @Test fun multipartAndBackwardSeeksReleasePreviousFile() {
        val backend = FakeBackend()
        val cache = BoundedVideoCache(backend, 32)
        for (id in listOf(1, 2, 3, 1, 3, 2)) {
            assertNotNull(cache.read(id, 1_000_000, 16))
            assertEquals(setOf(id), backend.disk.keys)
        }
        assertTrue(backend.peak <= 32)
    }

    @Test fun purgeFailureBlocksDownloadUntilConfirmed() {
        val backend = FakeBackend()
        val cache = BoundedVideoCache(backend, 32)
        assertNotNull(cache.read(1, 0, 32))
        backend.failPurge = true
        assertNull(cache.read(1, 32, 8))
        assertNull(cache.read(2, 0, 8))
        assertEquals(1, backend.downloads)
        backend.failPurge = false
        assertNotNull(cache.read(2, 0, 8))
        assertEquals(setOf(2), backend.disk.keys)
    }

    @Test fun failedDownloadsArePurgedBeforeRetry() {
        val backend = FakeBackend()
        val cache = BoundedVideoCache(backend, 32)
        backend.failDownload = true
        assertNull(cache.read(1, 0, 8))
        val before = backend.purges
        backend.failDownload = false
        assertNotNull(cache.read(1, 0, 8))
        assertEquals(before + 1, backend.purges)
    }

    @Test fun cachedReadsDoNotTriggerAnotherDownload() {
        val backend = FakeBackend()
        val cache = BoundedVideoCache(backend, 32)
        repeat(3) { assertNotNull(cache.read(1, 0, 8)) }
        assertEquals(1, backend.downloads)
    }

    @Test fun releaseClearsWindowAndCanReplaySameFile() {
        val backend = FakeBackend()
        val cache = BoundedVideoCache(backend, 32)
        assertNotNull(cache.read(1, 0, 8))
        assertTrue(cache.release(1))
        assertTrue(backend.disk.isEmpty())
        assertNotNull(cache.read(1, 0, 8))
        assertEquals(2, backend.downloads)
    }

    @Test fun invalidArgumentsReturnNullWithoutCrashing() {
        val backend = FakeBackend()
        val cache = BoundedVideoCache(backend, 32)
        assertNull(cache.read(0, 0, 8))
        assertNull(cache.read(-1, 0, 8))
        assertNull(cache.read(1, -5, 8))
        assertNull(cache.read(1, 0, 0))
        assertNull(cache.read(1, 0, -8))
        assertNull(cache.read(1, 0, 64))
        assertEquals(0, backend.downloads)
    }

    @Test fun concurrentReadersCannotRacePurgeAndDownload() {
        val backend = FakeBackend()
        val cache = BoundedVideoCache(backend, 32)
        val workers = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 80).map { i -> workers.submit<Boolean> {
                val offset = i * 8L
                val result = cache.read(i % 3 + 1, offset, 8)
                result != null && result.contentEquals(ByteArray(8) { ((offset + it) % 251).toByte() })
            } }
            futures.forEach { assertTrue(it.get(5, TimeUnit.SECONDS)) }
            assertTrue(backend.peak <= 32)
        } finally { workers.shutdownNow() }
    }

    @Test fun releaseAllClearsActiveFileAndSurvivesPurgeRetry() {
        val backend = FakeBackend()
        val cache = BoundedVideoCache(backend, 32)
        assertTrue(cache.releaseAll()) // no-op when empty
        assertNotNull(cache.read(7, 0, 16))
        backend.failPurge = true
        assertFalse(cache.releaseAll())
        assertEquals(setOf(7), backend.disk.keys)
        backend.failPurge = false
        assertTrue(cache.releaseAll())
        assertTrue(backend.disk.isEmpty())
    }

    @Test fun windowEvictionDoesNotQueryCachedImmediatelyAfterConfirmedPurge() {
        var cachedLookups = 0
        val base = FakeBackend()
        val countingBackend = object : BoundedVideoCache.Backend {
            override fun purge(fileId: Int) = base.purge(fileId)
            override fun cached(fileId: Int, offset: Long, count: Long): ByteArray? {
                cachedLookups++
                return base.cached(fileId, offset, count)
            }
            override fun download(fileId: Int, offset: Long, count: Long) = base.download(fileId, offset, count)
        }
        val cache = BoundedVideoCache(countingBackend, 16)
        assertNotNull(cache.read(1, 0, 8))   // initial needsPurge=true -> purges & downloads directly (0 cached() calls)
        assertEquals(0, cachedLookups)
        assertNotNull(cache.read(1, 8, 8))   // in-window miss -> exactly 1 cached() check before download
        assertEquals(1, cachedLookups)
        assertNotNull(cache.read(1, 8, 8))   // in-window hit -> 1 cached() check returns immediately
        assertEquals(2, cachedLookups)
        assertNotNull(cache.read(1, 16, 8))  // window full -> 1 pre-purge cached() check, 0 post-purge cached() checks
        assertEquals(3, cachedLookups)
    }

    @Test fun twoSlotMultipartMode_keepsFirstAndLastPartSimultaneouslyWithoutThrashing() {
        val backend = FakeBackend()
        val cache = BoundedVideoCache(backend, limitBytes = 64, maxActiveFiles = 2)

        // Simulate 13-part 43GB MKV startup: Part 1 header + Part 13 <Cues> probe interleave 6 times
        assertNotNull(cache.read(1, 0, 8))          // initial purge(1) + download
        assertNotNull(cache.read(13, 3_000_000, 8)) // initial purge(13) + download (Part 1 stays warm!)
        val purgesAfterWarmup = backend.purges
        assertEquals(2, purgesAfterWarmup)

        repeat(4) {
            assertNotNull(cache.read(1, 0, 8))          // 0ms cached hit on Part 1
            assertNotNull(cache.read(13, 3_000_000, 8)) // 0ms cached hit on Part 13
        }
        assertEquals("Multipart Part 1 & Part 13 must not evict each other", purgesAfterWarmup, backend.purges)
        assertEquals(2, backend.downloads)
        assertEquals(setOf(1, 13), backend.disk.keys)

        // Touch Part 1 so Part 13 becomes LRU, then transition to Part 2 -> Part 13 evicted, Part 1 kept
        assertNotNull(cache.read(1, 8, 8))
        assertNotNull(cache.read(2, 0, 8))
        assertEquals(setOf(1, 2), backend.disk.keys)
        assertTrue(backend.peak <= 64)
    }

    @Test fun twoSlotMode_evictsIdleProbeSlotBeforePurgingActiveStreamSlot() {
        val backend = FakeBackend()
        val cache = BoundedVideoCache(backend, limitBytes = 32, maxActiveFiles = 2)

        assertNotNull(cache.read(13, 900_000, 8)) // idle probe slot uses 8 bytes
        assertNotNull(cache.read(1, 0, 8))        // active stream uses 8 bytes (total = 16)
        assertNotNull(cache.read(1, 8, 8))        // active stream uses 16 bytes (total = 24)
        assertNotNull(cache.read(1, 16, 8))       // active stream uses 24 bytes (total = 32)
        val purgesBefore = backend.purges

        // Next 8-byte read on Part 1 needs 8 bytes: must evict idle Part 13 instead of purging active Part 1!
        assertNotNull(cache.read(1, 24, 8))
        assertEquals(purgesBefore + 1, backend.purges)
        assertEquals(setOf(1), backend.disk.keys)
        // Part 1's earlier chunks [0..24) must STILL be cached because Part 1 was NOT purged!
        val downloadsBefore = backend.downloads
        assertNotNull(cache.read(1, 0, 8))
        assertEquals(downloadsBefore, backend.downloads)
        assertTrue(backend.peak <= 32)
    }

    @Test fun slidingReadAhead_staysWithinLimitAndClampsToFileSizeHint() {
        var lastAheadPassed = -1L
        val prefetches = mutableListOf<Pair<Long, Long>>()
        val disk = mutableMapOf<Int, ByteArray>()
        var peakDisk = 0

        val aheadBackend = object : BoundedVideoCache.Backend {
            override fun purge(fileId: Int): Boolean {
                disk.remove(fileId)
                return true
            }
            override fun cached(fileId: Int, offset: Long, count: Long): ByteArray? {
                val buf = disk[fileId] ?: return null
                val end = (offset + count).toInt()
                if (offset < 0 || end > buf.size) return null
                return buf.copyOfRange(offset.toInt(), end)
            }
            override fun download(fileId: Int, offset: Long, count: Long): ByteArray? = null
            override fun downloadWithAhead(
                fileId: Int,
                offset: Long,
                count: Long,
                aheadBytes: Long,
                isCancelled: (() -> Boolean)?
            ): ByteArray? {
                lastAheadPassed = aheadBytes
                val totalToMaterialize = (offset + count + aheadBytes).toInt()
                val prev = disk[fileId]
                val grown = ByteArray(maxOf(prev?.size ?: 0, totalToMaterialize)) { (it % 251).toByte() }
                disk[fileId] = grown
                peakDisk = maxOf(peakDisk, disk.values.sumOf { it.size })
                return grown.copyOfRange(offset.toInt(), (offset + count).toInt())
            }
            override fun prefetchAhead(fileId: Int, offset: Long, count: Long) {
                prefetches.add(offset to count)
                val totalToMaterialize = (offset + count).toInt()
                val prev = disk[fileId]
                val grown = ByteArray(maxOf(prev?.size ?: 0, totalToMaterialize)) { (it % 251).toByte() }
                disk[fileId] = grown
                peakDisk = maxOf(peakDisk, disk.values.sumOf { it.size })
            }
        }

        // File is 50 bytes, cache limit is 64 bytes, readAhead is 24 bytes
        val cache = BoundedVideoCache(aheadBackend, limitBytes = 64, maxActiveFiles = 2, readAheadBytes = 24)
        assertNotNull(cache.read(1, 0, 8, fileSizeHint = 50L))
        assertEquals(24L, lastAheadPassed) // [0..8) + 24 ahead = [0..32)

        // Cached hit at [8..16) -> alreadyAhead = 16 > 12, no prefetch extension needed yet
        assertNotNull(cache.read(1, 8, 8, fileSizeHint = 50L))
        assertTrue(prefetches.isEmpty())

        // Cached hit at [16..24) -> alreadyAhead = 8 <= 12 -> extends ahead up to 48 (or clamped to 50 EOF!)
        assertNotNull(cache.read(1, 16, 8, fileSizeHint = 50L))
        assertEquals(1, prefetches.size)
        val (pfOff, pfCnt) = prefetches.single()
        assertEquals(24L, pfOff)
        assertEquals(24L, pfCnt) // [24..48) <= 50L EOF

        // Cached hit at [24..32) -> alreadyAhead = 48 - 32 = 16 > 12, still cushioned without extra IPC
        assertNotNull(cache.read(1, 24, 8, fileSizeHint = 50L))
        assertEquals(1, prefetches.size)

        // Cached hit at [32..40) -> alreadyAhead = 48 - 40 = 8 <= 12 -> remaining to 50 EOF is 2 bytes -> clamps strictly to 50 EOF!
        assertNotNull(cache.read(1, 32, 8, fileSizeHint = 50L))
        assertEquals(2, prefetches.size)
        assertEquals(40L to 10L, prefetches.last()) // 40 + 10 == 50 exact EOF, never > 50!
        assertTrue("Disk peak ($peakDisk) must neither exceed 50 EOF nor 64 limit", peakDisk <= 50)
    }

    @Test fun twoSlotPurgeFailure_blocksAllSlotsUntilConfirmed() {
        val backend = FakeBackend()
        val cache = BoundedVideoCache(backend, limitBytes = 32, maxActiveFiles = 2)
        assertNotNull(cache.read(1, 0, 32))
        backend.failPurge = true
        assertNull(cache.read(1, 32, 8)) // purge(1) fails -> unconfirmed
        assertNull(cache.read(2, 0, 8))  // even though slot #2 is free, unconfirmed purge on 1 MUST block!
        assertEquals(1, backend.downloads)
        backend.failPurge = false
        assertNotNull(cache.read(2, 0, 8))
        assertEquals(setOf(2), backend.disk.keys)
    }

    @Test fun cancelledDownload_preservesWarmCacheForRewindAndForwardSeekWhileRespectingLimit() {
        var cancelDuringDownload = false
        val base = FakeBackend()
        val cancellableBackend = object : BoundedVideoCache.Backend {
            override fun purge(fileId: Int) = base.purge(fileId)
            override fun cached(fileId: Int, offset: Long, count: Long) = base.cached(fileId, offset, count)
            override fun download(fileId: Int, offset: Long, count: Long) = base.download(fileId, offset, count)
            override fun downloadWithAhead(
                fileId: Int,
                offset: Long,
                count: Long,
                aheadBytes: Long,
                isCancelled: (() -> Boolean)?
            ): ByteArray? {
                if (cancelDuringDownload) {
                    cancelDuringDownload = false
                    // Simulate TDLib writing partial bytes before CancelDownloadFile takes effect
                    base.disk.getOrPut(fileId) { mutableMapOf() }[offset] = ByteArray(count.toInt())
                    base.peak = maxOf(base.peak, base.disk.values.sumOf { m -> m.values.sumOf { it.size } })
                    return null
                }
                return base.download(fileId, offset, count)
            }
        }

        val cache = BoundedVideoCache(cancellableBackend, limitBytes = 64, maxActiveFiles = 2)
        assertNotNull(cache.read(1, 0, 8))
        assertNotNull(cache.read(1, 8, 8))
        val purgesBeforeSeek = base.purges
        val downloadsBeforeSeek = base.downloads

        // Simulate in-flight read at [16..24) superseded by a user seek (isCancelled flips true during download)
        var superseded = false
        cancelDuringDownload = true
        val cancelledResult = cache.read(1, 16, 8, fileSizeHint = 200L, isCancelled = {
            val res = superseded
            superseded = true // false at entry guard, true when checked after cancelled download
            res
        })
        assertNull(cancelledResult)

        // 1. Rewind to [8..16) MUST hit warm disk cache in 0ms without wiping Part 1!
        assertNotNull(cache.read(1, 8, 8))
        assertEquals("Cancelled seek must NOT wipe warm cache", purgesBeforeSeek, base.purges)
        assertEquals("Rewind into warm cache must NOT re-download", downloadsBeforeSeek, base.downloads)

        // 2. Short forward seek to [32..40) still fits inside 64B budget -> no purge needed!
        assertNotNull(cache.read(1, 32, 8))
        assertEquals(purgesBeforeSeek, base.purges)
        assertTrue("Actual disk bytes must never exceed limitBytes", base.peak <= 64)
    }

    @Test fun computeDynamicCacheBudget_scalesAcrossAllDiskTiersAndUpdatesLiveSlots() {
        val mb = 1024L * 1024L
        assertEquals(48L * mb to 8L * mb, BoundedVideoCache.computeDynamicCacheBudget(350L * mb))
        assertEquals(96L * mb to 16L * mb, BoundedVideoCache.computeDynamicCacheBudget(1_200L * mb))
        assertEquals(256L * mb to 24L * mb, BoundedVideoCache.computeDynamicCacheBudget(4_000L * mb))
        assertEquals(512L * mb to 32L * mb, BoundedVideoCache.computeDynamicCacheBudget(10_000L * mb))
        assertEquals(1_024L * mb to 32L * mb, BoundedVideoCache.computeDynamicCacheBudget(20_000L * mb))
        assertEquals(1_536L * mb to 32L * mb, BoundedVideoCache.computeDynamicCacheBudget(45_000L * mb))

        val backend = FakeBackend()
        val cache = BoundedVideoCache(backend, limitBytes = 64, maxActiveFiles = 2, readAheadBytes = 0)
        assertNotNull(cache.read(13, 0, 16)) // older LRU slot (16B)
        assertNotNull(cache.read(1, 0, 24))  // newer active slot (24B, total = 40B)
        assertEquals(40L, cache.getTotalReservedBytes())

        // Dynamically shrink budget to 32B -> must immediately evict idle slot #13 while keeping active slot #1!
        cache.updateLimits(newLimitBytes = 32, newReadAheadBytes = 8)
        assertEquals(32L, cache.getLimitBytes())
        assertEquals(8L, cache.getReadAheadBytes())
        assertEquals(setOf(1), backend.disk.keys)
        assertEquals(24L, cache.getTotalReservedBytes())
    }

    @Test fun firstStreamReadUsesLightweight2MbBurstThenRampsToFullReadAheadWith75PercentWatermark() {
        val mb = 1024 * 1024
        val mbL = mb.toLong()
        val aheadGrants = mutableListOf<Long>()
        val prefetches = mutableListOf<Pair<Long, Long>>()
        val coveredByFile = mutableMapOf<Int, Long>()

        val rampBackend = object : BoundedVideoCache.Backend {
            override fun purge(fileId: Int): Boolean {
                coveredByFile.remove(fileId)
                return true
            }
            override fun cached(fileId: Int, offset: Long, count: Long): ByteArray? {
                val end = coveredByFile[fileId] ?: return null
                return if (offset >= 0L && offset + count <= end) ByteArray(count.toInt()) { 0x2A } else null
            }
            override fun download(fileId: Int, offset: Long, count: Long): ByteArray? = null
            override fun downloadWithAhead(
                fileId: Int,
                offset: Long,
                count: Long,
                aheadBytes: Long,
                isCancelled: (() -> Boolean)?
            ): ByteArray? {
                aheadGrants.add(aheadBytes)
                coveredByFile[fileId] = maxOf(coveredByFile[fileId] ?: 0L, offset + count + aheadBytes)
                return ByteArray(count.toInt()) { 0x2A }
            }
            override fun prefetchAhead(fileId: Int, offset: Long, count: Long) {
                prefetches.add(offset to count)
                coveredByFile[fileId] = maxOf(coveredByFile[fileId] ?: 0L, offset + count)
            }
        }

        val cache = BoundedVideoCache(rampBackend, limitBytes = 256L * mbL, maxActiveFiles = 2, readAheadBytes = 24L * mbL)
        val totalSize = 400L * mbL

        // 1st sequential read after open (1 MB at 0): must cap initial ahead at ~2 MB for <1.5s first frame!
        assertNotNull(cache.read(1, 0L, 1L * mbL, fileSizeHint = totalSize))
        assertEquals(1, aheadGrants.size)
        assertEquals("First read after open must use lightweight 2 MB burst, not 24 MB", 2L * mbL, aheadGrants[0])

        // 2nd sequential block [1..2 MB) hits the warm [0..3 MB) cache in 0ms AND opens the full 24 MB read-ahead!
        assertNotNull(cache.read(1, 1L * mbL, 1L * mbL, fileSizeHint = totalSize))
        assertEquals("Second sequential block must return from cache without blocking download", 1, aheadGrants.size)
        assertEquals("Second sequential block must trigger full 24 MB background prefetch", 1, prefetches.size)
        assertEquals(2L * mbL to 24L * mbL, prefetches[0])
        // Covered window is now [0..26 MB) (24 MB ahead of 2 MB).

        // Read at [6..7 MB) -> alreadyAhead = 19 MB > 18 MB (75% of 24 MB), no extension yet
        assertNotNull(cache.read(1, 6L * mbL, 1L * mbL, fileSizeHint = totalSize))
        assertEquals(1, prefetches.size)

        // Read at [8..9 MB) -> alreadyAhead = 17 MB <= 18 MB (75% watermark) -> extends ahead back up to 24 MB!
        assertNotNull(cache.read(1, 8L * mbL, 1L * mbL, fileSizeHint = totalSize))
        assertEquals(2, prefetches.size)
        assertEquals(9L * mbL to 24L * mbL, prefetches[1])
    }

    @Test fun tinyDiscontinuousProbeDoesNotClobberCoveredWindowAndCancelledReadReclaimsPhantomReservation() {
        val kb = 1024L
        val mb = 1024L * 1024L
        var downloadsCount = 0
        var cancelNextDiscontinuousSeek = false
        var simulatedDiskBytesOnCancel = 0L
        val rangesOnDisk = mutableListOf<LongRange>()

        val probeSafeBackend = object : BoundedVideoCache.Backend {
            override fun purge(fileId: Int): Boolean {
                rangesOnDisk.clear()
                return true
            }
            override fun cached(fileId: Int, offset: Long, count: Long): ByteArray? {
                val endExcl = offset + count - 1L
                val hit = rangesOnDisk.any { offset >= it.first && endExcl <= it.last }
                return if (hit) ByteArray(count.toInt()) { 0x11 } else null
            }
            override fun download(fileId: Int, offset: Long, count: Long): ByteArray? = null
            override fun downloadWithAhead(
                fileId: Int,
                offset: Long,
                count: Long,
                aheadBytes: Long,
                isCancelled: (() -> Boolean)?
            ): ByteArray? {
                if (cancelNextDiscontinuousSeek) {
                    cancelNextDiscontinuousSeek = false
                    return null
                }
                downloadsCount++
                rangesOnDisk.add(offset until (offset + count + aheadBytes))
                return ByteArray(count.toInt()) { 0x11 }
            }
            override fun queryDownloadedBytes(fileId: Int): Long = simulatedDiskBytesOnCancel
        }

        val cache = BoundedVideoCache(probeSafeBackend, limitBytes = 96L * mb, maxActiveFiles = 2, readAheadBytes = 16L * mb)
        val fileSize = 500L * mb

        // 1. Warm sequential window [0..3 MB)
        assertNotNull(cache.read(1, 0L, 1L * mb, fileSizeHint = fileSize))
        assertEquals(1, downloadsCount)

        // 2. Tiny 64 KB metadata/subtitle probe at 420 MB (< 512 KB) MUST NOT clobber [0..3 MB) coveredStart..coveredEnd!
        assertNotNull(cache.read(1, 420L * mb, 64L * kb, fileSizeHint = fileSize))
        assertEquals(2, downloadsCount)

        // Next sequential read at [1..2 MB) MUST still hit warm [0..3 MB) window with 0 extra downloads!
        assertNotNull(cache.read(1, 1L * mb, 1L * mb, fileSizeHint = fileSize))
        assertEquals("Tiny <512 KB probe must not clobber sequential window", 2, downloadsCount)

        // 3. Discontinuous seek at 200 MB gets cancelled mid-flight; TDLib actually has only 3.1 MB on disk
        simulatedDiskBytesOnCancel = 3L * mb + 64L * kb
        cancelNextDiscontinuousSeek = true
        var cancelFlag = false
        val seekRes = cache.read(1, 200L * mb, 2L * mb, fileSizeHint = fileSize, isCancelled = {
            val prev = cancelFlag
            cancelFlag = true
            prev
        })
        assertNull(seekRes)
        assertEquals(
            "Cancelled read must reconcile phantom reservedBytes against actual TDLib downloadedSize",
            simulatedDiskBytesOnCancel,
            cache.getReservedBytesForFile(1)
        )
    }

    @Test fun slowNetwork512KbHeaderAndFirstVideoChunkStayIn2MbStartupBurstBeforeOpening32MbReadAhead() {
        val kb = 1024L
        val mb = 1024L * 1024L
        val aheadRequests = mutableListOf<Long>()
        val downloadedPrefixByFile = mutableMapOf<Int, Long>()

        // Simulates a real 9–11 Mbps connection where downloadWithAhead returns as soon as [offset, offset+count)
        // arrives, while aheadBytes is STILL in flight (so an immediate next read misses cached()!).
        val slowNetworkBackend = object : BoundedVideoCache.Backend {
            override fun purge(fileId: Int): Boolean {
                downloadedPrefixByFile.remove(fileId)
                return true
            }
            override fun cached(fileId: Int, offset: Long, count: Long): ByteArray? {
                val end = downloadedPrefixByFile[fileId] ?: return null
                return if (offset >= 0L && offset + count <= end) ByteArray(count.toInt()) { 0x3C } else null
            }
            override fun download(fileId: Int, offset: Long, count: Long): ByteArray? = null
            override fun downloadWithAhead(
                fileId: Int,
                offset: Long,
                count: Long,
                aheadBytes: Long,
                isCancelled: (() -> Boolean)?
            ): ByteArray? {
                aheadRequests.add(aheadBytes)
                // Only [0 .. offset + count) has arrived when TDLib unblocks the caller; aheadBytes is still in flight
                downloadedPrefixByFile[fileId] = maxOf(downloadedPrefixByFile[fileId] ?: 0L, offset + count)
                return ByteArray(count.toInt()) { 0x3C }
            }
        }

        val cache = BoundedVideoCache(
            backend = slowNetworkBackend,
            limitBytes = 512L * mb,
            maxActiveFiles = 2,
            readAheadBytes = 32L * mb
        )
        val totalSize = 800L * mb

        // 1. LocalStreamServer.inspectInitialDurationMs() reads 512 KB header [0..512 KB) -> 2 MB startup ahead
        assertNotNull(cache.read(1, 0L, 512L * kb, fileSizeHint = totalSize))
        assertEquals(2L * mb, aheadRequests[0])

        // 2. LocalStreamServer Step 3 immediately requests [512 KB..1.5 MB) (1 MB) which misses cached() on 10 Mbps:
        //    Because only 512 KB (< 1 MB) was delivered so far, it MUST stay within the ~2 MB startup cap
        //    instead of blowing open 32 MB parallel MTProto connections before the first video GOP arrives!
        assertNotNull(cache.read(1, 512L * kb, 1L * mb, fileSizeHint = totalSize))
        assertTrue(
            "Second uncached read after 512 KB header must stay <= 2 MB ahead (got ${aheadRequests[1]} B), not 32 MB!",
            aheadRequests[1] <= 2L * mb
        )

        // 3. Now 1.5 MB (>= 1 MB) has been delivered (first frame rendered!): next block [1.5 MB..3.5 MB) opens full 32 MB read-ahead
        assertNotNull(cache.read(1, 512L * kb + 1L * mb, 2L * mb, fileSizeHint = totalSize))
        assertEquals(32L * mb, aheadRequests[2])
    }

    @Test fun cancelledReadInTwoSlotMode_neverExceedsTotalLimitBytesAcrossSlots() {
        val mb = 1024L * 1024L
        var cancelReadOnSlot1 = false
        var settledBytesSlot1 = 0L
        val evictedIds = mutableListOf<Int>()

        val backend = object : BoundedVideoCache.Backend {
            override fun purge(fileId: Int): Boolean {
                evictedIds.add(fileId)
                return true
            }
            override fun cached(fileId: Int, offset: Long, count: Long): ByteArray? = null
            override fun download(fileId: Int, offset: Long, count: Long): ByteArray? = ByteArray(count.toInt())
            override fun downloadWithAhead(
                fileId: Int,
                offset: Long,
                count: Long,
                aheadBytes: Long,
                isCancelled: (() -> Boolean)?
            ): ByteArray? {
                if (fileId == 1 && cancelReadOnSlot1) {
                    cancelReadOnSlot1 = false
                    return null
                }
                return ByteArray(count.toInt())
            }
            override fun queryDownloadedBytes(fileId: Int): Long = if (fileId == 1) settledBytesSlot1 else -1L
        }

        val cache = BoundedVideoCache(backend, limitBytes = 96L * mb, maxActiveFiles = 2, readAheadBytes = 16L * mb)
        // Slot #13 holds 20 MB
        assertNotNull(cache.read(13, 0L, 4L * mb, fileSizeHint = 4L * mb))
        // Slot #1 warms [0..2 MB)
        assertNotNull(cache.read(1, 0L, 2L * mb, fileSizeHint = 500L * mb))

        // Cancelled seek on Slot #1 reports 94 MB settled on disk (<= 96 MB individually, > 96 MB combined with Slot #13)
        settledBytesSlot1 = 94L * mb
        cancelReadOnSlot1 = true
        var cancelled = false
        assertNull(
            cache.read(1, 100L * mb, 2L * mb, fileSizeHint = 500L * mb, isCancelled = {
                val prev = cancelled
                cancelled = true
                prev
            })
        )
        assertTrue(
            "Total reserved bytes (${cache.getTotalReservedBytes()}) across all slots must never exceed 96 MB limit",
            cache.getTotalReservedBytes() <= 96L * mb
        )
        assertTrue("Idle LRU slot #13 must be evicted to keep combined quota <= limitBytes", evictedIds.contains(13))
    }

    @Test fun lowDiskTiers_100Mb_sub50Mb_and_250To600Mb_scaleProportionallyWithSafeTdlibMargins() {
        val kb = 1024L
        val mb = 1024L * 1024L
        val chunk128k = 131_072L

        // 1. 100 MB free (50–250 MB tier): <= 20% window (16–20 MB), 2–4 MB 128 KB-aligned read-ahead, safe TDLib caps
        val usable100 = 100L * mb
        val (limit100, ahead100) = BoundedVideoCache.computeDynamicCacheBudget(usable100)
        assertTrue("100 MB free limit ($limit100) must be in 16..20 MB", limit100 in (16L * mb)..(20L * mb))
        assertTrue("100 MB free limit must never exceed 20% of usableSpace", limit100 <= usable100 / 5L)
        assertEquals("100 MB free limit must be 128 KB aligned", 0L, limit100 % chunk128k)
        assertTrue("100 MB free read-ahead ($ahead100) must be in 2..4 MB", ahead100 in (2L * mb)..(4L * mb))
        assertEquals("100 MB free read-ahead must be 128 KB aligned", 0L, ahead100 % chunk128k)

        val tdlibActive100 = BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(usable100, limit100, hasActiveStream = true)
        val tdlibIdle100 = BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(usable100, limit100, hasActiveStream = false)
        assertTrue("Active TDLib cap at 100 MB ($tdlibActive100) must cover limit and stay <= 25% of disk", tdlibActive100 in limit100..(usable100 / 4L))
        assertTrue("Idle TDLib cap at 100 MB ($tdlibIdle100) must stay <= 10% of disk", tdlibIdle100 in chunk128k..(usable100 / 10L))

        // Decimal 100 MB (100,000,000 bytes) also stays <= 20% and 128 KB aligned
        val (limitDec100, aheadDec100) = BoundedVideoCache.computeDynamicCacheBudget(100_000_000L)
        assertTrue(limitDec100 <= 100_000_000L / 5L)
        assertEquals(0L, limitDec100 % chunk128k)
        assertEquals(0L, aheadDec100 % chunk128k)

        // All 50..249 MB points never exceed 20% of usableSpace
        for (freeMb in listOf(50L, 60L, 80L, 120L, 180L, 240L, 249L)) {
            val usable = freeMb * mb
            val (lim, ahd) = BoundedVideoCache.computeDynamicCacheBudget(usable)
            assertTrue("At ${freeMb}MB free, limit ($lim) must be <= 20% of usableSpace", lim <= usable / 5L)
            assertEquals(0L, lim % chunk128k)
            assertEquals(0L, ahd % chunk128k)
        }

        // 2. < 50 MB free: holds safe floor without EVER exceeding usableSpace / 4 (for usable >= 512 KB)
        for (usable in listOf(48L * mb, 40L * mb, 32L * mb, 20L * mb, 12L * mb, 8L * mb, 2L * mb, 512L * kb)) {
            val (lim, ahd) = BoundedVideoCache.computeDynamicCacheBudget(usable)
            assertTrue("At usable=$usable B, limit ($lim) must be <= usable / 4 (${usable / 4L})", lim <= usable / 4L)
            assertTrue("Limit must be at least 1 TDLib chunk (128 KB)", lim >= chunk128k)
            assertEquals(0L, lim % chunk128k)
            assertEquals(0L, ahd % chunk128k)

            val tdActive = BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(usable, lim, hasActiveStream = true)
            val tdIdle = BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(usable, lim, hasActiveStream = false)
            assertTrue("Active TDLib cap ($tdActive) must be >= limit ($lim) and <= 1/3 of usable ($usable)", tdActive >= lim && tdActive <= usable / 3L)
            assertTrue("Idle TDLib cap ($tdIdle) must be <= limit ($lim)", tdIdle in chunk128k..lim)
        }
        // Safe 8 MB floor holds at 32–40 MB where 8 MB <= usable / 4, then steps down at 20 MB -> 5 MB
        assertEquals(8L * mb, BoundedVideoCache.computeDynamicCacheBudget(40L * mb).first)
        assertEquals(8L * mb, BoundedVideoCache.computeDynamicCacheBudget(32L * mb).first)
        assertEquals(5L * mb, BoundedVideoCache.computeDynamicCacheBudget(20L * mb).first)

        // Even if computeDynamicTdlibMaxFilesBytes is passed a stale larger cacheLimitBytes on <250 MB,
        // it clamps strictly to the safe usableSpace ceiling instead of returning 60 MB on a 40 MB disk!
        assertEquals(
            10L * mb,
            BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(40L * mb, cacheLimitBytes = 48L * mb, hasActiveStream = true)
        )
        assertEquals(
            4L * mb,
            BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(40L * mb, cacheLimitBytes = 48L * mb, hasActiveStream = false)
        )
        assertEquals(
            25L * mb,
            BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(100L * mb, cacheLimitBytes = 96L * mb, hasActiveStream = true)
        )

        // Zero / negative / extreme Long boundaries never crash or overflow
        assertEquals(chunk128k to 0L, BoundedVideoCache.computeDynamicCacheBudget(0L))
        assertEquals(chunk128k to 0L, BoundedVideoCache.computeDynamicCacheBudget(-1L))
        assertEquals(chunk128k to 0L, BoundedVideoCache.computeDynamicCacheBudget(Long.MIN_VALUE))
        assertEquals(1_536L * mb to 32L * mb, BoundedVideoCache.computeDynamicCacheBudget(Long.MAX_VALUE))

        // 3. 250–600 MB tier remains 48 MB / 8 MB (and TDLib 80 MB active / 32 MB idle)
        assertEquals(48L * mb to 8L * mb, BoundedVideoCache.computeDynamicCacheBudget(250L * mb))
        assertEquals(48L * mb to 8L * mb, BoundedVideoCache.computeDynamicCacheBudget(350L * mb))
        assertEquals(48L * mb to 8L * mb, BoundedVideoCache.computeDynamicCacheBudget(599L * mb))
        assertEquals(96L * mb to 16L * mb, BoundedVideoCache.computeDynamicCacheBudget(600L * mb))
        assertEquals(80L * mb, BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(250L * mb, 48L * mb, hasActiveStream = true))
        assertEquals(32L * mb, BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(250L * mb, 48L * mb, hasActiveStream = false))

        // 4. Full-spectrum monotonicity across all tiers
        val samplePoints = listOf(
            -1024L, 0L, 256L * kb, 512L * kb, 1L * mb, 4L * mb, 8L * mb, 12L * mb, 16L * mb,
            24L * mb, 32L * mb, 36L * mb, 40L * mb, 49L * mb, 50L * mb, 75L * mb, 100L * mb,
            150L * mb, 200L * mb, 240L * mb, 249L * mb, 250L * mb, 400L * mb, 599L * mb,
            600L * mb, 2_048L * mb, 6_144L * mb, 15_360L * mb, 30_720L * mb, Long.MAX_VALUE
        )
        var prevLim = 0L
        var prevAhd = 0L
        var prevActive = 0L
        var prevIdle = 0L
        for (u in samplePoints) {
            val (lim, ahd) = BoundedVideoCache.computeDynamicCacheBudget(u)
            val act = BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(u, lim, hasActiveStream = true)
            val idl = BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(u, lim, hasActiveStream = false)
            assertTrue("Limit must be monotonic at u=$u ($lim < $prevLim)", lim >= prevLim)
            assertTrue("Read-ahead must be monotonic at u=$u ($ahd < $prevAhd)", ahd >= prevAhd)
            assertTrue("Active TDLib cap must be monotonic at u=$u ($act < $prevActive)", act >= prevActive)
            assertTrue("Idle TDLib cap must be monotonic at u=$u ($idl < $prevIdle)", idl >= prevIdle)
            prevLim = lim
            prevAhd = ahd
            prevActive = act
            prevIdle = idl
        }
    }

    @Test fun streamingSimulationOn100MbAndSub50MbTvs_staysStrictlyBoundedAndHitsSlidingReadAhead() {
        val kb = 1024L
        val mb = 1024L * 1024L

        fun runLowDiskStreamSimulation(usableBytes: Long, movieBytes: Long): Pair<Long, Int> {
            val (limitBytes, aheadBytes) = BoundedVideoCache.computeDynamicCacheBudget(usableBytes)
            val diskRanges = mutableMapOf<Int, Pair<Long, Long>>()
            var peakAllocated = 0L
            var blockingDownloads = 0

            val backend = object : BoundedVideoCache.Backend {
                override fun purge(fileId: Int): Boolean {
                    diskRanges.remove(fileId)
                    return true
                }
                override fun cached(fileId: Int, offset: Long, count: Long): ByteArray? {
                    val (start, end) = diskRanges[fileId] ?: return null
                    return if (offset >= start && offset + count <= end) ByteArray(count.toInt()) { 0x55 } else null
                }
                override fun download(fileId: Int, offset: Long, count: Long): ByteArray? = null
                override fun downloadWithAhead(
                    fileId: Int,
                    offset: Long,
                    count: Long,
                    aheadBytesGrant: Long,
                    isCancelled: (() -> Boolean)?
                ): ByteArray? {
                    blockingDownloads++
                    val cur = diskRanges[fileId]
                    val newStart = if (cur == null) offset else minOf(cur.first, offset)
                    val newEnd = maxOf(cur?.second ?: 0L, offset + count + aheadBytesGrant)
                    diskRanges[fileId] = newStart to newEnd
                    peakAllocated = maxOf(peakAllocated, diskRanges.values.sumOf { it.second - it.first })
                    return ByteArray(count.toInt()) { 0x55 }
                }
                override fun prefetchAhead(fileId: Int, offset: Long, count: Long) {
                    val cur = diskRanges[fileId]
                    val newStart = cur?.first ?: offset
                    val newEnd = maxOf(cur?.second ?: 0L, offset + count)
                    diskRanges[fileId] = newStart to newEnd
                    peakAllocated = maxOf(peakAllocated, diskRanges.values.sumOf { it.second - it.first })
                }
            }

            val cache = BoundedVideoCache(backend, limitBytes = limitBytes, maxActiveFiles = 2, readAheadBytes = aheadBytes)
            var pos = 0L
            // Initial 512 KB header frame
            val firstChunk = minOf(512L * kb, limitBytes)
            assertNotNull(cache.read(1, pos, firstChunk, fileSizeHint = movieBytes))
            pos += firstChunk

            var step = 0
            while (pos < movieBytes) {
                val chunk = com.cineflix.android.ui.player.LocalStreamServer.computePrefetchChunkTarget(
                    isRemoteCastRoute = false,
                    prefetchStep = step,
                    remainingBytes = movieBytes - pos,
                    cacheReadAheadBytes = aheadBytes,
                    cacheLimitBytes = limitBytes
                )
                assertTrue("Chunk ($chunk) must fit within limitBytes ($limitBytes)", chunk in 1L..limitBytes)
                assertNotNull("Read at pos=$pos count=$chunk failed on usable=$usableBytes", cache.read(1, pos, chunk, fileSizeHint = movieBytes))
                pos += chunk
                step++
            }
            return peakAllocated to blockingDownloads
        }

        // 100 MB free TV streaming a 64 MB episode: peak disk never exceeds 20 MB (<=20% of 100 MB),
        // and continuous rollover preserves full 3.25 MB steady read-ahead (only 1 blocking download per 20 MB window = 4 total)!
        val (limit100, _) = BoundedVideoCache.computeDynamicCacheBudget(100L * mb)
        val (peak100, blocking100) = runLowDiskStreamSimulation(usableBytes = 100L * mb, movieBytes = 64L * mb)
        assertTrue("Peak disk ($peak100) on 100 MB TV must never exceed $limit100", peak100 <= limit100)
        assertTrue("Continuous rollover read-ahead on 100 MB TV must need <= 4 blocking downloads (got $blocking100)", blocking100 <= 4)

        // 16 MB free TV (< 50 MB) streaming a 14 MB clip: peak disk never exceeds 4 MB (== 16 MB / 4)
        val (limit16, _) = BoundedVideoCache.computeDynamicCacheBudget(16L * mb)
        val (peak16, _) = runLowDiskStreamSimulation(usableBytes = 16L * mb, movieBytes = 14L * mb)
        assertEquals(4L * mb, limit16)
        assertTrue("Peak disk ($peak16) on 16 MB TV must never exceed 4 MB", peak16 <= limit16)
    }

    @Test fun stabilizeEffectiveUsableBytes_absorbsSubMbMidStreamJitterWhileShrinkingOnRealDiskPressure() {
        val mb = 1024L * 1024L

        // 1. 100.0 MB free TV mid-stream: 20 MB cached (rawFree = 79.5 MB) + 512 KB log/binlog write -> stays at 100 MB (no self-purge!)
        val kept100 = BoundedVideoCache.stabilizeEffectiveUsableBytes(
            lastEffectiveUsableBytes = 100L * mb,
            candidateEffectiveUsableBytes = 100L * mb - 512L * 1024L,
            currentLimitBytes = 20L * mb,
            rawFreeBytes = 79L * mb + 512L * 1024L,
            hasActiveStream = true
        )
        assertEquals(100L * mb, kept100)

        // 2. 600.1 MB tier boundary mid-stream: 200 KB write drops candidate to 599.9 MB -> stays at 600.1 MB (no 96 MB <-> 48 MB flap!)
        val kept600 = BoundedVideoCache.stabilizeEffectiveUsableBytes(
            lastEffectiveUsableBytes = 600L * mb + 100_000L,
            candidateEffectiveUsableBytes = 600L * mb - 100_000L,
            currentLimitBytes = 96L * mb,
            rawFreeBytes = 504L * mb,
            hasActiveStream = true
        )
        assertEquals(600L * mb + 100_000L, kept600)

        // 3. Real disk pressure (>10% drop on /data mid-movie: 100 MB -> 75 MB) -> shrinks immediately!
        val shrunk75 = BoundedVideoCache.stabilizeEffectiveUsableBytes(
            lastEffectiveUsableBytes = 100L * mb,
            candidateEffectiveUsableBytes = 75L * mb,
            currentLimitBytes = 20L * mb,
            rawFreeBytes = 55L * mb,
            hasActiveStream = true
        )
        assertEquals(75L * mb, shrunk75)

        // 4. Critical <32 MB disk where rawFree < 3 * currentLimit (32 MB -> 31 MB, rawFree = 23 MB < 24 MB) -> shrinks immediately!
        val shrunk31 = BoundedVideoCache.stabilizeEffectiveUsableBytes(
            lastEffectiveUsableBytes = 32L * mb,
            candidateEffectiveUsableBytes = 31L * mb,
            currentLimitBytes = 8L * mb,
            rawFreeBytes = 23L * mb,
            hasActiveStream = true
        )
        assertEquals(31L * mb, shrunk31)

        // 5. Idle stream or upward recovery updates immediately without delay
        assertEquals(
            99L * mb,
            BoundedVideoCache.stabilizeEffectiveUsableBytes(
                lastEffectiveUsableBytes = 100L * mb,
                candidateEffectiveUsableBytes = 99L * mb,
                currentLimitBytes = 20L * mb,
                rawFreeBytes = 99L * mb,
                hasActiveStream = false
            )
        )
        assertEquals(
            120L * mb,
            BoundedVideoCache.stabilizeEffectiveUsableBytes(
                lastEffectiveUsableBytes = 100L * mb,
                candidateEffectiveUsableBytes = 120L * mb,
                currentLimitBytes = 20L * mb,
                rawFreeBytes = 100L * mb,
                hasActiveStream = true
            )
        )
    }

    @Test fun liveHttpStreamingThroughLocalAndCineScreenServers_on100MbAndSub50MbBudgets_hitsWarmCacheAndHandlesUnalignedRanges() {
        val kb = 1024L
        val mb = 1024L * 1024L

        fun fetchHttpRangeBytes(urlStr: String, rangeHeader: String?): ByteArray {
            val conn = (java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 10_000
                if (rangeHeader != null) setRequestProperty("Range", rangeHeader)
            }
            return try {
                val code = conn.responseCode
                assertTrue("Expected HTTP 200/206, got $code", code == 200 || code == 206)
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        }

        // Part A: CineScreenStreamServer over live TCP on 100 MB free TV (limit = 20 MB, ahead = 3.25 MB)
        // Verifies CineScreenStreamServer passes cacheLimitBytes & cacheReadAheadBytes to computePrefetchChunkTarget
        // so steady chunks (2.125 MB <= 3.25 MB ahead) hit warm cache instead of blocking on 4 MB misses!
        run {
            val movieSize = 16L * mb
            val sourceBytes = ByteArray(movieSize.toInt()) { ((it * 31 + 7) and 0xFF).toByte() }
            val (limit100, ahead100) = BoundedVideoCache.computeDynamicCacheBudget(100L * mb)
            var diskStart = -1L
            var diskEnd = -1L
            var peakDisk = 0L
            var blockingDownloads = 0

            val backend = object : BoundedVideoCache.Backend {
                override fun purge(fileId: Int): Boolean {
                    diskStart = -1L
                    diskEnd = -1L
                    return true
                }
                override fun cached(fileId: Int, offset: Long, count: Long): ByteArray? {
                    if (diskStart < 0L || offset < diskStart || offset + count > diskEnd) return null
                    return sourceBytes.copyOfRange(offset.toInt(), (offset + count).toInt())
                }
                override fun download(fileId: Int, offset: Long, count: Long): ByteArray? = null
                override fun downloadWithAhead(
                    fileId: Int,
                    offset: Long,
                    count: Long,
                    aheadBytes: Long,
                    isCancelled: (() -> Boolean)?
                ): ByteArray? {
                    blockingDownloads++
                    val end = minOf(movieSize, offset + count + aheadBytes)
                    diskStart = if (diskStart < 0L) offset else minOf(diskStart, offset)
                    diskEnd = maxOf(diskEnd, end)
                    peakDisk = maxOf(peakDisk, diskEnd - diskStart)
                    return sourceBytes.copyOfRange(offset.toInt(), (offset + count).toInt())
                }
                override fun prefetchAhead(fileId: Int, offset: Long, count: Long) {
                    val end = minOf(movieSize, offset + count)
                    diskStart = if (diskStart < 0L) offset else minOf(diskStart, offset)
                    diskEnd = maxOf(diskEnd, end)
                    peakDisk = maxOf(peakDisk, diskEnd - diskStart)
                }
            }
            val cache = BoundedVideoCache(backend, limitBytes = limit100, maxActiveFiles = 2, readAheadBytes = ahead100)
            val cineServer = com.cineflix.android.ui.player.CineScreenStreamServer(
                engine = null,
                localPrefetchBufferBytes = 4L * mb,
                customRangeReader = { fid, off, cnt, hint, cancelled -> cache.read(fid, off, cnt, hint, cancelled) },
                customCacheBudgetProvider = { cache.getLimitBytes() to cache.getReadAheadBytes() }
            )
            try {
                val streamUrl = cineServer.start(fileId = 77, totalSize = movieSize, mimeType = "video/mp4")
                val received = fetchHttpRangeBytes(streamUrl, "bytes=0-")
                assertEquals(movieSize.toInt(), received.size)
                assertArrayEquals(sourceBytes, received)
                assertTrue("CineScreen peak disk ($peakDisk) must stay <= $limit100", peakDisk <= limit100)
                assertEquals(
                    "CineScreen on 100 MB TV must scale steady chunks <= 2.125 MB so 16 MB streams in 1 initial download + sliding ahead",
                    1,
                    blockingDownloads
                )
            } finally {
                cineServer.stop()
            }
        }

        // Part B: Ultra-critical 2 MB free TV (limit = 512 KB, ahead = 0 B, maxSafeAlignedFetch = 256 KB)
        // Verifies unaligned HTTP Range requests succeed byte-for-byte through BOTH LocalStreamServer & CineScreenStreamServer
        // with every backend fetch <= 256 KB (limit / 2) and peak disk <= 512 KB!
        run {
            val clipSize = (1_200L * kb).toInt()
            val clipBytes = ByteArray(clipSize) { ((it * 17 + 3) and 0xFF).toByte() }
            val (limit2Mb, ahead2Mb) = BoundedVideoCache.computeDynamicCacheBudget(2L * mb)
            assertEquals(512L * kb, limit2Mb)
            assertEquals(0L, ahead2Mb)

            var maxSingleFetch = 0L
            val disk = mutableMapOf<Int, MutableMap<Long, Int>>()
            var peakBytes = 0L
            val backend = object : BoundedVideoCache.Backend {
                override fun purge(fileId: Int): Boolean {
                    disk.remove(fileId)
                    return true
                }
                override fun cached(fileId: Int, offset: Long, count: Long): ByteArray? {
                    val savedLen = disk[fileId]?.get(offset) ?: return null
                    return if (savedLen.toLong() == count) clipBytes.copyOfRange(offset.toInt(), (offset + count).toInt()) else null
                }
                override fun download(fileId: Int, offset: Long, count: Long): ByteArray? {
                    maxSingleFetch = maxOf(maxSingleFetch, count)
                    disk.getOrPut(fileId) { mutableMapOf() }[offset] = count.toInt()
                    peakBytes = maxOf(peakBytes, disk.values.sumOf { m -> m.values.sumOf { it.toLong() } })
                    return clipBytes.copyOfRange(offset.toInt(), (offset + count).toInt())
                }
            }
            val cache = BoundedVideoCache(backend, limitBytes = limit2Mb, maxActiveFiles = 2, readAheadBytes = ahead2Mb)
            val localServer = com.cineflix.android.ui.player.LocalStreamServer(
                engine = null,
                localPrefetchBufferBytes = 2L * mb,
                customRangeReader = { fid, off, cnt, hint, cancelled -> cache.read(fid, off, cnt, hint, cancelled) },
                customCacheBudgetProvider = { cache.getLimitBytes() to cache.getReadAheadBytes() }
            )
            val cineServer = com.cineflix.android.ui.player.CineScreenStreamServer(
                engine = null,
                localPrefetchBufferBytes = 2L * mb,
                customRangeReader = { fid, off, cnt, hint, cancelled -> cache.read(fid, off, cnt, hint, cancelled) },
                customCacheBudgetProvider = { cache.getLimitBytes() to cache.getReadAheadBytes() }
            )
            try {
                val localUrl = localServer.start(fileId = 88, totalSize = clipSize.toLong(), mimeType = "video/mp4")
                val cineUrl = cineServer.start(fileId = 88, totalSize = clipSize.toLong(), mimeType = "video/mp4")
                val startOff = 100_003
                val endOff = 950_000
                val expectedSlice = clipBytes.copyOfRange(startOff, endOff + 1)

                val gotLocal = fetchHttpRangeBytes(localUrl, "bytes=$startOff-$endOff")
                assertArrayEquals(expectedSlice, gotLocal)

                val gotCine = fetchHttpRangeBytes(cineUrl, "bytes=$startOff-$endOff")
                assertArrayEquals(expectedSlice, gotCine)

                assertTrue("Max single TDLib fetch ($maxSingleFetch) must stay <= limit/2 (${limit2Mb / 2L})", maxSingleFetch <= limit2Mb / 2L)
                assertTrue("Peak disk ($peakBytes) must never exceed 512 KB limit ($limit2Mb)", peakBytes <= limit2Mb)
            } finally {
                localServer.stop()
                cineServer.stop()
            }
        }
    }
}
