package io.github.anilbeesetti.nextlib.media3ext.ffdecoder

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FfmpegVideoFallbackTest {

    @Test
    fun singleEntryH264AvcCIsPaddedToTwoEntriesToAvoidGetExtraDataCrash() {
        val avcC = byteArrayOf(1, 0x6E, 0, 0x28, -1, -31, 0, 4, 0x67, 0x6E, 0, 0x28)
        val fmt = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setCodecs("avc1.6e0028") // H.264 High 10 (10-bit)
            .setInitializationData(listOf(avcC))
            .build()

        val sanitized = sanitizeVideoFormatForFfmpeg(fmt)
        assertEquals(MimeTypes.VIDEO_H264, sanitized.sampleMimeType)
        assertEquals(2, sanitized.initializationData.size)
        assertEquals(avcC.size, sanitized.initializationData[0].size)
        assertEquals(0, sanitized.initializationData[1].size)
    }

    @Test
    fun twoEntryH264SpsPpsIsPreservedUnchanged() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68)
        val fmt = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setInitializationData(listOf(sps, pps))
            .build()

        val sanitized = sanitizeVideoFormatForFfmpeg(fmt)
        assertEquals(2, sanitized.initializationData.size)
        assertEquals(sps.size, sanitized.initializationData[0].size)
        assertEquals(pps.size, sanitized.initializationData[1].size)
    }

    @Test
    fun hevcMain10HvcCIsPreservedUnchanged() {
        val hvcC = ByteArray(25) { it.toByte() }
        val fmt = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs("hev1.2.4.L120.90") // HEVC Main 10
            .setInitializationData(listOf(hvcC))
            .build()

        val sanitized = sanitizeVideoFormatForFfmpeg(fmt)
        assertEquals(MimeTypes.VIDEO_H265, sanitized.sampleMimeType)
        assertEquals(1, sanitized.initializationData.size)
    }

    @Test
    fun dolbyVisionProfile8MapsToHevcProfile9MapsToAvcAndProfile5RemainsUnmapped() {
        val dv8 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
            .setCodecs("dvhe.08.06")
            .build()
        assertEquals(MimeTypes.VIDEO_H265, sanitizeVideoFormatForFfmpeg(dv8).sampleMimeType)

        val dv9 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
            .setCodecs("dvav.09.01")
            .setInitializationData(listOf(byteArrayOf(1, 0x64, 0, 0x28)))
            .build()
        val sanitizedDv9 = sanitizeVideoFormatForFfmpeg(dv9)
        assertEquals(MimeTypes.VIDEO_H264, sanitizedDv9.sampleMimeType)
        assertEquals(2, sanitizedDv9.initializationData.size)

        val dv5 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
            .setCodecs("dvhe.05.06")
            .build()
        assertEquals(MimeTypes.VIDEO_DOLBY_VISION, sanitizeVideoFormatForFfmpeg(dv5).sampleMimeType)
    }

    @Test
    fun autoSoftwareVideoFallbackAllowsUpTo1080pAndKeeps4kHardwareFirst() {
        // <=1080p / DCI 2K streams (landscape, portrait, ultrawide, padded 1088, 720p, unknown) -> auto SW allowed
        assertTrue(isAutoSoftwareVideoResolution(1920, 1080))
        assertTrue(isAutoSoftwareVideoResolution(1920, 1088))
        assertTrue(isAutoSoftwareVideoResolution(2048, 1080))
        assertTrue(isAutoSoftwareVideoResolution(1080, 1920))
        assertTrue(isAutoSoftwareVideoResolution(1920, 800))
        assertTrue(isAutoSoftwareVideoResolution(1440, 1080))
        assertTrue(isAutoSoftwareVideoResolution(1280, 720))
        assertTrue(isAutoSoftwareVideoResolution(Format.NO_VALUE, Format.NO_VALUE))

        // >1080p streams (1440p / 4K UHD / DCI 4K) -> return false so hardware MediaCodec wins ties
        assertFalse(isAutoSoftwareVideoResolution(2560, 1440))
        assertFalse(isAutoSoftwareVideoResolution(3840, 2160))
        assertFalse(isAutoSoftwareVideoResolution(4096, 2160))
        assertFalse(isAutoSoftwareVideoResolution(2160, 3840))
    }
}
