package com.cineflix.android.util

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Environment
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Central storage & RAM hygiene controller for Cineflix Android / Android TV.
 *
 * Guarantees that:
 *  1. App User Data (`filesDir/tdlib_data` + `app_webview`) never grows unboundedly over weeks/months,
 *     while 100% preserving Telegram authentication (`td.binlog`), `SharedPreferences`, `localStorage`,
 *     and active catalog metadata.
 *  2. Disposable caches (`tdlib_files`, WebView HTTP/Code/GPU/ServiceWorker caches, OTA `.apk`s,
 *     and diagnostic `.txt` crash reports) are strictly bounded and purged after use without racing
 *     Chromium's open `SimpleCache` / `mmap` descriptors.
 *  3. Video playback RAM budgets (`ExoPlayer` `DefaultLoadControl` + `LocalStreamServer` read-ahead)
 *     adapt to real device RAM with hard byte caps so 4K Remux streams never exhaust Android TV RAM.
 */
object StorageAndRamHygiene {

    private const val TAG = "StorageHygiene"
    const val PREF_PENDING_PRE_WEBVIEW_PURGE = "pending_pre_webview_purge"
    private const val WEBVIEW_TRASH_PREFIX = "webview_trash_"

    const val DEFAULT_TV_WEBVIEW_CACHE_CAP_BYTES = 28L * 1024L * 1024L      // 28 MB max on Android TV
    const val DEFAULT_MOBILE_WEBVIEW_CACHE_CAP_BYTES = 40L * 1024L * 1024L  // 40 MB max on phones/tablets
    private const val IMAGE_DISK_CACHE_CAP_BYTES = 8L * 1024L * 1024L       // 8 MB max for Coil/OkHttp cache

    private val webViewInitializedInProcess = AtomicBoolean(false)
    private val backgroundHygieneScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun markWebViewInitialized() {
        webViewInitializedInProcess.set(true)
    }

    fun isWebViewInitializedInProcess(): Boolean = webViewInitializedInProcess.get()

    internal fun resetWebViewInitializedForTesting() {
        webViewInitializedInProcess.set(false)
    }

    fun launchBackgroundHygiene(block: suspend CoroutineScope.() -> Unit) {
        backgroundHygieneScope.launch(block = block)
    }

    private val TDLIB_REQUIRED_CACHE_SUBDIRS = listOf(
        "temp", "videos", "documents", "thumbnails", "profile_photos"
    )

    private val TDLIB_LEGACY_DATA_SUBDIRS = setOf(
        "videos", "documents", "profile_photos", "thumbnails", "temp",
        "stickers", "animations", "voice", "music", "video_notes",
        "wallpapers", "passport", "secret", "secret_thumbnails"
    )

    data class StorageReport(
        val tdlibDataBytes: Long,
        val tdlibCacheBytes: Long,
        val webViewDisposableCacheBytes: Long,
        val webViewPersistentBytes: Long,
        val otherCacheBytes: Long
    ) {
        val totalBytes: Long
            get() = tdlibDataBytes + tdlibCacheBytes + webViewDisposableCacheBytes + webViewPersistentBytes + otherCacheBytes

        val totalDisposableBytes: Long
            get() = tdlibCacheBytes + webViewDisposableCacheBytes + otherCacheBytes

        fun toJsonString(): String {
            return JSONObject().apply {
                put("tdlibDataBytes", tdlibDataBytes)
                put("tdlibCacheBytes", tdlibCacheBytes)
                put("webViewCacheBytes", webViewDisposableCacheBytes)
                put("webViewPersistentBytes", webViewPersistentBytes)
                put("otherCacheBytes", otherCacheBytes)
                put("totalBytes", totalBytes)
                put("totalDisposableBytes", totalDisposableBytes)
                put("totalMB", String.format(Locale.US, "%.1f", totalBytes / (1024.0 * 1024.0)))
            }.toString()
        }
    }

    data class PlayerRamBudget(
        val exoTargetBufferBytes: Int,
        val minBufferMs: Int,
        val maxBufferMs: Int,
        val bufferForPlaybackMs: Int,
        val bufferForPlaybackAfterRebufferMs: Int,
        val localServerPrefetchBytes: Long,
        val prioritizeTimeOverSizeThresholds: Boolean
    )

    data class DeviceCodecCapabilities(
        val hwHevc: Boolean,
        val hwHevcMain10: Boolean,
        val hwHevc4k: Boolean,
        val hwAvc4k: Boolean,
        val hwDolbyVision: Boolean,
        val hwAv1: Boolean
    ) {
        val hw4k: Boolean get() = hwHevc4k || hwAvc4k
        val maxHwHeight: Int get() = if (hw4k) 2160 else 1080
    }

    @Volatile
    private var cachedCodecCapabilities: DeviceCodecCapabilities? = null

    fun estimateStreamBitrateBps(fileSizeBytes: Long, durationMs: Long): Long {
        if (fileSizeBytes <= 0L || durationMs < 5_000L) return 0L
        return ((fileSizeBytes.toDouble() * 8_000.0) / durationMs.toDouble()).toLong().coerceAtLeast(0L)
    }

    /**
     * Adapts `(bufferForPlaybackMs, bufferForPlaybackAfterRebufferMs)` to source bitrate:
     *  - `<= 8 Mbps`   -> `1.5 s / 2.8 s` (sub-1.5s first frame on light/standard streams)
     *  - `8–15 Mbps`   -> `2.2 s / 4.0 s`
     *  - `15–28 Mbps`  -> `3.8 s / 5.5 s` (`3.5–5 s` / `5–7 s` cushion for heavy 1080p/4K WEB-DL)
     *  - `> 28 Mbps`   -> `4.5 s / 6.5 s` (`3.5–5 s` / `5–7 s` cushion for 4K Remuxes)
     */
    fun computeAdaptivePlaybackBufferThresholdsMs(estimatedBitrateBps: Long): Pair<Int, Int> {
        return when {
            estimatedBitrateBps <= 8_000_000L -> Pair(1_500, 2_800)
            estimatedBitrateBps <= 15_000_000L -> Pair(2_200, 4_000)
            estimatedBitrateBps <= 28_000_000L -> Pair(3_800, 5_500)
            else -> Pair(4_500, 6_500)
        }
    }

    fun computeOptimalPlayerRamBudget(totalDeviceRamBytes: Long, isTv: Boolean): PlayerRamBudget {
        val mb = 1024 * 1024
        return when {
            totalDeviceRamBytes in 1..(1_650L * mb) -> PlayerRamBudget(
                exoTargetBufferBytes = 18 * mb,
                minBufferMs = 12_000,
                maxBufferMs = 24_000,
                bufferForPlaybackMs = 1_500,
                bufferForPlaybackAfterRebufferMs = 2_500,
                localServerPrefetchBytes = 2L * mb,
                prioritizeTimeOverSizeThresholds = false
            )
            totalDeviceRamBytes in 1..(2_700L * mb) || isTv && totalDeviceRamBytes <= 0L -> PlayerRamBudget(
                exoTargetBufferBytes = 28 * mb,
                minBufferMs = 15_000,
                maxBufferMs = 30_000,
                bufferForPlaybackMs = 1_500,
                bufferForPlaybackAfterRebufferMs = 2_500,
                localServerPrefetchBytes = 4L * mb,
                prioritizeTimeOverSizeThresholds = false
            )
            totalDeviceRamBytes <= 4_500L * mb -> PlayerRamBudget(
                exoTargetBufferBytes = 40 * mb,
                minBufferMs = 18_000,
                maxBufferMs = 35_000,
                bufferForPlaybackMs = 1_500,
                bufferForPlaybackAfterRebufferMs = 2_500,
                localServerPrefetchBytes = 4L * mb,
                prioritizeTimeOverSizeThresholds = false
            )
            else -> PlayerRamBudget(
                exoTargetBufferBytes = 56 * mb,
                minBufferMs = 20_000,
                maxBufferMs = 40_000,
                bufferForPlaybackMs = 1_500,
                bufferForPlaybackAfterRebufferMs = 2_500,
                localServerPrefetchBytes = 4L * mb,
                prioritizeTimeOverSizeThresholds = false
            )
        }
    }

    /**
     * Computes `PlayerRamBudget` consulting BOTH `totalDeviceRamBytes` AND `Runtime.getRuntime().maxMemory()`
     * (`jvmMaxMemoryBytes`) plus `estimatedBitrateBps`:
     *  - `<= 2 GB` 32-bit TVs -> safe `20–32 MB` `exoTargetBufferBytes` (clamped by `30%` of JVM heap)
     *  - `>= 4 GB` RAM with ample JVM heap (`>= 256–384 MB`) -> `64–96 MB` `exoTargetBufferBytes`
     *  - `prioritizeTimeOverSizeThresholds = false` ALWAYS (no OOM).
     */
    fun computeOptimalPlayerRamBudget(
        totalDeviceRamBytes: Long,
        isTv: Boolean,
        jvmMaxMemoryBytes: Long,
        estimatedBitrateBps: Long = 0L
    ): PlayerRamBudget {
        if (jvmMaxMemoryBytes <= 0L && estimatedBitrateBps <= 0L) {
            return computeOptimalPlayerRamBudget(totalDeviceRamBytes, isTv)
        }
        val mbL = 1024L * 1024L
        val (playbackMs, rebufferMs) = computeAdaptivePlaybackBufferThresholdsMs(estimatedBitrateBps)

        val desiredTargetBytes: Long
        val minBufMs: Int
        val maxBufMs: Int
        val localPrefetch: Long

        when {
            totalDeviceRamBytes in 1..(1_650L * mbL) -> {
                desiredTargetBytes = 20L * mbL
                minBufMs = 12_000
                maxBufMs = 24_000
                localPrefetch = 2L * mbL
            }
            totalDeviceRamBytes in 1..(2_700L * mbL) || (isTv && totalDeviceRamBytes <= 0L) -> {
                desiredTargetBytes = if (jvmMaxMemoryBytes >= 224L * mbL) 32L * mbL else 28L * mbL
                minBufMs = 15_000
                maxBufMs = 30_000
                localPrefetch = 4L * mbL
            }
            totalDeviceRamBytes < 3_750L * mbL -> {
                desiredTargetBytes = 44L * mbL
                minBufMs = 18_000
                maxBufMs = 36_000
                localPrefetch = 4L * mbL
            }
            totalDeviceRamBytes <= 5_600L * mbL -> {
                desiredTargetBytes = if (jvmMaxMemoryBytes >= 224L * mbL) 64L * mbL else 48L * mbL
                minBufMs = 20_000
                maxBufMs = 45_000
                localPrefetch = 6L * mbL
            }
            else -> {
                desiredTargetBytes = when {
                    jvmMaxMemoryBytes >= 360L * mbL -> 96L * mbL
                    jvmMaxMemoryBytes >= 256L * mbL -> 72L * mbL
                    else -> 56L * mbL
                }
                minBufMs = 22_000
                maxBufMs = 50_000
                localPrefetch = 6L * mbL
            }
        }

        val heapSafeCap = if (jvmMaxMemoryBytes > 0L) {
            ((jvmMaxMemoryBytes * 30L) / 100L).coerceIn(16L * mbL, 96L * mbL)
        } else {
            desiredTargetBytes
        }
        val finalTargetBytes = minOf(desiredTargetBytes, heapSafeCap).coerceIn(16L * mbL, 96L * mbL).toInt()

        return PlayerRamBudget(
            exoTargetBufferBytes = finalTargetBytes,
            minBufferMs = maxOf(minBufMs, rebufferMs + 4_000),
            maxBufferMs = maxOf(maxBufMs, rebufferMs + 16_000),
            bufferForPlaybackMs = playbackMs,
            bufferForPlaybackAfterRebufferMs = rebufferMs,
            localServerPrefetchBytes = localPrefetch,
            prioritizeTimeOverSizeThresholds = false
        )
    }

    fun resolvePlayerRamBudget(context: Context, estimatedBitrateBps: Long = 0L): PlayerRamBudget {
        val isTv = isTelevision(context)
        val totalRam = try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem
        } catch (_: Throwable) {
            0L
        }
        val jvmMax = try {
            Runtime.getRuntime().maxMemory()
        } catch (_: Throwable) {
            0L
        }
        return computeOptimalPlayerRamBudget(totalRam, isTv, jvmMax, estimatedBitrateBps)
    }

    private fun isHardwareMediaCodec(info: android.media.MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return info.isHardwareAccelerated && !info.isSoftwareOnly
        }
        val n = info.name.lowercase(Locale.ROOT)
        if (n.startsWith("omx.google.") ||
            n.startsWith("c2.android.") ||
            n.startsWith("omx.ffmpeg.") ||
            n.startsWith("omx.sec.avc.sw.") ||
            n.startsWith("omx.sec.hevc.sw.") ||
            n.contains(".sw.") ||
            n.endsWith(".sw")
        ) {
            return false
        }
        return n.startsWith("omx.") || n.startsWith("c2.")
    }

    fun inspectHardwareVideoCapabilities(): DeviceCodecCapabilities {
        cachedCodecCapabilities?.let { return it }
        var hwHevc = false
        var hwHevcMain10 = false
        var hwHevc4k = false
        var hwAvc4k = false
        var hwDolbyVision = false
        var hwAv1 = false

        try {
            val list = android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS)
            for (info in list.codecInfos) {
                if (info == null || info.isEncoder || !isHardwareMediaCodec(info)) continue
                for (rawType in info.supportedTypes) {
                    val mime = rawType.lowercase(Locale.ROOT)
                    when (mime) {
                        "video/hevc" -> {
                            hwHevc = true
                            val caps = runCatching { info.getCapabilitiesForType(rawType) }.getOrNull()
                            if (caps != null) {
                                val vc = caps.videoCapabilities
                                if (vc != null && (vc.isSizeSupported(3840, 2160) || vc.supportedWidths.upper >= 3840)) {
                                    hwHevc4k = true
                                }
                                val pls = caps.profileLevels
                                if (pls != null) {
                                    for (pl in pls) {
                                        // HEVCProfileMain10 = 0x02, Main10HDR10 = 0x1000, Main10HDR10Plus = 0x2000
                                        if (pl.profile == android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                                            pl.profile == 0x1000 ||
                                            pl.profile == 0x2000
                                        ) {
                                            hwHevcMain10 = true
                                        }
                                    }
                                }
                            }
                        }
                        "video/avc" -> {
                            val vc = runCatching { info.getCapabilitiesForType(rawType)?.videoCapabilities }.getOrNull()
                            if (vc != null && (vc.isSizeSupported(3840, 2160) || vc.supportedWidths.upper >= 3840)) {
                                hwAvc4k = true
                            }
                        }
                        "video/dolby-vision" -> hwDolbyVision = true
                        "video/av01" -> hwAv1 = true
                    }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Hardware MediaCodecList inspection fallback: ${e.message}")
            hwHevc = true
        }

        return DeviceCodecCapabilities(
            hwHevc = hwHevc,
            hwHevcMain10 = hwHevcMain10,
            hwHevc4k = hwHevc4k,
            hwAvc4k = hwAvc4k,
            hwDolbyVision = hwDolbyVision,
            hwAv1 = hwAv1
        ).also { cachedCodecCapabilities = it }
    }

    fun buildDeviceCapabilitiesJson(
        context: Context,
        isCastActive: Boolean,
        lastMeasuredMbps: Double,
        videoCacheLimitBytes: Long = 0L
    ): String {
        val mbL = 1024L * 1024L
        val isTv = isTelevision(context)
        val totalRamBytes = try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem
        } catch (_: Throwable) {
            0L
        }
        val jvmMaxBytes = try {
            Runtime.getRuntime().maxMemory()
        } catch (_: Throwable) {
            0L
        }
        val freeDiskBytes = try {
            context.cacheDir.mkdirs()
            val stat = android.os.StatFs(context.cacheDir.absolutePath)
            val avail = stat.availableBytes
            if (avail > 0L) avail else context.cacheDir.usableSpace
        } catch (_: Throwable) {
            runCatching { context.cacheDir.usableSpace }.getOrDefault(0L)
        }
        val caps = inspectHardwareVideoCapabilities()
        val cleanMbps = if (lastMeasuredMbps.isFinite() && lastMeasuredMbps > 0.0) {
            Math.round(lastMeasuredMbps * 100.0) / 100.0
        } else {
            0.0
        }
        return JSONObject().apply {
            put("ramMB", (totalRamBytes / mbL).coerceAtLeast(0L))
            put("jvmMaxHeapMB", (jvmMaxBytes / mbL).coerceAtLeast(0L))
            put("freeDiskMB", (freeDiskBytes / mbL).coerceAtLeast(0L))
            if (videoCacheLimitBytes > 0L) {
                put("videoCacheLimitMB", videoCacheLimitBytes / mbL)
            }
            put("isTv", isTv)
            put("hwHevc", caps.hwHevc)
            put("hwHevcMain10", caps.hwHevcMain10)
            put("hw4k", caps.hw4k)
            put("hwHevc4k", caps.hwHevc4k)
            put("hwDolbyVision", caps.hwDolbyVision)
            put("hwAv1", caps.hwAv1)
            put("maxHwHeight", caps.maxHwHeight)
            put("isCastActive", isCastActive)
            put("lastMeasuredMbps", cleanMbps)
        }.toString()
    }

    @Volatile
    private var runtimeTelevisionDetected = false

    fun markTelevisionDetectedAtRuntime() {
        runtimeTelevisionDetected = true
    }

    internal fun resetRuntimeTelevisionForTesting() {
        runtimeTelevisionDetected = false
    }

    internal fun isTelevisionDevice(
        uiModeType: Int,
        hasLeanback: Boolean,
        hasTelevisionFeature: Boolean,
        hasTouchscreen: Boolean,
        runtimeDetected: Boolean = false
    ): Boolean {
        if (runtimeDetected) return true
        if (uiModeType == Configuration.UI_MODE_TYPE_TELEVISION) return true
        if (hasLeanback || hasTelevisionFeature) return true
        if (uiModeType == Configuration.UI_MODE_TYPE_WATCH || uiModeType == Configuration.UI_MODE_TYPE_CAR) {
            return false
        }
        // Non-touchscreen AOSP HDMI TV boxes often report UI_MODE_TYPE_NORMAL without FEATURE_LEANBACK
        return !hasTouchscreen
    }

    internal fun shouldUpgradeToTvModeOnDpad(
        isRemoteDpadKey: Boolean,
        isAlphabeticKeyboard: Boolean,
        hasTelephony: Boolean,
        isDedicatedRemoteDeviceName: Boolean = false
    ): Boolean {
        if (!isRemoteDpadKey) return false
        // Do not activate on-screen virtual keyboard mode when a physical Bluetooth/USB QWERTY keyboard is used on a tablet/phone
        if (isAlphabeticKeyboard && !isDedicatedRemoteDeviceName) return false
        // Upgrade non-telephony AOSP boxes (even if ROM falsely advertises FEATURE_TOUCHSCREEN)
        // or dedicated IR/HDMI-CEC/2.4GHz TV remote receivers on sloppy generic AOSP ROMs
        return !hasTelephony || isDedicatedRemoteDeviceName
    }

    fun isTelevision(context: Context): Boolean {
        if (runtimeTelevisionDetected) return true
        return try {
            val uiMode = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            val uiModeType = uiMode?.currentModeType ?: Configuration.UI_MODE_TYPE_NORMAL
            val pm = context.packageManager
            val hasLeanback = pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK) ||
                pm.hasSystemFeature("android.software.leanback_only")
            @Suppress("DEPRECATION")
            val hasTvFeature = pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEVISION)
            val hasTouchscreen = pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
            isTelevisionDevice(
                uiModeType = uiModeType,
                hasLeanback = hasLeanback,
                hasTelevisionFeature = hasTvFeature,
                hasTouchscreen = hasTouchscreen,
                runtimeDetected = runtimeTelevisionDetected
            )
        } catch (_: Throwable) {
            runtimeTelevisionDetected
        }
    }

    /**
     * Preserves `td.binlog*` (which stores Telegram's auth keys and DC session) while removing
     * bloated SQLite databases (`db.sqlite*`), native TDLib `.log` files, and legacy media subdirs
     * inside `filesDir/tdlib_data` (and `tdlib_data_alt`).
     *
     * Must only be called when TDLib has been configured with `useFileDatabase = false`,
     * `useChatInfoDatabase = false`, `useMessageDatabase = false` (so `db.sqlite` is not open).
     */
    fun cleanTdlibDatabaseBloat(filesDir: File): Long {
        var reclaimed = 0L
        for (dirName in listOf("tdlib_data", "tdlib_data_alt")) {
            val dbDir = File(filesDir, dirName)
            if (!dbDir.exists() || !dbDir.isDirectory) continue

            dbDir.listFiles()?.forEach { child ->
                val nameLower = child.name.lowercase(Locale.ROOT)
                if (child.isDirectory) {
                    if (nameLower in TDLIB_LEGACY_DATA_SUBDIRS) {
                        val sz = measureDirectoryBytes(child)
                        if (deleteRecursivelySafe(child)) {
                            reclaimed += sz
                        }
                    }
                } else {
                    val isProtectedAuthFile = nameLower.startsWith("td.binlog") ||
                        nameLower.contains("binlog") ||
                        nameLower.contains("auth") ||
                        nameLower.contains("key")
                    val isDisposableBloat = !isProtectedAuthFile && (
                        nameLower.startsWith("db.sqlite") ||
                            nameLower.endsWith(".sqlite") ||
                            nameLower.endsWith(".sqlite-wal") ||
                            nameLower.endsWith(".sqlite-shm") ||
                            nameLower.endsWith(".sqlite-journal") ||
                            nameLower.endsWith(".log") ||
                            nameLower.endsWith(".log.old")
                        )
                    if (isDisposableBloat) {
                        val len = child.length()
                        if (runCatching { child.delete() }.getOrDefault(false)) {
                            reclaimed += len
                        }
                    }
                }
            }
        }

        if (reclaimed > 0L) {
            Log.i(TAG, "🧹 Reclaimed ${reclaimed / 1024} KB of TDLib database/log bloat from tdlib_data")
        }
        return reclaimed
    }

    /**
     * Deletes only native TDLib log files (`tdlib.log`, `tdlib.log.old`) safe to remove even before `Ready`.
     */
    fun cleanTdlibLogFiles(filesDir: File): Long {
        var reclaimed = 0L
        for (dirName in listOf("tdlib_data", "tdlib_data_alt")) {
            val dbDir = File(filesDir, dirName)
            if (!dbDir.exists() || !dbDir.isDirectory) continue
            dbDir.listFiles()?.forEach { f ->
                val n = f.name.lowercase(Locale.ROOT)
                if (f.isFile && (n == "tdlib.log" || n == "tdlib.log.old" || n.endsWith(".log"))) {
                    val len = f.length()
                    if (runCatching { f.delete() }.getOrDefault(false)) {
                        reclaimed += len
                    }
                }
            }
        }
        return reclaimed
    }

    /**
     * Wipes all downloaded chunks, thumbnails, avatars, stickers, and temporary files inside
     * `cacheDir/tdlib_files` while strictly keeping the directory skeleton required by TDLib C++.
     */
    fun cleanTdlibTempFiles(cacheDir: File): Long {
        val cacheBase = File(cacheDir, "tdlib_files")
        var reclaimed = 0L
        if (cacheBase.exists() && cacheBase.isDirectory) {
            cacheBase.listFiles()?.forEach { child ->
                if (child.isDirectory) {
                    reclaimed += clearDirectoryContents(child)
                    if (child.name !in TDLIB_REQUIRED_CACHE_SUBDIRS) {
                        runCatching { child.delete() }
                    }
                } else {
                    val len = child.length()
                    if (runCatching { child.delete() }.getOrDefault(false)) {
                        reclaimed += len
                    }
                }
            }
        }
        ensureTdlibCacheSkeleton(cacheBase)
        if (reclaimed > 0L) {
            Log.i(TAG, "🧹 Purged ${reclaimed / 1024} KB from tdlib_files cache")
        }
        return reclaimed
    }

    fun ensureTdlibCacheSkeleton(cacheBase: File) {
        try {
            if (!cacheBase.exists()) cacheBase.mkdirs()
            cacheBase.setReadable(true, true)
            cacheBase.setWritable(true, true)
            cacheBase.setExecutable(true, true)
            for (sub in TDLIB_REQUIRED_CACHE_SUBDIRS) {
                val d = File(cacheBase, sub)
                if (!d.exists()) d.mkdirs()
                d.setReadable(true, true)
                d.setWritable(true, true)
                d.setExecutable(true, true)
            }
        } catch (_: Throwable) {}
    }

    /**
     * Removes leftover OTA `.apk` packages, sent/stale crash report `.txt` files, and oversized
     * image disk caches inside `cacheDir` (plus stale external `Downloads/cineflix_update.apk`).
     */
    fun cleanEphemeralCacheArtifacts(
        cacheDir: File,
        maxCrashReportAgeMs: Long = 5L * 60_000L,
        maxOtaApkAgeMs: Long = 20L * 60_000L,
        nowMs: Long = System.currentTimeMillis(),
        externalDownloadsDir: File? = null,
        externalCacheDir: File? = null
    ): Long {
        var reclaimed = 0L
        if (!cacheDir.exists()) return 0L

        // 1. Leftover OTA update APKs in cacheDir
        cacheDir.listFiles()?.forEach { child ->
            val nameLower = child.name.lowercase(Locale.ROOT)
            if (child.isFile && nameLower.endsWith(".apk")) {
                val age = nowMs - child.lastModified()
                if (maxOtaApkAgeMs <= 0L || age >= maxOtaApkAgeMs) {
                    val len = child.length()
                    if (runCatching { child.delete() }.getOrDefault(false)) {
                        reclaimed += len
                    }
                }
            } else if (child.isDirectory && (nameLower == "image_cache" || nameLower.contains("okhttp"))) {
                val dirSize = measureDirectoryBytes(child)
                if (maxOtaApkAgeMs <= 0L || dirSize > IMAGE_DISK_CACHE_CAP_BYTES) {
                    reclaimed += clearDirectoryContents(child)
                }
            }
        }

        // 2. Diagnostic crash_reports/*.txt
        val crashDir = File(cacheDir, "crash_reports")
        if (crashDir.exists() && crashDir.isDirectory) {
            crashDir.listFiles()?.forEach { report ->
                if (report.isFile) {
                    val age = nowMs - report.lastModified()
                    if (maxCrashReportAgeMs <= 0L || age >= maxCrashReportAgeMs) {
                        val len = report.length()
                        if (runCatching { report.delete() }.getOrDefault(false)) {
                            reclaimed += len
                        }
                    }
                }
            }
        }

        // 3. Best-effort cleanup of stale cineflix_update*.apk in app-scoped Downloads, legacy externalCacheDir, & public Downloads
        val candidateDownloadDirs = buildList {
            if (externalDownloadsDir != null) add(externalDownloadsDir)
            if (externalCacheDir != null && externalCacheDir != externalDownloadsDir) add(externalCacheDir)
            try {
                val pubDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (pubDownloads != null && pubDownloads != externalDownloadsDir && pubDownloads != externalCacheDir) add(pubDownloads)
            } catch (_: Throwable) {}
        }
        for (dlDir in candidateDownloadDirs) {
            try {
                if (!dlDir.exists() || !dlDir.isDirectory) continue
                dlDir.listFiles()?.forEach { f ->
                    val nl = f.name.lowercase(Locale.ROOT)
                    val isOtaApk = f.isFile && nl.endsWith(".apk") &&
                        (nl.startsWith("cineflix_update") || dlDir == externalCacheDir)
                    if (isOtaApk) {
                        if (maxOtaApkAgeMs <= 0L || (nowMs - f.lastModified()) >= maxOtaApkAgeMs) {
                            val len = f.length()
                            if (runCatching { f.delete() }.getOrDefault(false)) {
                                reclaimed += len
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}
        }

        if (reclaimed > 0L) {
            Log.i(TAG, "🧹 Reclaimed ${reclaimed / 1024} KB of ephemeral APK/log/image cache artifacts")
        }
        return reclaimed
    }

    @Volatile
    private var appContext: Context? = null

    /** Registers the application Context so legacy API 21–25 HTTPS connections can load bundled ISRG roots. */
    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    /**
     * Resolves the app's root data directory safely across API 21–35 (`Context.getDataDir()` was
     * introduced in Android 7.0 / API 24 and throws `NoSuchMethodError` on Fire OS 5 / Android 5.1).
     */
    fun resolveAppDataDir(context: Context): File {
        val appCtx = context.applicationContext ?: context
        if (appContext == null) appContext = appCtx
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { appCtx.dataDir }.getOrNull()?.let { return it }
        }
        return appCtx.filesDir.parentFile ?: appCtx.filesDir
    }

    /**
     * Opens an HTTP/HTTPS connection compatible with older Android 5-7 TV boxes (including Fire OS 5 & 6)
     * whose system trust store lacks ISRG Root X1/X2 Let's Encrypt roots, using [LegacyTlsSupport]'s
     * verified System + ISRG trust store and standard strict hostname verification (zero trust-all bypass).
     */
    fun openCompatUrlConnection(urlStr: String, context: Context? = appContext): java.net.HttpURLConnection {
        val conn = java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection
        if (conn is javax.net.ssl.HttpsURLConnection && Build.VERSION.SDK_INT <= Build.VERSION_CODES.N_MR1) {
            val ctx = context ?: appContext
            if (ctx != null) {
                LegacyTlsSupport.getOrCreateSslBundle(ctx)?.let { (factory, _) ->
                    conn.sslSocketFactory = factory
                }
            }
        }
        return conn
    }

    private fun getWebViewDisposableDirs(dataDir: File, cacheDir: File): List<File> {
        val webViewRoot = File(dataDir, "app_webview")
        val defaultProfile = File(webViewRoot, "Default")
        return listOf(
            File(cacheDir, "WebView"),
            File(cacheDir, "org.chromium.android_webview"),
            File(webViewRoot, "Cache"),
            File(webViewRoot, "GPUCache"),
            File(webViewRoot, "Code Cache"),
            File(webViewRoot, "GrShaderCache"),
            File(webViewRoot, "GraphiteDawnCache"),
            File(webViewRoot, "Crashpad"),
            File(webViewRoot, "BrowserMetrics"),
            File(defaultProfile, "Cache"),
            File(defaultProfile, "Media Cache"),
            File(defaultProfile, "Code Cache"),
            File(defaultProfile, "GPUCache"),
            File(defaultProfile, "DawnCache"),
            File(defaultProfile, "DawnGraphiteCache"),
            File(defaultProfile, "DawnWebGPUCache"),
            File(defaultProfile, "Shared Dictionary"),
            File(defaultProfile, "blob_storage"),
            File(defaultProfile, "File System"),
            File(defaultProfile, "Service Worker/CacheStorage"),
            File(defaultProfile, "Service Worker/ScriptCache")
        )
    }

    /**
     * Detached Crashpad minidump folders that do NOT hold Chromium `SimpleCache` index locks or
     * `mmap`ped shader/histogram pages, making them safe to delete on `Dispatchers.IO` even while
     * `WebView` is active.
     */
    private fun getWebViewSafeDetachedDirsWhileActive(dataDir: File): List<File> {
        val crashpadRoot = File(File(dataDir, "app_webview"), "Crashpad")
        return listOf(
            File(crashpadRoot, "completed"),
            File(crashpadRoot, "pending"),
            File(crashpadRoot, "new"),
            File(crashpadRoot, "attachments")
        )
    }

    /**
     * Atomically `O(1)`-renames (`File.renameTo`) disposable WebView cache directories into an
     * unreferenced staging trash folder inside [cacheDir] BEFORE `WebView(context)` is first
     * instantiated in the process (0 open Chromium FDs, `< 1 ms` on main thread), allowing
     * [cleanStagedWebViewTrash] to delete the files asynchronously on `Dispatchers.IO` with zero
     * `SimpleCache` race conditions.
     *
     * NEVER touches `Local Storage`, `Cookies`, `IndexedDB`, or `Session Storage`.
     */
    fun stageWebViewCachesForAsyncDeletion(dataDir: File, cacheDir: File): Boolean {
        if (isWebViewInitializedInProcess()) {
            Log.w(TAG, "stageWebViewCachesForAsyncDeletion skipped: WebView already initialized in process")
            return false
        }
        val stamp = System.nanoTime()
        // Keep each staged rename inside its own Android installd quota root (dataDir vs cacheDir)
        // because ext4/f2fs project quotas reject cross-project directory rename() with -EXDEV!
        val dataTrashBatch = File(dataDir, "$WEBVIEW_TRASH_PREFIX$stamp")
        val cacheTrashBatch = File(cacheDir, "$WEBVIEW_TRASH_PREFIX$stamp")
        val cacheRootPath = runCatching { cacheDir.canonicalPath }.getOrElse { cacheDir.absolutePath }
        var movedOrClearedAny = false
        try {
            val webViewRoot = File(dataDir, "app_webview")
            val spareMetricsFile = File(webViewRoot, "BrowserMetrics-spare.pma")
            val dirs = getWebViewDisposableDirs(dataDir, cacheDir)
            for ((idx, dir) in dirs.withIndex()) {
                if (!dir.exists()) continue
                val dirPath = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
                val targetBatch = if (dirPath.startsWith(cacheRootPath)) cacheTrashBatch else dataTrashBatch
                if (!targetBatch.exists()) targetBatch.mkdirs()
                val dest = File(targetBatch, "d_$idx")
                if (runCatching { dir.renameTo(dest) }.getOrDefault(false)) {
                    movedOrClearedAny = true
                } else if (!isWebViewInitializedInProcess()) {
                    // Safe fallback before WebView(context) opens any FDs if a ROM/filesystem refuses rename
                    if (clearDirectoryContents(dir) > 0L || deleteRecursivelySafe(dir)) {
                        movedOrClearedAny = true
                    }
                }
            }
            if (spareMetricsFile.isFile) {
                if (!dataTrashBatch.exists()) dataTrashBatch.mkdirs()
                val destMetrics = File(dataTrashBatch, "BrowserMetrics-spare.pma")
                if (runCatching { spareMetricsFile.renameTo(destMetrics) }.getOrDefault(false)) {
                    movedOrClearedAny = true
                } else if (!isWebViewInitializedInProcess() && runCatching { spareMetricsFile.delete() }.getOrDefault(false)) {
                    movedOrClearedAny = true
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "stageWebViewCachesForAsyncDeletion warning: ${e.message}")
        }
        return movedOrClearedAny
    }

    /**
     * Deletes any unreferenced `webview_trash_*` directories previously staged by
     * [stageWebViewCachesForAsyncDeletion] in [cacheDir] and/or [dataDir].
     * Safe to run at any time on `Dispatchers.IO`.
     */
    fun cleanStagedWebViewTrash(cacheDir: File, dataDir: File? = null): Long {
        var freed = 0L
        val roots = buildList {
            add(cacheDir)
            if (dataDir != null && dataDir.absolutePath != cacheDir.absolutePath) {
                add(dataDir)
            }
        }
        for (root in roots) {
            if (!root.exists() || !root.isDirectory) continue
            root.listFiles()?.forEach { child ->
                if (child.name.startsWith(WEBVIEW_TRASH_PREFIX)) {
                    val sz = measureDirectoryBytes(child)
                    if (deleteRecursivelySafe(child)) {
                        freed += sz
                    }
                }
            }
        }
        return freed
    }

    fun measureWebViewDisposableCacheBytes(dataDir: File, cacheDir: File): Long {
        val webViewRoot = File(dataDir, "app_webview")
        val spareMetricsFile = File(webViewRoot, "BrowserMetrics-spare.pma")
        var total = if (spareMetricsFile.isFile) spareMetricsFile.length().coerceAtLeast(0L) else 0L
        for (dir in getWebViewDisposableDirs(dataDir, cacheDir)) {
            if (dir.exists()) {
                total += measureDirectoryBytes(dir)
            }
        }
        return total
    }

    /**
     * Fast pre-WebView check invoked on cold process boot BEFORE `WebView(context)` opens any
     * `SimpleCache` / `Code Cache` / `GPUCache` descriptors, short-circuiting as soon as
     * cumulative bytes exceed [maxCacheBytes] to minimize main-thread cold-start I/O.
     */
    fun shouldStagePreWebViewPurge(dataDir: File, cacheDir: File, maxCacheBytes: Long): Boolean {
        if (isWebViewInitializedInProcess() || maxCacheBytes <= 0L) return false
        val webViewRoot = File(dataDir, "app_webview")
        val spareMetricsFile = File(webViewRoot, "BrowserMetrics-spare.pma")
        var running = if (spareMetricsFile.isFile) measurePhysicalOrLogicalFileBytes(spareMetricsFile) else 0L
        if (running > maxCacheBytes) return true

        val stack = ArrayDeque<File>()
        for (dir in getWebViewDisposableDirs(dataDir, cacheDir)) {
            if (dir.exists()) stack.addLast(dir)
        }
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            if (cur.isFile) {
                running += measurePhysicalOrLogicalFileBytes(cur)
                if (running > maxCacheBytes) return true
                continue
            }
            val children = try { cur.listFiles() } catch (_: Throwable) { null } ?: continue
            for (c in children) {
                if (c.isDirectory) {
                    stack.addLast(c)
                } else {
                    running += measurePhysicalOrLogicalFileBytes(c)
                    if (running > maxCacheBytes) return true
                }
            }
        }
        return false
    }

    /**
     * Checks Chromium WebView's disposable HTTP/Code/GPU/Blob/Crashpad/OPFS/ServiceWorker caches and
     * enforces [maxCacheBytes] (or unconditionally if `maxCacheBytes <= 0L`).
     *
     *  - When [isWebViewActive] is `false` (before `WebView` is initialized in this process), clears
     *    all disposable cache directories on disk directly.
     *  - When [isWebViewActive] is `true` (Chromium already holds open `SimpleCache` / `mmap` FDs),
     *    NEVER unlinks live `Cache`, `Code Cache`, `GPUCache`, `DawnCache`, or `BrowserMetrics` files
     *    under Chromium; instead sweeps only detached `Crashpad` dumps + staged `webview_trash_*` and
     *    returns `wasOverQuota = true` so the caller purges HTTP/RAM cache safely via
     *    `webView.clearCache(true)` on the UI thread (and flags cold-boot staging if needed).
     *
     * NEVER touches `Local Storage`, `Cookies`, `IndexedDB`, or `Session Storage`.
     *
     * @return Pair(wasOverQuota, bytesReclaimedDirectlyOnDisk)
     */
    fun enforceWebViewCacheQuota(
        dataDir: File,
        cacheDir: File,
        maxCacheBytes: Long,
        isWebViewActive: Boolean = isWebViewInitializedInProcess()
    ): Pair<Boolean, Long> {
        val trashFreed = cleanStagedWebViewTrash(cacheDir, dataDir)
        val currentBytes = measureWebViewDisposableCacheBytes(dataDir, cacheDir)
        if (maxCacheBytes > 0L && currentBytes <= maxCacheBytes) {
            return Pair(false, trashFreed)
        }

        var reclaimed = trashFreed
        if (isWebViewActive) {
            for (safeDir in getWebViewSafeDetachedDirsWhileActive(dataDir)) {
                if (safeDir.exists() && safeDir.isDirectory) {
                    reclaimed += clearDirectoryContents(safeDir)
                }
            }
            Log.i(
                TAG,
                "🧹 WebView disposable cache over quota (${currentBytes / (1024 * 1024)}MB > ${maxCacheBytes / (1024 * 1024)}MB) " +
                    "while WebView active: delegating HTTP cache purge to WebView.clearCache(true) on UI thread (detachedFreed=${reclaimed / 1024}KB)"
            )
            return Pair(true, reclaimed)
        }

        val webViewRoot = File(dataDir, "app_webview")
        val spareMetricsFile = File(webViewRoot, "BrowserMetrics-spare.pma")
        if (spareMetricsFile.isFile) {
            val sz = spareMetricsFile.length().coerceAtLeast(0L)
            if (runCatching { spareMetricsFile.delete() }.getOrDefault(false)) {
                reclaimed += sz
            }
        }
        for (dir in getWebViewDisposableDirs(dataDir, cacheDir)) {
            if (dir.exists() && dir.isDirectory) {
                reclaimed += clearDirectoryContents(dir)
            }
        }
        Log.i(
            TAG,
            "🧹 WebView disposable cache exceeded quota (${currentBytes / (1024 * 1024)}MB > ${maxCacheBytes / (1024 * 1024)}MB): " +
                "reclaimed ${reclaimed / (1024 * 1024)}MB"
        )
        return Pair(true, reclaimed)
    }

    fun measureAppStorageBytes(dataDir: File, cacheDir: File): StorageReport {
        val tdlibDataDir = File(dataDir, "files/tdlib_data")
        val tdlibDataAltDir = File(dataDir, "files/tdlib_data_alt")
        val tdlibCacheDir = File(cacheDir, "tdlib_files")
        val webViewRoot = File(dataDir, "app_webview")
        val spareMetricsFile = File(webViewRoot, "BrowserMetrics-spare.pma")
        val spareMetricsBytes = if (spareMetricsFile.isFile) measurePhysicalOrLogicalFileBytes(spareMetricsFile) else 0L

        val tdlibDataBytes = measureDirectoryAllocatedBytes(tdlibDataDir) + measureDirectoryAllocatedBytes(tdlibDataAltDir)
        val tdlibCacheBytes = measureDirectoryAllocatedBytes(tdlibCacheDir)

        val disposableDirs = getWebViewDisposableDirs(dataDir, cacheDir)
        var webViewDisposableBytes = spareMetricsBytes
        for (d in disposableDirs) {
            webViewDisposableBytes += measureDirectoryAllocatedBytes(d)
        }
        val stagedCacheTrashBytes = cacheDir.listFiles()
            ?.filter { it.name.startsWith(WEBVIEW_TRASH_PREFIX) }
            ?.sumOf { measureDirectoryAllocatedBytes(it) }
            ?: 0L
        val stagedDataTrashBytes = if (dataDir.absolutePath != cacheDir.absolutePath) {
            dataDir.listFiles()
                ?.filter { it.name.startsWith(WEBVIEW_TRASH_PREFIX) }
                ?.sumOf { measureDirectoryAllocatedBytes(it) }
                ?: 0L
        } else {
            0L
        }
        webViewDisposableBytes += stagedCacheTrashBytes + stagedDataTrashBytes

        val totalWebViewRoot = measureDirectoryAllocatedBytes(webViewRoot)
        val disposableInsideRoot = spareMetricsBytes + disposableDirs
            .filter { it.absolutePath.startsWith(webViewRoot.absolutePath) }
            .sumOf { measureDirectoryAllocatedBytes(it) }
        val webViewPersistentBytes = (totalWebViewRoot - disposableInsideRoot).coerceAtLeast(0L)

        val cacheWebViewPortion = stagedCacheTrashBytes + disposableDirs
            .filter { it.absolutePath.startsWith(cacheDir.absolutePath) }
            .sumOf { measureDirectoryAllocatedBytes(it) }
        val nonTdlibCacheDirBytes = (measureDirectoryAllocatedBytes(cacheDir) - tdlibCacheBytes - cacheWebViewPortion)
            .coerceAtLeast(0L)
        val extraAppDirsBytes = measureDirectoryAllocatedBytes(File(dataDir, "code_cache")) +
            measureDirectoryAllocatedBytes(File(dataDir, "databases")) +
            measureDirectoryAllocatedBytes(File(dataDir, "no_backup"))
        val otherCacheBytes = nonTdlibCacheDirBytes + extraAppDirsBytes

        return StorageReport(
            tdlibDataBytes = tdlibDataBytes,
            tdlibCacheBytes = tdlibCacheBytes,
            webViewDisposableCacheBytes = webViewDisposableBytes,
            webViewPersistentBytes = webViewPersistentBytes,
            otherCacheBytes = otherCacheBytes
        )
    }

    /**
     * JavaScript snippet injected into the Android WebView to:
     *  1. Prevent LevelDB write amplification in `cineflix_storage` IndexedDB by skipping redundant
     *     `>3 MB` `store.put()` writes ONLY when the full character-level FNV-1a catalog digest
     *     (including string IDs, ISO `updated_at`, titles, posters, and `_alt_search_titles`) matches.
     *  2. Unregister unused Service Workers (`/sw.js` is only needed for browser GramJS streaming,
     *     never on native Android where `LocalStreamServer` streams directly).
     *  3. Purge all `CacheStorage` (`window.caches`) buckets and OPFS ROM blobs (when [forceCompactIdb]).
     *  4. Evict unused `GramJs:apiCache` (~1.5 MB), expired/oldest-`ts` `tmdb_*` entries (>80 LRU cap,
     *     guarded continuously at runtime), and obsolete `v1`/`v2`/`v3` catalog keys in BOTH
     *     `localStorage` and `cineflix_storage` IndexedDB while keeping `v4` movies, `v3` series,
     *     user credentials, profiles, favorites, and progress intact.
     *  5. Release Cinema Room `_labBlockCache` RAM buffers upon `CineStream.stop()`, including when
     *     `/cine/stream.bundle.js` is lazy-loaded later via dynamic `import()`.
     */
    fun buildWebViewStorageHygieneJs(forceCompactIdb: Boolean = false): String {
        val forceFlag = if (forceCompactIdb) "true" else "false"
        return """
            (function() {
                try {
                    if (!window.__cfIdbDedupInstalled && window.IDBObjectStore && window.IDBObjectStore.prototype) {
                        window.__cfIdbDedupInstalled = true;
                        window.__cfIdbConfirmedSig = window.__cfIdbConfirmedSig || {};
                        var origGet = window.IDBObjectStore.prototype.get;
                        var origPut = window.IDBObjectStore.prototype.put;
                        var origDel = window.IDBObjectStore.prototype.delete;
                        var origCount = window.IDBObjectStore.prototype.count;
                        function isTrackedCatalogKey(k) {
                            return typeof k === 'string' && (
                                k.indexOf('cineflix_movies_cache') === 0 ||
                                k.indexOf('cineflix_catalog_cache') === 0
                            );
                        }
                        function hashVal(h, val) {
                            if (val === null || val === undefined || val === '') return h;
                            if (typeof val === 'number') return Math.imul(h ^ (val | 0), 16777619) >>> 0;
                            var s = typeof val === 'string' ? val : String(val);
                            var len = s.length;
                            h = Math.imul(h ^ len, 16777619) >>> 0;
                            var c = 0;
                            while (c + 3 < len) {
                                var w = (s.charCodeAt(c) << 24) ^ (s.charCodeAt(c + 1) << 16) ^ (s.charCodeAt(c + 2) << 8) ^ s.charCodeAt(c + 3);
                                h = Math.imul(h ^ w, 16777619) >>> 0;
                                c += 4;
                            }
                            while (c < len) {
                                h = Math.imul(h ^ s.charCodeAt(c), 16777619) >>> 0;
                                c++;
                            }
                            return h;
                        }
                        function computeCatalogSig(arr) {
                            if (!Array.isArray(arr) || arr.length === 0) return '';
                            var h = 2166136261 >>> 0;
                            for (var i = 0; i < arr.length; i++) {
                                var it = arr[i];
                                if (!it) continue;
                                h = hashVal(h, it.id);
                                h = hashVal(h, it.updated_at || it.date || it.created_at);
                                h = hashVal(h, it.title);
                                h = hashVal(h, it.search_title || it.payload);
                                h = hashVal(h, it.tmdb_id);
                                h = hashVal(h, it.tmdb_poster);
                                var metaNum = ((Number(it.year || 0) | 0) << 16) ^
                                    ((Number(it.episodes_count || 0) | 0) << 4) ^
                                    ((Number(it.seasons_count || 0) | 0) << 1) ^
                                    (it.is_estreno ? 1 : 0);
                                h = Math.imul(h ^ metaNum, 16777619) >>> 0;
                                if (Array.isArray(it._alt_search_titles) && it._alt_search_titles.length > 0) {
                                    for (var a = 0; a < it._alt_search_titles.length; a++) {
                                        h = hashVal(h, it._alt_search_titles[a]);
                                    }
                                }
                            }
                            var firstId = arr[0] && arr[0].id != null ? String(arr[0].id) : '';
                            var lastId = arr[arr.length - 1] && arr[arr.length - 1].id != null ? String(arr[arr.length - 1].id) : '';
                            return arr.length + ':' + firstId + ':' + lastId + ':' + h.toString(16);
                        }
                        window.IDBObjectStore.prototype.get = function(key) {
                            var req = origGet.apply(this, arguments);
                            if (this && this.name === 'cache' && isTrackedCatalogKey(key)) {
                                req.addEventListener('success', function() {
                                    try {
                                        var sig = computeCatalogSig(req.result);
                                        if (sig) window.__cfIdbConfirmedSig[key] = sig;
                                    } catch (_) {}
                                });
                            }
                            return req;
                        };
                        window.IDBObjectStore.prototype.put = function(value, key) {
                            if (this && this.name === 'cache' && isTrackedCatalogKey(key) && Array.isArray(value) && value.length > 0) {
                                var newSig = computeCatalogSig(value);
                                if (newSig && !$forceFlag && window.__cfIdbConfirmedSig[key] === newSig && typeof origCount === 'function') {
                                    return origCount.call(this, '__cf_noop__');
                                }
                                var putReq = origPut.apply(this, arguments);
                                if (newSig) {
                                    putReq.addEventListener('success', function() {
                                        window.__cfIdbConfirmedSig[key] = newSig;
                                    });
                                }
                                return putReq;
                            }
                            return origPut.apply(this, arguments);
                        };
                        window.IDBObjectStore.prototype.delete = function(key) {
                            if (this && this.name === 'cache' && typeof key === 'string' && window.__cfIdbConfirmedSig) {
                                delete window.__cfIdbConfirmedSig[key];
                            }
                            return origDel.apply(this, arguments);
                        };
                    }
                } catch (_) {}
                function hookCineStreamObj(cs) {
                    try {
                        if (cs && typeof cs.stop === 'function' && !cs.stop.__cfMemHooked) {
                            var origStop = cs.stop;
                            var wrappedStop = function() {
                                try {
                                    if (window._lastActiveStreamInfo && typeof window._lastActiveStreamInfo.releaseMemory === 'function') {
                                        window._lastActiveStreamInfo.releaseMemory();
                                    }
                                } catch (_) {}
                                return origStop.apply(this, arguments);
                            };
                            wrappedStop.__cfMemHooked = true;
                            cs.stop = wrappedStop;
                        }
                    } catch (_) {}
                }
                try {
                    if (window.CineStream) {
                        hookCineStreamObj(window.CineStream);
                    }
                    if (!window.__cfCineStreamPropHooked) {
                        window.__cfCineStreamPropHooked = true;
                        var _csVal = window.CineStream;
                        Object.defineProperty(window, 'CineStream', {
                            configurable: true,
                            enumerable: true,
                            get: function() { return _csVal; },
                            set: function(v) {
                                _csVal = v;
                                hookCineStreamObj(v);
                            }
                        });
                    }
                } catch (_) {}
                function trimTmdbLocalStorage(maxKeys) {
                    if (!window.localStorage) return;
                    var nowMs = Date.now();
                    var ttlMs = 604800000;
                    var entries = [];
                    var expiredKeys = [];
                    var tsRe = /"ts"\s*:\s*(\d+)/;
                    for (var ti = 0; ti < window.localStorage.length; ti++) {
                        var lk = window.localStorage.key(ti);
                        if (!lk || lk.indexOf('tmdb_') !== 0) continue;
                        var raw = null;
                        try { raw = window.localStorage.getItem(lk); } catch (_) {}
                        var m = raw ? tsRe.exec(raw) : null;
                        var ts = m ? Number(m[1]) : 0;
                        if (!ts || (nowMs - ts) > ttlMs) {
                            expiredKeys.push(lk);
                        } else {
                            entries.push({ k: lk, ts: ts });
                        }
                    }
                    for (var eIdx = 0; eIdx < expiredKeys.length; eIdx++) {
                        try { window.localStorage.removeItem(expiredKeys[eIdx]); } catch (_) {}
                    }
                    if (entries.length > maxKeys) {
                        entries.sort(function(a, b) { return a.ts - b.ts; });
                        var toDrop = entries.length - maxKeys;
                        for (var td = 0; td < toDrop; td++) {
                            try { window.localStorage.removeItem(entries[td].k); } catch (_) {}
                        }
                    }
                }
                try {
                    if (!window.__cfLsSetGuardInstalled && window.Storage && window.Storage.prototype && window.localStorage) {
                        window.__cfLsSetGuardInstalled = true;
                        var origSetItem = window.Storage.prototype.setItem;
                        var tmdbWrites = 0;
                        window.Storage.prototype.setItem = function(k, v) {
                            if (this === window.localStorage && typeof k === 'string') {
                                if (k === 'GramJs:apiCache') return;
                                if (k.indexOf('tmdb_') === 0) {
                                    tmdbWrites++;
                                    if (tmdbWrites >= 25) {
                                        tmdbWrites = 0;
                                        try { trimTmdbLocalStorage(80); } catch (_) {}
                                    }
                                }
                            }
                            try {
                                return origSetItem.apply(this, arguments);
                            } catch (err) {
                                if (this === window.localStorage) {
                                    try { window.localStorage.removeItem('GramJs:apiCache'); trimTmdbLocalStorage(40); } catch (_) {}
                                    return origSetItem.apply(this, arguments);
                                }
                                throw err;
                            }
                        };
                    }
                } catch (_) {}
                if (window.__cfNativeStorageHygieneRan && !$forceFlag) return;
                window.__cfNativeStorageHygieneRan = true;
                var staleKeys = [
                    'cineflix_movies_cache', 'cineflix_movies_cache_v1', 'cineflix_movies_cache_v2', 'cineflix_movies_cache_v3',
                    'cineflix_movies_cache_v1_kids', 'cineflix_movies_cache_v2_kids', 'cineflix_movies_cache_v3_kids',
                    'cineflix_catalog_cache', 'cineflix_catalog_cache_v1', 'cineflix_catalog_cache_v2',
                    'cineflix_catalog_cache_v1_kids', 'cineflix_catalog_cache_v2_kids'
                ];
                try {
                    if (window.localStorage) {
                        try { window.localStorage.removeItem('GramJs:apiCache'); } catch (_) {}
                        for (var lsIdx = 0; lsIdx < staleKeys.length; lsIdx++) {
                            try { window.localStorage.removeItem(staleKeys[lsIdx]); } catch (_) {}
                        }
                        trimTmdbLocalStorage($forceFlag ? 40 : 80);
                    }
                } catch (_) {}
                try {
                    if (navigator.serviceWorker && typeof navigator.serviceWorker.getRegistrations === 'function') {
                        navigator.serviceWorker.getRegistrations().then(function(regs) {
                            for (var i = 0; i < regs.length; i++) {
                                try { regs[i].unregister(); } catch (_) {}
                            }
                        }).catch(function(){});
                    }
                } catch (_) {}
                try {
                    if (window.caches && typeof window.caches.keys === 'function') {
                        window.caches.keys().then(function(keys) {
                            for (var k = 0; k < keys.length; k++) {
                                try { window.caches.delete(keys[k]); } catch (_) {}
                            }
                        }).catch(function(){});
                    }
                } catch (_) {}
                try {
                    if ($forceFlag && navigator.storage && typeof navigator.storage.getDirectory === 'function') {
                        navigator.storage.getDirectory().then(function(root) {
                            if (root && typeof root.keys === 'function') {
                                var it = root.keys();
                                function step() {
                                    it.next().then(function(r) {
                                        if (r.done) return;
                                        try { root.removeEntry(r.value, { recursive: true }).catch(function(){}); } catch (_) {}
                                        step();
                                    }).catch(function(){});
                                }
                                step();
                            }
                        }).catch(function(){});
                    }
                } catch (_) {}
                try {
                    if (window.indexedDB) {
                        var staleEmulatorDbs = ['RetroArch', 'emularity', 'dosbox', 'js-dos', 'idbfs', '/home/web_user/retroarch/userdata'];
                        for (var d = 0; d < staleEmulatorDbs.length; d++) {
                            try { window.indexedDB.deleteDatabase(staleEmulatorDbs[d]); } catch (_) {}
                        }
                        var pruneCineflixIdb = function() {
                            var openReq = window.indexedDB.open('cineflix_storage', 1);
                            openReq.onsuccess = function() {
                                try {
                                    var db = openReq.result;
                                    if (!db.objectStoreNames.contains('cache')) { db.close(); return; }
                                    var tx = db.transaction('cache', 'readwrite');
                                    var store = tx.objectStore('cache');
                                    for (var s = 0; s < staleKeys.length; s++) {
                                        try { store.delete(staleKeys[s]); } catch (_) {}
                                    }
                                    if ($forceFlag) {
                                        var kidsActive = !!(window.cineflixEnhancements && typeof window.cineflixEnhancements.isKidsActive === 'function' && window.cineflixEnhancements.isKidsActive());
                                        if (!kidsActive) {
                                            try { store.delete('cineflix_movies_cache_v4_kids'); } catch (_) {}
                                            try { store.delete('cineflix_catalog_cache_v3_kids'); } catch (_) {}
                                        }
                                    }
                                    tx.oncomplete = function() { try { db.close(); } catch (_) {} };
                                    tx.onerror = function() { try { db.close(); } catch (_) {} };
                                } catch (_) {}
                            };
                        };
                        if (typeof window.indexedDB.databases === 'function') {
                            window.indexedDB.databases().then(function(dbs) {
                                if (!dbs) return;
                                var hasCineflixDb = false;
                                for (var j = 0; j < dbs.length; j++) {
                                    var name = dbs[j] && dbs[j].name ? String(dbs[j].name) : '';
                                    if (name === 'cineflix_storage') {
                                        hasCineflixDb = true;
                                    } else if (name && /retroarch|emulator|emularity|dosbox|jsdos|scummvm|opfs/i.test(name)) {
                                        try { window.indexedDB.deleteDatabase(name); } catch (_) {}
                                    }
                                }
                                if (hasCineflixDb) pruneCineflixIdb();
                            }).catch(function(){});
                        } else if (localStorage.getItem('user_phone') || localStorage.getItem('cineflix_current_phone')) {
                            pruneCineflixIdb();
                        }
                    }
                } catch (_) {}
            })();
        """.trimIndent()
    }

    internal fun measurePhysicalOrLogicalFileBytes(file: File): Long {
        val logical = file.length().coerceAtLeast(0L)
        if (logical == 0L) return 0L
        return try {
            val stat = android.system.Os.stat(file.absolutePath)
            if (stat != null && stat.st_size > 0L) {
                (stat.st_blocks * 512L).coerceAtLeast(0L)
            } else {
                logical
            }
        } catch (_: Throwable) {
            logical
        }
    }

    fun measureDirectoryAllocatedBytes(root: File): Long {
        if (!root.exists()) return 0L
        if (root.isFile) return measurePhysicalOrLogicalFileBytes(root)
        var sum = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val children = try { cur.listFiles() } catch (_: Throwable) { null } ?: continue
            for (c in children) {
                if (c.isDirectory) {
                    stack.addLast(c)
                } else {
                    sum += measurePhysicalOrLogicalFileBytes(c)
                }
            }
        }
        return sum
    }

    fun measureDirectoryBytes(root: File): Long {
        if (!root.exists()) return 0L
        if (root.isFile) return root.length().coerceAtLeast(0L)
        var sum = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val children = try { cur.listFiles() } catch (_: Throwable) { null } ?: continue
            for (c in children) {
                if (c.isDirectory) {
                    stack.addLast(c)
                } else {
                    sum += c.length().coerceAtLeast(0L)
                }
            }
        }
        return sum
    }

    private fun clearDirectoryContents(dir: File): Long {
        if (!dir.exists() || !dir.isDirectory) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { child ->
            val sz = measureDirectoryBytes(child)
            if (deleteRecursivelySafe(child)) {
                freed += sz
            }
        }
        return freed
    }

    private fun deleteRecursivelySafe(target: File): Boolean {
        if (!target.exists()) return true
        if (target.isDirectory) {
            target.listFiles()?.forEach { child ->
                deleteRecursivelySafe(child)
            }
        }
        return runCatching { target.delete() }.getOrDefault(false)
    }
}
