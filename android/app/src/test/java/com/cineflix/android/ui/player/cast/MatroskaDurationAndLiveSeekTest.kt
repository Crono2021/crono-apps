package com.cineflix.android.ui.player.cast

import com.cineflix.android.ui.player.LocalStreamServer
import com.cineflix.android.ui.player.cast.transcode.LiveTranscodeManager
import com.cineflix.android.ui.player.cast.transcode.MpegTsMuxer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class MatroskaDurationAndLiveSeekTest {

    @Test
    fun parseHeaderExtractsInfoDurationAndClusterTimecode() {
        val out = ByteArrayOutputStream()
        // EBML Header (0x1A45DFA3) with 4 bytes payload
        out.write(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x84.toByte(), 0x42, 0x86.toByte(), 0x81.toByte(), 0x01))

        // Segment (0x18538067) with unknown length (0x01FFFFFFFFFFFFFF)
        out.write(
            byteArrayOf(
                0x18, 0x53, 0x80.toByte(), 0x67,
                0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()
            )
        )

        // Info (0x1549A966): TimestampScale (0x2AD7B1) = 1_000_000 (0x0F4240) + Duration (0x4489) = 6852000.0 (1h 54m 12s)
        val infoPayload = ByteArrayOutputStream()
        // TimestampScale: ID 0x2AD7B1, size 3 (0x83), value 1_000_000 (0x0F, 0x42, 0x40)
        infoPayload.write(byteArrayOf(0x2A, 0xD7.toByte(), 0xB1.toByte(), 0x83.toByte(), 0x0F, 0x42, 0x40))
        // Duration: ID 0x4489, size 8 (0x88), IEEE-754 double 6852000.0
        infoPayload.write(byteArrayOf(0x44, 0x89.toByte(), 0x88.toByte()))
        val durBytes = ByteBuffer.allocate(8).putDouble(6_852_000.0).array()
        infoPayload.write(durBytes)
        val infoArr = infoPayload.toByteArray()
        out.write(byteArrayOf(0x15, 0x49, 0xA9.toByte(), 0x66, (0x80 or infoArr.size).toByte()))
        out.write(infoArr)

        // Tracks (0x1654AE6B) with 1 video TrackEntry (0xAE)
        val trackEntryPayload = byteArrayOf(
            0xD7.toByte(), 0x81.toByte(), 0x01, // TrackNumber = 1
            0x83.toByte(), 0x81.toByte(), 0x01, // TrackType = 1 (Video)
            0x86.toByte(), 0x85.toByte(), 'V'.code.toByte(), '_'.code.toByte(), 'A'.code.toByte(), 'V'.code.toByte(), 'C'.code.toByte()
        )
        val tracksPayload = ByteArrayOutputStream()
        tracksPayload.write(byteArrayOf(0xAE.toByte(), (0x80 or trackEntryPayload.size).toByte()))
        tracksPayload.write(trackEntryPayload)
        val tracksArr = tracksPayload.toByteArray()
        out.write(byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B, (0x80 or tracksArr.size).toByte()))
        out.write(tracksArr)

        // Cluster (0x1F43B675) at end of header with Timecode (0xE7) = 1_800_000 (30 min)
        val clusterOffset = out.size()
        out.write(
            byteArrayOf(
                0x1F, 0x43, 0xB6.toByte(), 0x75,
                0x86.toByte(), // size 6
                0xE7.toByte(), 0x83.toByte(), 0x1B, 0x77, 0x40, // Timecode = 1_800_000 (0x1B7740)
                0xA3.toByte() // dummy byte
            )
        )

        val mkvBytes = out.toByteArray()
        val parsed = MatroskaEbmlTrackPatcher.parseHeader(mkvBytes)
        assertNotNull(parsed)
        assertEquals(1_000_000L, parsed!!.timestampScaleNs)
        assertEquals(6_852_000L, parsed.durationMs)
        assertEquals(clusterOffset.toLong(), parsed.firstClusterOffset)

        val clusterTicks = MatroskaEbmlTrackPatcher.readClusterTimecodeTicks(
            mkvBytes,
            clusterOffset,
            mkvBytes.size
        )
        assertEquals(1_800_000L, clusterTicks)
    }

    @Test
    fun extractMp4MvhdDurationReadsExactMovieDuration() {
        val buf = ByteBuffer.allocate(64)
        // ftyp box (16 bytes)
        buf.putInt(16)
        buf.put("ftyp".toByteArray())
        buf.putInt(0)
        buf.putInt(0)

        // moov box (48 bytes)
        buf.putInt(48)
        buf.put("moov".toByteArray())

        // mvhd box (40 bytes, version 0)
        buf.putInt(40)
        buf.put("mvhd".toByteArray())
        buf.putInt(0) // version 0 + flags
        buf.putInt(0) // creation_time
        buf.putInt(0) // modification_time
        buf.putInt(1000) // timescale = 1000 ticks/sec
        buf.putInt(5_400_000) // duration = 5,400,000 ticks (1h 30m)
        buf.putInt(0)
        buf.putInt(0)

        val durMs = LocalStreamServer.extractMp4MvhdDurationMs(buf.array())
        assertEquals(5_400_000L, durMs)
    }

    @Test
    fun computeVirtualLiveTsSizeNeverOverflowsSigned32BitAndAlignsTo188() {
        val size90Min = LiveTranscodeManager.computeVirtualLiveTsSizeBytes(90L * 60_000L, is1080p = true)
        assertEquals(0L, size90Min % 188L)
        assertTrue(size90Min <= Int.MAX_VALUE.toLong())

        val size4Hours = LiveTranscodeManager.computeVirtualLiveTsSizeBytes(240L * 60_000L, is1080p = true)
        assertEquals(0L, size4Hours % 188L)
        assertTrue(size4Hours <= LiveTranscodeManager.MAX_SAFE_32BIT_TS_SIZE_BYTES)
        assertTrue(size4Hours <= Int.MAX_VALUE.toLong())
    }

    @Test
    fun mpegTsMuxerEmitsDiscontinuityAndOffsetsPtsOnTvLiveSeek() {
        val out = ByteArrayOutputStream()
        val muxer = MpegTsMuxer(
            initialMediaOffsetUs = 1_800_000_000L, // 30 minutes
            emitInitialDiscontinuity = true,
            onTsBytes = { bytes, offset, len -> out.write(bytes, offset, len) }
        )
        val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1E, 0x9A.toByte(), 0x74, 0x05, 0x81.toByte(), 0xEC.toByte(), 0x80.toByte())
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val idrSlice = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
        muxer.writeH264Sample(
            annexBNalsWithoutAud = idrSlice,
            ptsUs = 0L,
            isKeyFrame = true,
            spsList = listOf(sps),
            ppsList = listOf(pps)
        )
        val tsBytes = out.toByteArray()
        assertTrue(tsBytes.size >= 3 * MpegTsMuxer.TS_PACKET_SIZE)
        assertEquals(0, tsBytes.size % MpegTsMuxer.TS_PACKET_SIZE)

        // Third packet is the first video packet (PID 0x0100) containing the adaptation field + PCR
        val videoPktOffset = 2 * MpegTsMuxer.TS_PACKET_SIZE
        assertEquals(0x47.toByte(), tsBytes[videoPktOffset])
        val afFlags = tsBytes[videoPktOffset + 5].toInt() and 0xFF
        // bit 7 (0x80) = discontinuity_indicator, bit 6 (0x40) = random_access_indicator, bit 4 (0x10) = PCR_flag
        assertTrue("Expected discontinuity_indicator (0x80) to be set", (afFlags and 0x80) != 0)
        assertTrue("Expected PCR_flag (0x10) to be set", (afFlags and 0x10) != 0)
    }

    @Test
    fun disableAllSubtitlesSetsFlagEnabledZeroAndDefaultZero() {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x84.toByte(), 0x42, 0x86.toByte(), 0x81.toByte(), 0x01))
        out.write(
            byteArrayOf(
                0x18, 0x53, 0x80.toByte(), 0x67,
                0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()
            )
        )
        // Video TrackEntry + Subtitle TrackEntry with omitted FlagDefault (= 1), FlagForced = 1, Language = "spa", Name = "Forzados"
        val videoEntry = byteArrayOf(
            0xD7.toByte(), 0x81.toByte(), 0x01,
            0x83.toByte(), 0x81.toByte(), 0x01,
            0x86.toByte(), 0x85.toByte(), 'V'.code.toByte(), '_'.code.toByte(), 'A'.code.toByte(), 'V'.code.toByte(), 'C'.code.toByte()
        )
        val subEntry = byteArrayOf(
            0xD7.toByte(), 0x81.toByte(), 0x03, // TrackNumber = 3
            0x83.toByte(), 0x81.toByte(), 0x11, // TrackType = 17 (Subtitle)
            0x55, 0xAA.toByte(), 0x81.toByte(), 0x01, // FlagForced = 1
            0x22, 0xB5.toByte(), 0x9C.toByte(), 0x83.toByte(), 's'.code.toByte(), 'p'.code.toByte(), 'a'.code.toByte(),
            0x53, 0x6E, 0x88.toByte(), 'F'.code.toByte(), 'o'.code.toByte(), 'r'.code.toByte(), 'z'.code.toByte(), 'a'.code.toByte(), 'd'.code.toByte(), 'o'.code.toByte(), 's'.code.toByte(),
            0x86.toByte(), 0x8B.toByte(), 'S'.code.toByte(), '_'.code.toByte(), 'T'.code.toByte(), 'E'.code.toByte(), 'X'.code.toByte(), 'T'.code.toByte(), '/'.code.toByte(), 'U'.code.toByte(), 'T'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte()
        )
        val tracksPayload = ByteArrayOutputStream()
        tracksPayload.write(byteArrayOf(0xAE.toByte(), (0x80 or videoEntry.size).toByte()))
        tracksPayload.write(videoEntry)
        tracksPayload.write(byteArrayOf(0xAE.toByte(), (0x80 or subEntry.size).toByte()))
        tracksPayload.write(subEntry)
        val tracksArr = tracksPayload.toByteArray()
        out.write(byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B, (0x80 or tracksArr.size).toByte()))
        out.write(tracksArr)

        val mkvBytes = out.toByteArray()
        val info = MatroskaEbmlTrackPatcher.parseHeader(mkvBytes)!!
        assertEquals(1, info.subtitleTracks.size)
        assertTrue(info.subtitleTracks[0].isDefault)
        assertTrue(info.subtitleTracks[0].isForced)
        assertTrue(info.subtitleTracks[0].isEnabled)

        val patch = MatroskaEbmlTrackPatcher.buildTracksRegionPatch(
            info = info,
            subtitleMode = MatroskaEbmlTrackPatcher.SubtitlePatchMode.DISABLE_ALL
        )
        assertNotNull(patch)
        val patchedMkv = MatroskaEbmlTrackPatcher.applyRegionPatchToRange(
            sourceBuffer = mkvBytes,
            sliceOffset = 0,
            sliceLength = mkvBytes.size,
            rangeGlobalStart = 0L,
            patch = patch
        )!!
        assertEquals(mkvBytes.size, patchedMkv.size)
        val reparsed = MatroskaEbmlTrackPatcher.parseHeader(patchedMkv)!!
        assertEquals(1, reparsed.subtitleTracks.size)
        val sub = reparsed.subtitleTracks[0]
        assertTrue("Expected FlagEnabled=0 when DISABLE_ALL", !sub.isEnabled)
        assertTrue("Expected FlagDefault=0 when DISABLE_ALL", !sub.isDefault)
        assertTrue("Expected FlagForced=0 when DISABLE_ALL", !sub.isForced)
        assertEquals("", sub.language)
        assertEquals("", sub.name)
    }

    @Test
    fun modernTvLiveTranscode_usesGpu7MbpsAnd64BitVirtualTsWhileOrsayStaysWithin32Bit() {
        val threeAndHalfHoursMs = 210L * 60_000L

        // 1. Modern Smart TV / Chromecast (isOrsayTv = false): 7.0–7.6 Mbps 1080p GPU transcode + >2.14 GB 64-bit TS size
        val modernBitrateRemux = LiveTranscodeManager.computeTargetVideoBitrateBps(
            durationHintMs = threeAndHalfHoursMs,
            is1080p = true,
            isOrsayTv = false,
            sourceBitrateBps = 40_500_000L
        )
        assertTrue("Modern TV GPU transcode for 40.5 Mbps source must be 6–8 Mbps, got $modernBitrateRemux", modernBitrateRemux in 6_000_000..8_000_000)

        val modernTsSize = LiveTranscodeManager.computeVirtualLiveTsSizeBytes(
            remainingDurationMs = threeAndHalfHoursMs,
            is1080p = true,
            isOrsayTv = false,
            sourceBitrateBps = 40_500_000L
        )
        assertEquals(0L, modernTsSize % MpegTsMuxer.TS_PACKET_SIZE)
        assertTrue(
            "Modern TV 3.5h 1080p virtual TS ($modernTsSize) must NOT be clamped to 2.14 GB Orsay ceiling",
            modernTsSize > LiveTranscodeManager.MAX_SAFE_32BIT_TS_SIZE_BYTES
        )
        assertTrue(modernTsSize <= LiveTranscodeManager.MAX_MODERN_LIVE_TS_SIZE_BYTES)

        // 2. Legacy Samsung Orsay (isOrsayTv = true): strictly <= MAX_SAFE_32BIT_TS_SIZE_BYTES (<= Int.MAX_VALUE)
        val orsayBitrate = LiveTranscodeManager.computeTargetVideoBitrateBps(
            durationHintMs = threeAndHalfHoursMs,
            is1080p = true,
            isOrsayTv = true,
            sourceBitrateBps = 40_500_000L
        )
        assertTrue(orsayBitrate in 1_950_000..3_800_000)
        val orsayTsSize = LiveTranscodeManager.computeVirtualLiveTsSizeBytes(
            remainingDurationMs = threeAndHalfHoursMs,
            is1080p = true,
            isOrsayTv = true,
            sourceBitrateBps = 40_500_000L
        )
        assertEquals(0L, orsayTsSize % MpegTsMuxer.TS_PACKET_SIZE)
        assertTrue(orsayTsSize <= LiveTranscodeManager.MAX_SAFE_32BIT_TS_SIZE_BYTES)
        assertTrue(orsayTsSize <= Int.MAX_VALUE.toLong())
    }

    @Test
    fun multipartTailSlotReleasedOncePinnedInRamAndServedFromRamOnRepeatProbes() {
        val mb = 1024L * 1024L
        val partSize = 64L * mb // 3 * 64 MB = 192 MB (> 32 MB multipart threshold)
        val totalSize = partSize * 3L
        val releasedSlots = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val part3Reads = java.util.concurrent.atomic.AtomicInteger(0)

        val server = LocalStreamServer(
            engine = null,
            localPrefetchBufferBytes = 2L * mb,
            customRangeReader = { fileId, offset, count, _, _ ->
                if (fileId == 903) part3Reads.incrementAndGet()
                ByteArray(count.toInt()) { idx -> ((fileId * 31 + offset + idx) and 0xFF).toByte() }
            },
            customSlotReleaser = { fileId ->
                releasedSlots.add(fileId)
            }
        )
        try {
            server.start(
                fileId = 901,
                totalSize = totalSize,
                mimeType = "video/x-matroska",
                multipartParts = listOf(
                    com.cineflix.android.ui.player.FilePart(901, partSize),
                    com.cineflix.android.ui.player.FilePart(902, partSize),
                    com.cineflix.android.ui.player.FilePart(903, partSize)
                )
            )
            fun fetchRange(rangeSpec: String): ByteArray {
                java.net.Socket("127.0.0.1", server.listeningPort).use { sock ->
                    sock.soTimeout = 8_000
                    val req = "GET /stream HTTP/1.1\r\nHost: 127.0.0.1:${server.listeningPort}\r\nRange: $rangeSpec\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                    sock.getOutputStream().flush()
                    val raw = sock.getInputStream().readBytes()
                    val headerStr = String(raw, 0, minOf(raw.size, 2048), Charsets.ISO_8859_1)
                    val sepIdx = headerStr.indexOf("\r\n\r\n")
                    assertTrue(sepIdx > 0)
                    return raw.copyOfRange(sepIdx + 4, raw.size)
                }
            }

            // 1. Read initial 512 KB header on Part 1 (901 becomes active streaming part)
            val headBytes = fetchRange("bytes=0-${512 * 1024 - 1}")
            assertEquals(512 * 1024, headBytes.size)

            // 2. Probe last 256 KB EOF <Cues> on Part 3 (903) -> pins cachedTailSlice in RAM & releases slot 903!
            val tailStart = totalSize - 256 * 1024L
            val tailBytes1 = fetchRange("bytes=$tailStart-${totalSize - 1}")
            assertEquals(256 * 1024, tailBytes1.size)
            assertTrue("Tail part 903 disk slot must be released once pinned in RAM", releasedSlots.contains(903))
            val readsAfterFirstTailProbe = part3Reads.get()
            assertTrue(readsAfterFirstTailProbe >= 1)

            // 3. Repeat EOF tail probe -> served in 0ms from cachedTailSlice in RAM with ZERO extra Part 3 disk reads!
            val tailBytes2 = fetchRange("bytes=$tailStart-${totalSize - 1}")
            assertEquals(tailBytes1.toList(), tailBytes2.toList())
            assertEquals("Repeat tail probe must be served from RAM without touching Part 3 again", readsAfterFirstTailProbe, part3Reads.get())
        } finally {
            server.stop()
        }
    }

    @Test
    fun subtitleExtractorStrictPartIsolation_preventsCrossPartCoalescingAndPrewarmsSingleTargetPart() {
        val partSize = 1024L * 1024L // 1 MB per part (8 * 128 KB blocks per part)
        val totalSize = partSize * 3L // 3 MB across Parts 1, 2, 3

        // Build minimal MatroskaHeaderInfo with Subtitle Track #3 (S_TEXT/UTF8)
        val headerOut = ByteArrayOutputStream()
        headerOut.write(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x84.toByte(), 0x42, 0x86.toByte(), 0x81.toByte(), 0x01))
        headerOut.write(byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67, 0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
        val subEntry = byteArrayOf(
            0xD7.toByte(), 0x81.toByte(), 0x03,
            0x83.toByte(), 0x81.toByte(), 0x11,
            0x86.toByte(), 0x8B.toByte(), 'S'.code.toByte(), '_'.code.toByte(), 'T'.code.toByte(), 'E'.code.toByte(), 'X'.code.toByte(), 'T'.code.toByte(), '/'.code.toByte(), 'U'.code.toByte(), 'T'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte()
        )
        headerOut.write(byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B, (0x80 or (2 + subEntry.size)).toByte(), 0xAE.toByte(), (0x80 or subEntry.size).toByte()))
        headerOut.write(subEntry)
        val info = MatroskaEbmlTrackPatcher.parseHeader(headerOut.toByteArray())!!

        // Build <Cues> slice with CuePoints right at end of Part 1 (block 7 = 896 KB), start of Part 2 (block 8 = 1024 KB), and Part 3 (2048 KB)
        fun cuePointBytes(timeMs: Int, clusterPosFromSegPayload: Long): ByteArray {
            val posBody = byteArrayOf(
                0xF7.toByte(), 0x81.toByte(), 0x03, // CueTrack = 3
                0xF1.toByte(), 0x84.toByte(),
                ((clusterPosFromSegPayload ushr 24) and 0xFF).toByte(),
                ((clusterPosFromSegPayload ushr 16) and 0xFF).toByte(),
                ((clusterPosFromSegPayload ushr 8) and 0xFF).toByte(),
                (clusterPosFromSegPayload and 0xFF).toByte(),
                0xF0.toByte(), 0x81.toByte(), 0x08 // CueRelativePosition = 8
            )
            val body = ByteArrayOutputStream()
            body.write(byteArrayOf(0xB3.toByte(), 0x82.toByte(), ((timeMs ushr 8) and 0xFF).toByte(), (timeMs and 0xFF).toByte()))
            body.write(byteArrayOf(0xB7.toByte(), (0x80 or posBody.size).toByte()))
            body.write(posBody)
            val arr = body.toByteArray()
            return byteArrayOf(0xBB.toByte(), (0x80 or arr.size).toByte()) + arr
        }
        val segStart = info.segmentPayloadStart
        val cpPart1End = cuePointBytes(10_000, (896L * 1024L) - segStart + 32L)     // block 896 KB (last 128 KB of Part 1!)
        val cpPart2Start = cuePointBytes(20_000, (1024L * 1024L) - segStart + 32L) // block 1024 KB (first 128 KB of Part 2 — adjacent!)
        val cpPart3Start = cuePointBytes(40_000, (2048L * 1024L) - segStart + 32L) // block 2048 KB (Part 3)
        val cuesBody = cpPart1End + cpPart2Start + cpPart3Start
        val cuesElement = byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B, (0x80 or cuesBody.size).toByte()) + cuesBody

        val touchedParts = LinkedHashSet<Int>()
        fun partForOffset(off: Long): Int = when {
            off < partSize -> 1
            off < partSize * 2L -> 2
            else -> 3
        }

        var hasOpenStreamSocket = false
        var activeStreamPart = 1
        val extractor = MatroskaSubtitleSrtExtractor(
            totalLogicalSizeProvider = { totalSize },
            directByteReader = { logicalOffset, dst, dstOffset, length ->
                val pStart = partForOffset(logicalOffset)
                val pEnd = partForOffset((logicalOffset + length - 1L).coerceAtLeast(logicalOffset))
                touchedParts.add(pStart)
                touchedParts.add(pEnd)
                for (i in 0 until length) dst[dstOffset + i] = 0
                // Place a SimpleBlock subtitle at clusterPos + 4 + 4 + 8 = clusterPos + 16
                for (clusterGlobal in longArrayOf(896L * 1024L + 32L, 1024L * 1024L + 32L, 2048L * 1024L + 32L)) {
                    val blockOff = clusterGlobal + 4L + 4L + 8L
                    if (blockOff >= logicalOffset && blockOff + 16 <= logicalOffset + length) {
                        val localCluster = (clusterGlobal - logicalOffset).toInt()
                        if (localCluster >= 0 && localCluster + 8 <= length) {
                            dst[dstOffset + localCluster] = 0x1F
                            dst[dstOffset + localCluster + 1] = 0x43
                            dst[dstOffset + localCluster + 2] = 0xB6.toByte()
                            dst[dstOffset + localCluster + 3] = 0x75
                            dst[dstOffset + localCluster + 4] = 0x10
                            dst[dstOffset + localCluster + 5] = 0x00
                            dst[dstOffset + localCluster + 6] = 0x01
                            dst[dstOffset + localCluster + 7] = 0x00
                        }
                        val lb = (blockOff - logicalOffset).toInt()
                        val text = "Hola mundo".toByteArray(Charsets.UTF_8)
                        val payloadLen = 4 + text.size
                        dst[dstOffset + lb] = 0xA3.toByte() // SimpleBlock
                        dst[dstOffset + lb + 1] = (0x80 or payloadLen).toByte()
                        dst[dstOffset + lb + 2] = 0x83.toByte() // TrackNumber = 3
                        dst[dstOffset + lb + 3] = 0x00
                        dst[dstOffset + lb + 4] = 0x00
                        dst[dstOffset + lb + 5] = 0x80.toByte()
                        System.arraycopy(text, 0, dst, dstOffset + lb + 6, text.size)
                    }
                }
                length
            },
            isLogicalOffsetInActivePart = { off ->
                if (!hasOpenStreamSocket) true else partForOffset(off) == activeStreamPart
            },
            partIdForLogicalOffset = ::partForOffset
        )
        extractor.onPotentialCuesSliceRead(cuesElement, 0, cuesElement.size, totalSize - cuesElement.size, info)

        // Case 1: Initial Cast prewarm at startPositionMs = 20_000 ms (Part 2) BEFORE video socket opens:
        //         MUST read ONLY Part 2 (and NOT touch Part 1 or Part 3)!
        touchedParts.clear()
        val srtAtPart2 = String(extractor.prewarmAndBuildSrtBytes(info, 3, startPositionMs = 20_000L), Charsets.UTF_8)
        assertTrue(srtAtPart2.contains("Hola mundo"))
        assertEquals("Initial prewarm at Part 2 must touch ONLY Part 2", setOf(2), touchedParts)

        // Case 2: Active streaming locked to Part 1 (896 KB is adjacent to Part 2's 1024 KB block!):
        //         Coalescing MUST NOT cross into Part 2, and hasUnextractedCueInActivePartAfter MUST be false once Part 1 is done!
        extractor.reset()
        extractor.onPotentialCuesSliceRead(cuesElement, 0, cuesElement.size, totalSize - cuesElement.size, info)
        hasOpenStreamSocket = true
        activeStreamPart = 1
        touchedParts.clear()
        extractor.prewarmAndBuildSrtBytes(info, 3, startPositionMs = 0L)
        assertEquals("Active Part 1 extraction must NEVER coalesce across boundary into Part 2", setOf(1), touchedParts)
        assertEquals(
            "Once Part 1 cues are extracted, hasUnextractedCueInActivePartAfter must return false while still streaming Part 1",
            false,
            extractor.hasUnextractedCueInActivePartAfter(info, 3, 5_000L)
        )
    }

    @Test
    fun localStreamServer_dlnaPlanUsesGpuTranscodeOnLargeUnknownDurationMp4() {
        val gb = 1024L * 1024L * 1024L
        val mp4HeaderNoMoov = ByteArray(64).apply {
            // ftyp box only (moov is at EOF so initial header duration is 0ms)
            this[3] = 20
            this[4] = 'f'.code.toByte()
            this[5] = 't'.code.toByte()
            this[6] = 'y'.code.toByte()
            this[7] = 'p'.code.toByte()
        }
        val server = LocalStreamServer(
            engine = null,
            localPrefetchBufferBytes = 2L * 1024L * 1024L,
            customRangeReader = { _, offset, count, _, _ ->
                ByteArray(count.toInt()) { idx ->
                    val g = offset + idx
                    if (g < mp4HeaderNoMoov.size) mp4HeaderNoMoov[g.toInt()] else 0
                }
            }
        )
        try {
            server.start(fileId = 777, totalSize = 24L * gb, mimeType = "video/mp4")
            val plan = server.buildLanDlnaStreamPlan(
                lanIp = "192.168.1.50",
                targetDevice = null,
                durationHintMs = 0L,
                startPositionMs = 0L
            )
            assertTrue("24 GB MP4 (>18.5 Mbps) with EOF moov must use live GPU transcode instead of Wi-Fi saturation", plan.isPrimaryLiveTranscode)
            assertTrue("Live transcode URL must force GPU video encode (v=1)", plan.primaryUrl.contains("v=1"))
        } finally {
            server.stop()
        }
    }
}
