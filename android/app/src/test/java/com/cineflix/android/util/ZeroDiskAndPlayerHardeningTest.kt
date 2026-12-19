package com.cineflix.android.util

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlaybackException
import com.cineflix.android.ui.player.PlayerActivity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ZeroDiskAndPlayerHardeningTest {

    @Test
    fun cleanEphemeralCacheArtifactsPreservesFreshCrashLogsAndCleansExternalCacheApks() {
        val root = Files.createTempDirectory("cineflix_zero_disk_test").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val extCacheDir = File(root, "ext_cache").apply { mkdirs() }
            val crashDir = File(cacheDir, "crash_reports").apply { mkdirs() }

            val now = 1_750_000_000_000L
            val freshCrash = File(crashDir, "fresh.txt").apply {
                writeText("uploading to bot")
                setLastModified(now - 30_000L) // 30s old -> must survive default 5 min window
            }
            val oldCrash = File(crashDir, "old.txt").apply {
                writeText("stale log")
                setLastModified(now - 10L * 60_000L) // 10 min old -> must be cleaned
            }
            val oldExtApk = File(extCacheDir, "cineflix_update.apk").apply {
                writeBytes(ByteArray(4096))
                setLastModified(now - 30L * 60_000L) // 30 min old -> must be cleaned
            }

            val reclaimed = StorageAndRamHygiene.cleanEphemeralCacheArtifacts(
                cacheDir = cacheDir,
                nowMs = now,
                externalCacheDir = extCacheDir
            )

            assertTrue("Expected reclaimed bytes > 0", reclaimed > 0L)
            assertTrue("Fresh crash report should be preserved while uploading", freshCrash.exists())
            assertFalse("Stale crash report should be deleted", oldCrash.exists())
            assertFalse("Stale legacy externalCacheDir OTA APK should be deleted", oldExtApk.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun videoDecoderFailureClassificationIncludes4001VideoAndExcludesAudioErrors() {
        val videoFmt = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setCodecs("avc1.6e0028")
            .build()
        val videoInitErr = ExoPlaybackException.createForRenderer(
            RuntimeException("MediaCodec.configure failed"),
            "MediaCodecVideoRenderer",
            0,
            videoFmt,
            C.FORMAT_HANDLED,
            false,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
        )
        assertTrue(
            "Video ERROR_CODE_DECODER_INIT_FAILED (4001) should trigger SW video fallback",
            PlayerActivity.isVideoDecoderCapabilitiesFailure(videoInitErr)
        )

        val audioFmt = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_E_AC3)
            .build()
        val audioUnsupportedErr = ExoPlaybackException.createForRenderer(
            RuntimeException("Audio decoder unsupported"),
            "MediaCodecAudioRenderer",
            1,
            audioFmt,
            C.FORMAT_UNSUPPORTED_SUBTYPE,
            false,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
        )
        assertFalse(
            "Audio decoding format errors must NEVER trigger SW video fallback",
            PlayerActivity.isVideoDecoderCapabilitiesFailure(audioUnsupportedErr)
        )
    }
}
