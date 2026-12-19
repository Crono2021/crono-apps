package com.cineflix.android

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * TelegramEngine — Motor TDLib nativo, sin WebView ni Capacitor.
 * Expone Flows reactivos para la UI de Jetpack Compose.
 */
class TelegramEngine(private val context: Context) {

    companion object {
        private const val TAG = "TelegramEngine"
        const val BOT_USERNAME = "videoclubpacobot"
        const val API_ID = 36374374
        const val API_HASH = "8000603d2523b8a22df55c9476d9c64a"

        private val UPPERCASE_BRANDS = setOf(
            "LG", "TCL", "HTC", "ZTE", "OPPO", "VIVO", "ASUS", "HONOR", "POCO", "RCA", "JVC"
        )
        private val MARKETING_MODEL_KEYWORDS_REGEX = Regex(
            "\\b(?:Galaxy|Redmi|POCO|Pixel|Moto|Motorola|OnePlus|Realme|Reno\\d*|Find\\s*X|Xperia|Zenfone\\d*|ROG\\s*Phone|Nothing\\s*Phone|Honor|Mate\\s*\\d+|Pura\\s*\\d+|Nova\\s*\\d+|Xiaomi\\s*\\d+|Mi\\s*\\d+|Pad\\s*\\d+|Tab\\s*[AS]\\d+|Chromecast|Shield|Bravia|Fire\\s*TV)",
            RegexOption.IGNORE_CASE
        )
        private val IGNORED_GENERIC_DEVICE_NAMES = setOf(
            "android", "android tv", "localhost", "unknown", "phone", "tablet", "device"
        )

        @Volatile
        private var INSTANCE: TelegramEngine? = null

        fun getInstance(context: Context): TelegramEngine =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: TelegramEngine(context.applicationContext).also { INSTANCE = it }
            }

        fun resolveDeviceModel(context: Context): String {
            val isTv = com.cineflix.android.util.StorageAndRamHygiene.isTelevision(context)
            val deviceName = try {
                Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            } catch (_: Throwable) {
                null
            }
            return formatRealAndroidDeviceModel(
                manufacturerRaw = Build.MANUFACTURER,
                modelRaw = Build.MODEL,
                deviceNameRaw = deviceName,
                isTelevision = isTv
            )
        }

        fun resolveSystemVersion(): String {
            return formatRealAndroidSystemVersion(Build.VERSION.RELEASE, Build.VERSION.SDK_INT)
        }

        fun resolveSystemLanguageCode(): String {
            val lang = try {
                Locale.getDefault().language.lowercase(Locale.ROOT).trim()
            } catch (_: Throwable) {
                "es"
            }
            return if (lang.length in 2..3) lang else "es"
        }

        fun formatRealAndroidDeviceModel(
            manufacturerRaw: String?,
            modelRaw: String?,
            deviceNameRaw: String?,
            isTelevision: Boolean = false
        ): String {
            val brand = formatManufacturer(manufacturerRaw)
            val model = sanitizeIdentityToken(modelRaw)
            val friendly = sanitizeIdentityToken(deviceNameRaw)

            val hardwareModel = when {
                brand.equals("Amazon", ignoreCase = true) && model.startsWith("AFT", ignoreCase = true) ->
                    "Amazon Fire TV ($model)"
                model.isEmpty() ->
                    brand.ifEmpty { if (isTelevision) "Android TV" else "Android" }
                brand.isNotEmpty() && !model.startsWith(brand, ignoreCase = true) ->
                    "$brand $model"
                else -> model
            }

            val friendlyLower = friendly.lowercase(Locale.ROOT)
            val hasUsefulFriendlyName = friendly.isNotEmpty() &&
                friendlyLower !in IGNORED_GENERIC_DEVICE_NAMES &&
                !friendly.equals(model, ignoreCase = true) &&
                !friendly.equals(hardwareModel, ignoreCase = true)

            val startsWithBrandName = brand.isNotEmpty() && friendly.startsWith("$brand ", ignoreCase = true)
            val combined = if (!hasUsefulFriendlyName) {
                hardwareModel
            } else if (startsWithBrandName || MARKETING_MODEL_KEYWORDS_REGEX.containsMatchIn(friendly)) {
                if (brand.isNotEmpty() && !friendly.startsWith(brand, ignoreCase = true)) {
                    "$brand $friendly"
                } else {
                    friendly
                }
            } else if (!hardwareModel.contains(friendly, ignoreCase = true)) {
                "$hardwareModel ($friendly)"
            } else {
                hardwareModel
            }

            return combined.take(64).trim().ifEmpty { if (isTelevision) "Android TV" else "Android" }
        }

        fun formatRealAndroidSystemVersion(releaseRaw: String?, sdkInt: Int): String {
            val rel = sanitizeIdentityToken(releaseRaw)
            return when {
                rel.isEmpty() -> if (sdkInt > 0) "Android (SDK $sdkInt)" else "Android"
                rel.startsWith("Android", ignoreCase = true) -> rel.take(32).trim()
                else -> "Android $rel".take(32).trim()
            }
        }

        private fun formatManufacturer(raw: String?): String {
            val clean = sanitizeIdentityToken(raw)
            if (clean.isEmpty()) return ""
            val upper = clean.uppercase(Locale.ROOT)
            if (upper in UPPERCASE_BRANDS) return upper
            return clean.replaceFirstChar { ch ->
                if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
            }
        }

        private fun sanitizeIdentityToken(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            return raw
                .replace(Regex("[\\r\\n\\t\\p{Cntrl}]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        internal fun normalizePhoneInput(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            var cleaned = raw
                .replace(Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069]"), "")
                .replace(Regex("[\\s\\-().]+"), "")
                .trim()
            if (cleaned.startsWith("+34+")) {
                cleaned = cleaned.substring(3)
            }
            if (cleaned.startsWith("+3400") && cleaned.length >= 12) {
                cleaned = "+" + cleaned.substring(5)
            }
            if (cleaned.startsWith("00")) {
                cleaned = "+" + cleaned.substring(2)
            }
            val hasPlus = cleaned.startsWith("+")
            val digits = cleaned.filter { it.isDigit() }
            if (digits.length !in 7..15) return ""
            // User typed "34612345678" after prefilled "+34" -> "+3434612345678" (impossible in Spain's closed 9-digit plan)
            if (Regex("^3434[6789]\\d{8}$").matches(digits)) {
                return "+" + digits.substring(2)
            }
            // Common Spanish TV input case: user cleared "+34" and typed 9-digit mobile (6xx/7xx)
            if (!hasPlus && digits.length == 9 && (digits.startsWith("6") || digits.startsWith("7"))) {
                return "+34$digits"
            }
            return "+$digits"
        }

        internal const val MAX_SET_PARAMS_RECOVERY_ATTEMPTS = 2
        private const val PREF_SESSION_AUTHENTICATED = "tdlib_session_authenticated"

        internal fun sanitizeVerificationCode(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            val clean = raw
                .replace(Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069]+"), "")
                .trim()
            if (clean.isEmpty()) return ""
            // Preserve single spaces between alphabetic words for AuthenticationCodeTypeSmsPhrase
            if (Regex("[A-Za-z\\u00C0-\\u024F]+\\s+[A-Za-z\\u00C0-\\u024F]+").containsMatchIn(clean)) {
                return clean.replace(Regex("\\s+"), " ").trim()
            }
            return clean.replace(Regex("[\\s\\-]+"), "").trim()
        }

        internal fun isFirebaseAuthCodeType(type: TdApi.AuthenticationCodeType?): Boolean {
            return type is TdApi.AuthenticationCodeTypeFirebaseAndroid ||
                type is TdApi.AuthenticationCodeTypeFirebaseIos
        }

        internal sealed class CodeInfoDecision {
            data class TryFirebaseFallback(val normalizedPhone: String) : CodeInfoDecision()
            data class RejectUnsupportedDelivery(val reason: String, val normalizedPhone: String) : CodeInfoDecision()
            data class AcceptWaitCode(val waitCode: AuthState.WaitCode, val normalizedPhone: String) : CodeInfoDecision()
        }

        internal fun classifyAuthenticationCodeInfo(
            codeInfo: TdApi.AuthenticationCodeInfo?,
            firebaseFallbackAlreadyAttempted: Boolean
        ): CodeInfoDecision {
            val normalizedPhone = normalizePhoneInput(codeInfo?.phoneNumber)
            val currentType = codeInfo?.type
            val nextType = codeInfo?.nextType
            val hasUsableNextType = nextType != null && !isFirebaseAuthCodeType(nextType)

            if (isFirebaseAuthCodeType(currentType)) {
                return if (!firebaseFallbackAlreadyAttempted && hasUsableNextType) {
                    CodeInfoDecision.TryFirebaseFallback(normalizedPhone)
                } else {
                    CodeInfoDecision.RejectUnsupportedDelivery(
                        reason = "SEND_CODE_UNAVAILABLE: Telegram requiere vincular escaneando el Código QR del panel izquierdo desde tu móvil (Ajustes > Dispositivos > Vincular dispositivo).",
                        normalizedPhone = normalizedPhone
                    )
                }
            }

            val (deliveryType, codeLength, deliveryHint) = when (currentType) {
                is TdApi.AuthenticationCodeTypeTelegramMessage ->
                    Triple("app", currentType.length.coerceAtLeast(0), "")
                is TdApi.AuthenticationCodeTypeSms ->
                    Triple("sms", currentType.length.coerceAtLeast(0), "")
                is TdApi.AuthenticationCodeTypeSmsWord ->
                    Triple("sms_word", 0, currentType.firstLetter?.trim().orEmpty())
                is TdApi.AuthenticationCodeTypeSmsPhrase ->
                    Triple("sms_phrase", 0, currentType.firstWord?.trim().orEmpty())
                is TdApi.AuthenticationCodeTypeCall ->
                    Triple("call", currentType.length.coerceAtLeast(0), "")
                is TdApi.AuthenticationCodeTypeMissedCall ->
                    Triple("missed_call", currentType.length.coerceAtLeast(0), currentType.phoneNumberPrefix?.trim().orEmpty())
                is TdApi.AuthenticationCodeTypeFlashCall ->
                    Triple("flash_call", 0, currentType.pattern?.trim().orEmpty())
                is TdApi.AuthenticationCodeTypeFragment ->
                    Triple("fragment", currentType.length.coerceAtLeast(0), currentType.url?.trim().orEmpty())
                else ->
                    Triple("app", 5, "")
            }

            return CodeInfoDecision.AcceptWaitCode(
                waitCode = AuthState.WaitCode(
                    deliveryType = deliveryType,
                    codeLength = codeLength,
                    deliveryHint = deliveryHint,
                    hasNextType = hasUsableNextType
                ),
                normalizedPhone = normalizedPhone
            )
        }

        internal fun buildSafePhoneAuthSettings(): TdApi.PhoneNumberAuthenticationSettings {
            return TdApi.PhoneNumberAuthenticationSettings(
                /* allowFlashCall = */ false,
                /* allowMissedCall = */ false,
                /* isCurrentPhoneNumber = */ false,
                /* hasUnknownPhoneNumber = */ false,
                /* allowSmsRetrieverApi = */ false,
                /* firebaseAuthenticationSettings = */ null,
                /* authenticationTokens = */ emptyArray()
            )
        }

        internal fun hasProtectedAuthenticatedSession(
            dbDir: File,
            isMarkedAuthenticated: Boolean,
            savedUserPhone: String?
        ): Boolean {
            if (!isMarkedAuthenticated && savedUserPhone.isNullOrBlank()) return false
            if (!dbDir.exists() || !dbDir.isDirectory) return false
            return dbDir.listFiles()?.any { f ->
                f.isFile && f.length() > 0L && f.name.lowercase(Locale.ROOT).startsWith("td.binlog")
            } == true
        }

        internal fun isTransientAuthQueryConflict(errorMsg: String?): Boolean {
            if (errorMsg.isNullOrBlank()) return false
            val lower = errorMsg.lowercase(Locale.ROOT)
            return lower.contains("another authorization query has started") ||
                lower.contains("unexpected") ||
                lower.contains("auth_restart")
        }

        internal fun isFloodWaitError(errorMsg: String?): Boolean {
            if (errorMsg.isNullOrBlank()) return false
            val lower = errorMsg.lowercase(Locale.ROOT)
            return lower.contains("flood_wait") ||
                lower.contains("phone_password_flood") ||
                lower.contains("too many requests") ||
                lower.contains("wait of ")
        }

        internal fun nextAlternateTdlibDbDirName(currentDirName: String?): String {
            return if (currentDirName == "tdlib_data_alt") "tdlib_data" else "tdlib_data_alt"
        }

        /**
         * Returns true ONLY when TDLib has stopped downloading AND freed both final `local.path`
         * and partial `tdlib_files/temp/<id>` chunks (`downloadedSize == 0L` & `downloadedPrefixSize == 0L`).
         * Note: in partial range streaming, `localPath` is always `""` while `temp/` still holds MBs/GBs!
         */
        internal fun isLocalFileFullyPurged(
            isDownloadingActive: Boolean,
            downloadedSize: Long,
            downloadedPrefixSize: Long,
            localPath: String?,
            pathExistsOnDisk: Boolean
        ): Boolean {
            if (isDownloadingActive) return false
            if (downloadedSize > 0L || downloadedPrefixSize > 0L) return false
            if (!localPath.isNullOrEmpty() && pathExistsOnDisk) return false
            return true
        }

        internal const val FOREGROUND_PING_AFTER_BACKGROUND_MS = 15_000L
        internal const val FOREGROUND_FORCE_RESET_AFTER_BACKGROUND_MS = 90_000L
        internal const val CONNECTION_ACTIVITY_FRESH_WINDOW_MS = 20_000L

        internal enum class ConnectionHealth {
            UNKNOWN,
            WAITING_FOR_NETWORK,
            CONNECTING,
            UPDATING,
            READY
        }

        internal enum class ForegroundReconnectAction {
            NONE,
            PROBE,
            FORCE_SOCKET_RESET
        }

        internal fun classifyForegroundReconnectAction(
            awayMs: Long,
            health: ConnectionHealth,
            sinceLastActivityMs: Long
        ): ForegroundReconnectAction {
            if (awayMs >= FOREGROUND_FORCE_RESET_AFTER_BACKGROUND_MS) {
                return ForegroundReconnectAction.FORCE_SOCKET_RESET
            }
            if (health != ConnectionHealth.READY) {
                return if (awayMs >= FOREGROUND_PING_AFTER_BACKGROUND_MS) {
                    ForegroundReconnectAction.FORCE_SOCKET_RESET
                } else {
                    ForegroundReconnectAction.PROBE
                }
            }
            if (awayMs >= FOREGROUND_PING_AFTER_BACKGROUND_MS || sinceLastActivityMs >= 45_000L) {
                return ForegroundReconnectAction.PROBE
            }
            return ForegroundReconnectAction.NONE
        }

        internal fun isBotCompletionReply(text: String?): Boolean {
            if (text.isNullOrBlank()) return false
            return text.contains("Envío completado", ignoreCase = true) ||
                text.contains("Envio completado", ignoreCase = true) ||
                text.contains("El contenido está listo", ignoreCase = true)
        }

        internal fun isBotEmptyOrNotFoundReply(text: String?): Boolean {
            if (text.isNullOrBlank()) return false
            val t = text.lowercase(Locale.ROOT)
            return t.contains("no hay episodios") ||
                t.contains("no hay contenido extra") ||
                t.contains("no se encontr") ||
                t.contains("no encontr") ||
                t.contains("película no encontrada") ||
                t.contains("pelicula no encontrada") ||
                t.contains("ya no existe")
        }
    }

    private data class SetParamsFailure(val gen: Int, val code: Int, val message: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var client: Client? = null
    private val clientLifecycleLock = Any()
    private val listenerKeySeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val authMutex = kotlinx.coroutines.sync.Mutex()
    private val reconnectMutex = kotlinx.coroutines.sync.Mutex()
    private val _connectionHealth = MutableStateFlow(ConnectionHealth.UNKNOWN)
    @Volatile private var lastConfirmedNetworkActivityElapsedMs: Long = 0L
    @Volatile private var backgroundedAtElapsedMs: Long = 0L
    @Volatile private var isAppInForeground: Boolean = true
    @Volatile private var lastNetworkSignature: String = ""
    @Volatile private var lastSoftRestartElapsedMs: Long = 0L
    private val isSoftRestartingClient = java.util.concurrent.atomic.AtomicBoolean(false)
    private val isClientResetting = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var softRestartReadyDeferred: CompletableDeferred<Boolean>? = null
    private val pendingSendStatuses = ConcurrentHashMap<Long, CompletableDeferred<Pair<Boolean, Long>>>()
    private val clientGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val setParamsRecoveryAttempts = java.util.concurrent.atomic.AtomicInteger(0)
    private val setParamsFailureFlow = MutableStateFlow<SetParamsFailure?>(null)
    private val firebaseFallbackPendingGen = java.util.concurrent.atomic.AtomicInteger(0)
    private val authStateEventSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val closedSignals = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
    @Volatile private var activeDbDirName: String = run {
        try {
            val saved = context.getSharedPreferences("CineflixPrefs", Context.MODE_PRIVATE)
                .getString("tdlib_active_db_dir", "tdlib_data")
                ?.trim()
                .orEmpty()
            if (saved == "tdlib_data" || saved == "tdlib_data_alt") saved else "tdlib_data"
        } catch (_: Throwable) {
            "tdlib_data"
        }
    }
    @Volatile private var lastSubmittedPhone: String = ""
    @Volatile private var lastWaitCodeHasNextType: Boolean = false
    @Volatile private var firebaseFallbackAttempted: Boolean = false
    @Volatile private var lastCodeDeliveryState: AuthState.WaitCode = AuthState.WaitCode()
    @Volatile private var lastPasswordHint: String = ""

    fun getLastSubmittedPhone(): String = lastSubmittedPhone
    fun getLastPasswordHint(): String = lastPasswordHint

    fun getCodeDeliveryInfoJson(): String {
        val st = (_authState.value as? AuthState.WaitCode) ?: lastCodeDeliveryState
        return org.json.JSONObject().apply {
            put("deliveryType", st.deliveryType)
            put("codeLength", st.codeLength)
            put("deliveryHint", st.deliveryHint)
            put("hasNextType", st.hasNextType)
        }.toString()
    }

    // ── Auth State ────────────────────────────────────────────────────────────
    sealed class AuthState {
        object Unknown : AuthState()
        object WaitPhone : AuthState()
        data class WaitCode(
            val deliveryType: String = "app",
            val codeLength: Int = 5,
            val deliveryHint: String = "",
            val hasNextType: Boolean = false
        ) : AuthState()
        data class WaitEmailCode(val emailPattern: String) : AuthState()
        object WaitPassword : AuthState()
        data class WaitQrCode(val link: String) : AuthState()
        data class AuthRejected(val reason: String) : AuthState()
        object Ready : AuthState()
        object LoggingOut : AuthState()
        data class Error(val message: String) : AuthState()
    }

    private val _authState = MutableStateFlow<AuthState>(AuthState.Unknown)
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    // ── File Download Tracking ────────────────────────────────────────────────
    // fileId → local path (emitted when TDLib writes file to disk)
    private val filePathEmitters = ConcurrentHashMap<Int, CompletableDeferred<String>>()

    // Pre-cached fileId for bot episode messages: "chatId:msgId" → Pair(fileId, mimeType)
    val fileIdCache = ConcurrentHashMap<String, Pair<Int, String>>()
    val fileSizeCache = ConcurrentHashMap<String, Long>()
    private val botChatMutex = kotlinx.coroutines.sync.Mutex()

    // Per-fileId lock to serialize concurrent DownloadFile range requests and avoid TDLib Error 200
    private val downloadLocks = ConcurrentHashMap<Int, Any>()
    private val fileProgressMonitors = ConcurrentHashMap<Int, Object>()
    private val knownFileSizes = ConcurrentHashMap<Int, Long>()
    private val streamingSessionGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val activeStreamOwners = ConcurrentHashMap.newKeySet<String>()

    private data class FileSpeedTracker(var lastDownloadedBytes: Long, var lastRealtimeMs: Long)
    private val fileSpeedTrackers = ConcurrentHashMap<Int, FileSpeedTracker>()
    @Volatile private var lastSpeedSampleRealtimeMs: Long = 0L
    @Volatile private var lastSpeedPersistRealtimeMs: Long = 0L
    @Volatile private var lastMeasuredMbps: Double = run {
        try {
            val saved = context.getSharedPreferences("CineflixPrefs", Context.MODE_PRIVATE)
                .getFloat("last_measured_mbps", 0f)
                .toDouble()
            if (saved.isFinite() && saved in 0.1..1000.0) saved else 0.0
        } catch (_: Throwable) {
            0.0
        }
    }

    fun getLastMeasuredMbps(): Double = lastMeasuredMbps

    private fun recordNetworkThroughputSample(bytesDelta: Long, elapsedMs: Long) {
        if (bytesDelta < 262_144L || elapsedMs !in 60L..30_000L) return
        val sampleMbps = (bytesDelta.toDouble() * 8.0) / (elapsedMs.toDouble() * 1_000.0)
        if (!sampleMbps.isFinite() || sampleMbps !in 0.15..950.0) return
        val now = android.os.SystemClock.elapsedRealtime()
        val prev = lastMeasuredMbps
        val updated = when {
            prev <= 0.1 -> sampleMbps
            sampleMbps < prev * 0.65 -> prev * 0.32 + sampleMbps * 0.68
            else -> prev * 0.62 + sampleMbps * 0.38
        }
        lastMeasuredMbps = updated
        lastSpeedSampleRealtimeMs = now
        if (now - lastSpeedPersistRealtimeMs >= 5_000L) {
            lastSpeedPersistRealtimeMs = now
            runCatching {
                context.getSharedPreferences("CineflixPrefs", Context.MODE_PRIVATE)
                    .edit()
                    .putFloat("last_measured_mbps", updated.toFloat())
                    .apply()
            }
        }
    }

    private fun resolveRealUsableSpaceBytes(): Long {
        return try {
            context.cacheDir.mkdirs()
            val stat = android.os.StatFs(context.cacheDir.absolutePath)
            val avail = stat.availableBytes
            if (avail > 0L) avail else context.cacheDir.usableSpace
        } catch (_: Throwable) {
            runCatching { context.cacheDir.usableSpace }.getOrDefault(0L)
        }
    }

    @Volatile
    private var lastBudgetEffectiveUsableBytes: Long = 0L

    private fun measureAllocatedTdlibCacheBytes(): Long {
        return try {
            val root = File(context.cacheDir, "tdlib_files")
            if (!root.exists()) return 0L
            var allocated = 0L
            root.walkTopDown().filter { it.isFile }.forEach { f ->
                val bytes = try {
                    android.system.Os.stat(f.absolutePath).st_blocks * 512L
                } catch (_: Throwable) {
                    // Never fall back to f.length() on TDLib temp files (sparse multi-GB apparent sizes)
                    0L
                }
                allocated += bytes.coerceAtLeast(0L)
            }
            allocated
        } catch (_: Throwable) {
            0L
        }
    }

    private fun resolveEffectiveUsableSpaceForCacheBudget(
        premeasuredAllocatedTdlibBytes: Long = -1L
    ): Pair<Long, Long> {
        val rawUsable = resolveRealUsableSpaceBytes()
        val allocatedTdlib = if (premeasuredAllocatedTdlibBytes >= 0L) {
            premeasuredAllocatedTdlibBytes
        } else {
            measureAllocatedTdlibCacheBytes()
        }
        if (allocatedTdlib <= 0L) return Pair(rawUsable, rawUsable)
        val ownReserved = try {
            boundedVideoCache.getTotalReservedBytes()
        } catch (_: Throwable) {
            0L
        }
        val currentLimit = try {
            boundedVideoCache.getLimitBytes()
        } catch (_: Throwable) {
            BoundedVideoCache.ALIGNMENT_BYTES
        }
        val maxReclaimableCap = maxOf(
            ownReserved,
            BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(
                usableSpaceBytes = (rawUsable + allocatedTdlib).coerceAtLeast(rawUsable),
                cacheLimitBytes = currentLimit,
                hasActiveStream = hasActiveStreamOwners()
            )
        )
        val reclaimableTdlibBytes = minOf(allocatedTdlib, maxReclaimableCap).coerceAtLeast(0L)
        val effectiveUsable = (rawUsable + reclaimableTdlibBytes).coerceAtLeast(rawUsable)
        return Pair(rawUsable, effectiveUsable)
    }

    /**
     * Re-evaluates real `usableSpace` on disk (accounting for reclaimable chunks inside `tdlib_files`
     * and hysteresis against sub-MB mid-stream log/binlog writes) and dynamically updates
     * `BoundedVideoCache` and TDLib's `storage_max_files_size` proportionally down to low-storage
     * Android TVs (`< 250 MB` / `< 50 MB` free) up to `1.5 GB`.
     */
    fun refreshDynamicVideoCacheBudget(
        premeasuredAllocatedTdlibBytes: Long = -1L
    ): Pair<Long, Long> {
        val activeStream = hasActiveStreamOwners()
        val (rawUsable, candidateUsable) = resolveEffectiveUsableSpaceForCacheBudget(premeasuredAllocatedTdlibBytes)
        val currentLimit = boundedVideoCache.getLimitBytes()
        val usable = BoundedVideoCache.stabilizeEffectiveUsableBytes(
            lastEffectiveUsableBytes = lastBudgetEffectiveUsableBytes,
            candidateEffectiveUsableBytes = candidateUsable,
            currentLimitBytes = currentLimit,
            rawFreeBytes = rawUsable,
            hasActiveStream = activeStream
        )
        lastBudgetEffectiveUsableBytes = usable
        val (limitBytes, aheadBytes) = BoundedVideoCache.computeDynamicCacheBudget(usable)
        boundedVideoCache.updateLimits(limitBytes, aheadBytes)
        val tdlibMaxFilesBytes = BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(
            usableSpaceBytes = usable,
            cacheLimitBytes = limitBytes,
            hasActiveStream = activeStream
        )
        if (_authState.value is AuthState.Ready) {
            client?.send(TdApi.SetOption("storage_max_files_size", TdApi.OptionValueInteger(tdlibMaxFilesBytes))) { res ->
                if (res is TdApi.Error) {
                    Log.w(TAG, "SetOption(storage_max_files_size=$tdlibMaxFilesBytes) error: ${res.code} ${res.message}")
                }
            }
        }
        Log.i(
            TAG,
            "Dynamic cache budget refreshed: usable=${usable / (1024 * 1024)}MB (raw=${rawUsable / (1024 * 1024)}MB) -> limit=${limitBytes / (1024 * 1024)}MB ahead=${aheadBytes / (1024 * 1024)}MB tdlibMax=${tdlibMaxFilesBytes / (1024 * 1024)}MB active=$activeStream"
        )
        return Pair(limitBytes, aheadBytes)
    }

    fun getCurrentVideoCacheLimitBytes(): Long = boundedVideoCache.getLimitBytes()

    fun getCurrentVideoReadAheadBytes(): Long = boundedVideoCache.getReadAheadBytes()

    fun releaseVideoCacheSlotAsync(fileId: Int) {
        if (fileId <= 0) return
        scope.launch(Dispatchers.IO) {
            val ok = boundedVideoCache.release(fileId)
            fileSpeedTrackers.remove(fileId)
            Log.d(TAG, "Released pinned/inactive video cache slot fileId=$fileId ok=$ok")
        }
    }

    fun onStreamOwnerStarted(ownerToken: String) {
        if (ownerToken.isNotEmpty()) {
            activeStreamOwners.add(ownerToken)
        }
        streamingSessionGeneration.incrementAndGet()
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            scope.launch(Dispatchers.IO) {
                refreshDynamicVideoCacheBudget()
            }
        } else {
            refreshDynamicVideoCacheBudget()
        }
    }

    fun onStreamOwnerStopped(ownerToken: String) {
        if (ownerToken.isNotEmpty()) {
            activeStreamOwners.remove(ownerToken)
        }
        if (!hasActiveStreamOwners()) {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                scope.launch(Dispatchers.IO) {
                    refreshDynamicVideoCacheBudget()
                }
            } else {
                refreshDynamicVideoCacheBudget()
            }
        }
    }

    fun hasActiveStreamOwners(): Boolean = activeStreamOwners.isNotEmpty()

    private val boundedVideoCache = run {
        val usable = resolveRealUsableSpaceBytes()
        lastBudgetEffectiveUsableBytes = usable
        val (cacheLimitBytes, aheadWindowBytes) = BoundedVideoCache.computeDynamicCacheBudget(usable)
        BoundedVideoCache(
            backend = object : BoundedVideoCache.Backend {
                override fun purge(fileId: Int): Boolean {
                    val started = android.os.SystemClock.elapsedRealtime()
                    val ok = cancelAndDeleteVideoSync(fileId)
                    fileSpeedTrackers.remove(fileId)
                    val duration = android.os.SystemClock.elapsedRealtime() - started
                    logStreamStorage("purge fileId=$fileId ok=$ok durationMs=$duration")
                    com.cineflix.android.util.ErrorLogCollector.log(TAG, "Cache purge fileId=$fileId ok=$ok in ${duration}ms")
                    return ok
                }
                override fun cached(fileId: Int, offset: Long, count: Long) =
                    readCachedFilePartIfAvailableSync(fileId, offset, count)
                override fun download(fileId: Int, offset: Long, count: Long) = downloadRangeAndRead(fileId, offset, count)
                override fun downloadWithAhead(
                    fileId: Int,
                    offset: Long,
                    count: Long,
                    aheadBytes: Long,
                    isCancelled: (() -> Boolean)?
                ) = downloadRangeWithAhead(fileId, offset, count, aheadBytes, isCancelled)
                override fun prefetchAhead(fileId: Int, offset: Long, count: Long) {
                    if (count > 0L) {
                        hintDownloadOffset(fileId, offset, count)
                    }
                }
                override fun queryDownloadedBytes(fileId: Int): Long = queryLocalDownloadedBytesSync(fileId)
            },
            limitBytes = cacheLimitBytes,
            maxActiveFiles = 2,
            readAheadBytes = aheadWindowBytes
        )
    }

    private fun cacheMessageFileMeta(cacheKey: String, fileId: Int, mimeType: String, fileSize: Long) {
        if (fileIdCache.size >= 300) {
            val iterator = fileIdCache.keys.iterator()
            var removed = 0
            while (iterator.hasNext() && removed < 100) {
                val k = iterator.next()
                fileIdCache.remove(k)
                fileSizeCache.remove(k)
                removed++
            }
        }
        fileIdCache[cacheKey] = Pair(fileId, mimeType)
        if (fileSize > 0L) {
            fileSizeCache[cacheKey] = fileSize
        }
    }

    fun readBoundedVideoRange(
        fileId: Int,
        offset: Long,
        count: Long,
        isCancelled: (() -> Boolean)? = null
    ): ByteArray? = boundedVideoCache.read(fileId, offset, count, fileSizeHint = -1L, isCancelled = isCancelled)

    fun readBoundedVideoRange(
        fileId: Int,
        offset: Long,
        count: Long,
        fileSizeHint: Long,
        isCancelled: (() -> Boolean)? = null
    ): ByteArray? = boundedVideoCache.read(fileId, offset, count, fileSizeHint = fileSizeHint, isCancelled = isCancelled)

    /** Allocated blocks, not apparent length: TDLib can create sparse multi-GB files. */
    fun logStreamStorage(event: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val root = File(context.cacheDir, "tdlib_files")
                var allocated = 0L
                var logical = 0L
                var files = 0
                if (root.exists()) {
                    root.walkTopDown().filter { it.isFile }.forEach {
                        try {
                            val stat = android.system.Os.stat(it.absolutePath)
                            allocated += stat.st_blocks * 512L
                            logical += stat.st_size
                            files++
                        } catch (_: Throwable) {
                            // File may be concurrently unlinked/moved by TDLib mid-walk; keep walking
                        }
                    }
                }
                if (event.startsWith("delivered ")) {
                    refreshDynamicVideoCacheBudget(premeasuredAllocatedTdlibBytes = allocated)
                }
                val freeNow = resolveRealUsableSpaceBytes()
                Log.i("StreamStorage", "$event cacheAllocatedBytes=$allocated cacheLogicalBytes=$logical files=$files freeBytes=$freeNow")
                com.cineflix.android.util.ErrorLogCollector.log("StreamStorage", "$event alloc=${allocated / (1024 * 1024)}MB free=${freeNow / (1024 * 1024)}MB")
            } catch (e: Exception) {
                Log.w("StreamStorage", "Storage measurement failed: ${e.message}")
            }
        }
    }

    // ── Bot Message Collector ─────────────────────────────────────────────────
    data class MsgCollector(
        val chatId: Long,
        @Volatile var afterMsgId: Long,
        val videos: MutableList<VideoInfo> = mutableListOf(),
        val seenMsgIds: MutableSet<Long> = HashSet(),
        @Volatile var lastReceived: Long = System.currentTimeMillis(),
        @Volatile var completionSeen: Boolean = false,
        @Volatile var emptyReplySeen: Boolean = false,
    )

    data class VideoInfo(
        val msgId: Long,
        val chatId: Long,
        val fileId: Int,
        val fileName: String,
        val fileSize: Long,
        val mimeType: String,
        val caption: String,
        val date: Int,
        val durationSec: Int = 0,
        val width: Int = 0,
        val height: Int = 0,
    )

    data class SeasonResponse(
        val messageId: Long,
        val chatId: Long,
        val text: String,
        val buttons: List<SeasonButton>,
    )

    data class SeasonButton(
        val text: String,
        val dataBase64: String,
        val msgId: Long,
    )

    private val msgCollectors = ConcurrentHashMap<String, MsgCollector>()

    // ── Inline Keyboard Reply Listener ───────────────────────────────────────
    /** Used by sendBotCommand to detect the bot's keyboard reply via UpdateNewMessage / UpdateMessageEdited */
    data class InlineKeyboardListener(
        val chatId: Long,
        val afterMsgId: Long,
        val deferred: CompletableDeferred<SeasonResponse?>,
    )
    private val inlineKeyboardListeners = ConcurrentHashMap<String, InlineKeyboardListener>()

    // ── Init ─────────────────────────────────────────────────────────────────
    init {
        cleanInactiveTdlibDbDirs()
        // Synchronously sweep crash/force-stop temp orphans before TDLib starts (useFileDatabase=false)
        runCatching {
            com.cineflix.android.util.StorageAndRamHygiene.cleanTdlibTempFiles(context.cacheDir)
        }
        ensureDirectoriesExist()
        registerSystemNetworkObserver()
        initClient()
    }

    private fun resolveCurrentTdlibNetworkType(): TdApi.NetworkType {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return TdApi.NetworkTypeOther()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val activeNet = cm.activeNetwork ?: return TdApi.NetworkTypeNone()
                val caps = cm.getNetworkCapabilities(activeNet) ?: return TdApi.NetworkTypeNone()
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    return TdApi.NetworkTypeNone()
                }
                when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> TdApi.NetworkTypeWiFi()
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                        val isRoaming = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
                        if (isRoaming) TdApi.NetworkTypeMobileRoaming() else TdApi.NetworkTypeMobile()
                    }
                    else -> TdApi.NetworkTypeOther()
                }
            } else {
                @Suppress("DEPRECATION")
                val info = cm.activeNetworkInfo ?: return TdApi.NetworkTypeNone()
                @Suppress("DEPRECATION")
                if (!info.isConnected) return TdApi.NetworkTypeNone()
                @Suppress("DEPRECATION")
                when (info.type) {
                    ConnectivityManager.TYPE_WIFI,
                    ConnectivityManager.TYPE_ETHERNET -> TdApi.NetworkTypeWiFi()
                    ConnectivityManager.TYPE_MOBILE ->
                        if (info.isRoaming) TdApi.NetworkTypeMobileRoaming() else TdApi.NetworkTypeMobile()
                    else -> TdApi.NetworkTypeOther()
                }
            }
        } catch (_: Throwable) {
            TdApi.NetworkTypeOther()
        }
    }

    private fun registerSystemNetworkObserver() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                private fun notifyNetworkChanged(network: Network, caps: NetworkCapabilities?) {
                    val transport = when {
                        caps == null -> "other"
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                        else -> "other"
                    }
                    val sig = "${network.hashCode()}:$transport"
                    val prevSig = lastNetworkSignature
                    if (sig == prevSig) return
                    lastNetworkSignature = sig
                    val tdNet = resolveCurrentTdlibNetworkType()
                    Log.i(TAG, "🌐 System network changed ($prevSig -> $sig), updating TDLib NetworkType=${tdNet.javaClass.simpleName}")
                    if (prevSig.isNotEmpty() && tdNet !is TdApi.NetworkTypeNone && _authState.value is AuthState.Ready) {
                        scope.launch {
                            ensureLiveConnection(forceSocketReset = true, reason = "network-switch($prevSig->$sig)")
                        }
                    } else {
                        client?.send(TdApi.SetNetworkType(tdNet)) {}
                    }
                }

                override fun onAvailable(network: Network) {
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return
                    notifyNetworkChanged(network, caps)
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    notifyNetworkChanged(network, networkCapabilities)
                }

                override fun onLost(network: Network) {
                    val currentType = resolveCurrentTdlibNetworkType()
                    if (currentType is TdApi.NetworkTypeNone) {
                        lastNetworkSignature = ""
                        Log.i(TAG, "🌐 System network lost -> TDLib NetworkTypeNone")
                        client?.send(TdApi.SetNetworkType(TdApi.NetworkTypeNone())) {}
                    }
                }
            })
        }.onFailure {
            Log.w(TAG, "Could not register ConnectivityManager NetworkCallback: ${it.message}")
        }
    }

    fun onAppBackgrounded() {
        isAppInForeground = false
        if (backgroundedAtElapsedMs == 0L) {
            backgroundedAtElapsedMs = android.os.SystemClock.elapsedRealtime()
        }
        client?.send(TdApi.SetOption("online", TdApi.OptionValueBoolean(false))) {}
    }

    fun onAppForegrounded() {
        val now = android.os.SystemClock.elapsedRealtime()
        val awayMs = if (backgroundedAtElapsedMs > 0L) (now - backgroundedAtElapsedMs).coerceAtLeast(0L) else 0L
        backgroundedAtElapsedMs = 0L
        isAppInForeground = true

        val activeClient = client
        if (activeClient == null) {
            if (!isSoftRestartingClient.get() && !isClientResetting.get() && !authMutex.isLocked) {
                scope.launch(Dispatchers.IO) {
                    synchronized(clientLifecycleLock) {
                        if (client == null && !isSoftRestartingClient.get() && !isClientResetting.get() && !authMutex.isLocked) {
                            initClient()
                        }
                    }
                }
            }
            return
        }
        activeClient.send(TdApi.SetOption("online", TdApi.OptionValueBoolean(true))) {}
        if (_authState.value !is AuthState.Ready) return

        val sinceLastActivityMs = if (lastConfirmedNetworkActivityElapsedMs > 0L) {
            (now - lastConfirmedNetworkActivityElapsedMs).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }
        val action = classifyForegroundReconnectAction(
            awayMs = awayMs,
            health = _connectionHealth.value,
            sinceLastActivityMs = sinceLastActivityMs
        )
        if (action != ForegroundReconnectAction.NONE) {
            Log.i(TAG, "🔄 Foreground resume (away=${awayMs}ms, health=${_connectionHealth.value}, action=$action)")
            scope.launch {
                ensureLiveConnection(
                    forceSocketReset = (action == ForegroundReconnectAction.FORCE_SOCKET_RESET),
                    reason = "foreground(away=${awayMs}ms)"
                )
            }
        }
    }

    private suspend fun probeNetworkAlive(timeoutMs: Long = 2_500L): Boolean {
        val c = client ?: return false
        val d = CompletableDeferred<Boolean>()
        c.send(TdApi.TestNetwork()) { res ->
            d.complete(res is TdApi.Ok)
        }
        val ok = withTimeoutOrNull(timeoutMs) { d.await() } == true
        if (ok) {
            lastConfirmedNetworkActivityElapsedMs = android.os.SystemClock.elapsedRealtime()
        }
        return ok
    }

    private suspend fun bounceTdlibNetworkSockets(): Boolean {
        val c = client ?: return false
        val realNet = resolveCurrentTdlibNetworkType()
        if (realNet is TdApi.NetworkTypeNone) {
            c.send(TdApi.SetNetworkType(TdApi.NetworkTypeNone())) {}
            Log.w(TAG, "🌐 Bounce aborted: Android reports no active network")
            return false
        }
        val noneDone = CompletableDeferred<Unit>()
        c.send(TdApi.SetNetworkType(TdApi.NetworkTypeNone())) { noneDone.complete(Unit) }
        withTimeoutOrNull(500L) { noneDone.await() }
        delay(100L)
        val realDone = CompletableDeferred<Unit>()
        c.send(TdApi.SetNetworkType(realNet)) { realDone.complete(Unit) }
        withTimeoutOrNull(500L) { realDone.await() }
        c.send(TdApi.SetOption("online", TdApi.OptionValueBoolean(isAppInForeground))) {}

        // Wait for TDLib to reconnect and pass a genuine MTProto round-trip probe
        val deadline = android.os.SystemClock.elapsedRealtime() + 6_500L
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val remaining = (deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(300L)
            if (probeNetworkAlive(minOf(2_800L, remaining))) {
                return true
            }
            if (_connectionHealth.value != ConnectionHealth.READY) {
                withTimeoutOrNull(minOf(1_200L, remaining)) {
                    _connectionHealth.first { it == ConnectionHealth.READY }
                }
            } else {
                delay(200L)
            }
        }
        return false
    }

    private suspend fun softRestartClientIfWedgedLocked(): Boolean {
        if (hasActiveStreamOwners()) return false
        if (_authState.value !is AuthState.Ready) return false
        if (resolveCurrentTdlibNetworkType() is TdApi.NetworkTypeNone) return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastSoftRestartElapsedMs < 30_000L) return false

        return authMutex.withLock {
            if (hasActiveStreamOwners() || _authState.value !is AuthState.Ready) return@withLock false
            if (resolveCurrentTdlibNetworkType() is TdApi.NetworkTypeNone) return@withLock false
            val oldClient = client ?: return@withLock false
            lastSoftRestartElapsedMs = android.os.SystemClock.elapsedRealtime()
            val oldGen = clientGeneration.get()
            val oldClosed = closedSignals[oldGen]
            val readyWaiter = CompletableDeferred<Boolean>()
            softRestartReadyDeferred = readyWaiter
            isSoftRestartingClient.set(true)
            Log.w(TAG, "♻️ TDLib sockets wedged after background freeze — performing seamless client recycle (gen=$oldGen)")
            try {
                _connectionHealth.value = ConnectionHealth.CONNECTING
                cachedBotChatId = null
                runCatching { oldClient.send(TdApi.Close()) {} }
                val closedInTime = if (oldClosed != null) {
                    withTimeoutOrNull(4_500L) { oldClosed.await() } != null
                } else {
                    delay(200L)
                    true
                }
                if (!closedInTime) {
                    // Never open a second TDLib client on a still-locked td.binlog!
                    // Clear soft-restart flag so AuthorizationStateClosed cleanly calls initClient() when Close finishes.
                    Log.w(TAG, "♻️ Old TDLib client gen=$oldGen did not close within 4.5s; deferring re-init to AuthorizationStateClosed")
                    _authState.value = AuthState.Unknown
                    readyWaiter.complete(false)
                    return@withLock false
                }
                val becameReady = withTimeoutOrNull(9_000L) { readyWaiter.await() } == true
                if (becameReady) {
                    client?.send(TdApi.SetNetworkType(resolveCurrentTdlibNetworkType())) {}
                    probeNetworkAlive(3_500L)
                } else {
                    if (client == null || _connectionHealth.value != ConnectionHealth.READY) {
                        _authState.value = AuthState.Unknown
                    }
                    false
                }
            } finally {
                isSoftRestartingClient.set(false)
                if (softRestartReadyDeferred === readyWaiter) {
                    softRestartReadyDeferred = null
                }
            }
        }
    }

    /**
     * Ensures TDLib's MTProto TCP connection is genuinely alive before bot commands or after
     * returning from Android background/Doze. Fast-paths in 0ms when traffic was recently confirmed
     * and avoids tearing down active streaming sockets unless streaming itself has stalled.
     */
    suspend fun ensureLiveConnection(
        forceSocketReset: Boolean = false,
        reason: String = "command"
    ): Boolean = withContext(Dispatchers.IO) {
        if (!ensureReady()) return@withContext false
        reconnectMutex.withLock {
            if (_authState.value !is AuthState.Ready) return@withLock false
            val now = android.os.SystemClock.elapsedRealtime()
            val sinceLast = if (lastConfirmedNetworkActivityElapsedMs > 0L) {
                (now - lastConfirmedNetworkActivityElapsedMs).coerceAtLeast(0L)
            } else {
                Long.MAX_VALUE
            }
            if (!forceSocketReset &&
                _connectionHealth.value == ConnectionHealth.READY &&
                sinceLast < CONNECTION_ACTIVITY_FRESH_WINDOW_MS
            ) {
                return@withLock true
            }
            // Never disrupt an active healthy video/Cast stream on a routine foreground probe
            if (!forceSocketReset && hasActiveStreamOwners() && sinceLast < 12_000L) {
                return@withLock true
            }
            if (!forceSocketReset && probeNetworkAlive(2_500L)) {
                return@withLock true
            }
            // Re-check streaming traffic after probe: if CDN chunks moved during the 2.5s probe, keep sockets intact!
            val sinceAfterProbe = if (lastConfirmedNetworkActivityElapsedMs > 0L) {
                (android.os.SystemClock.elapsedRealtime() - lastConfirmedNetworkActivityElapsedMs).coerceAtLeast(0L)
            } else {
                Long.MAX_VALUE
            }
            if (!forceSocketReset && hasActiveStreamOwners() && sinceAfterProbe < 12_000L) {
                Log.d(TAG, "Skipping socket bounce ($reason): active stream transferred data ${sinceAfterProbe}ms ago")
                return@withLock true
            }

            Log.i(TAG, "🔄 Refreshing TDLib network connection (reason=$reason, force=$forceSocketReset, health=${_connectionHealth.value}, idle=${sinceAfterProbe}ms)")
            if (bounceTdlibNetworkSockets()) {
                Log.i(TAG, "✅ TDLib connection restored via network bounce ($reason)")
                return@withLock true
            }
            delay(350L)
            if (bounceTdlibNetworkSockets()) {
                Log.i(TAG, "✅ TDLib connection restored on 2nd network bounce ($reason)")
                return@withLock true
            }
            if (softRestartClientIfWedgedLocked()) {
                Log.i(TAG, "✅ TDLib connection restored via seamless client recycle ($reason)")
                return@withLock true
            }
            Log.w(TAG, "⚠️ Could not confirm live TDLib connection ($reason, health=${_connectionHealth.value})")
            false
        }
    }

    private fun persistActiveDbDirName(name: String) {
        activeDbDirName = name
        runCatching {
            context.getSharedPreferences("CineflixPrefs", Context.MODE_PRIVATE)
                .edit()
                .putString("tdlib_active_db_dir", name)
                .apply()
        }
    }

    private fun persistSessionAuthenticatedFlag(authenticated: Boolean) {
        runCatching {
            val prefs = context.getSharedPreferences("CineflixPrefs", Context.MODE_PRIVATE)
            val editor = prefs.edit().putBoolean(PREF_SESSION_AUTHENTICATED, authenticated)
            if (!authenticated && prefs.getString("tg_session", "").isNullOrBlank()) {
                editor.remove("user_phone")
            }
            editor.apply()
        }
    }

    private fun isDbDirProtectedByAuthenticatedSession(dbDir: File): Boolean {
        val prefs = runCatching {
            context.getSharedPreferences("CineflixPrefs", Context.MODE_PRIVATE)
        }.getOrNull()
        val isMarkedAuth = prefs?.getBoolean(PREF_SESSION_AUTHENTICATED, false) == true
        val savedPhone = prefs?.getString("user_phone", null)
        return hasProtectedAuthenticatedSession(dbDir, isMarkedAuth, savedPhone)
    }

    private fun cleanInactiveTdlibDbDirs() {
        runCatching {
            val inactive = nextAlternateTdlibDbDirName(activeDbDirName)
            val staleDir = File(context.filesDir, inactive)
            if (staleDir.exists() && !isDbDirProtectedByAuthenticatedSession(staleDir)) {
                staleDir.deleteRecursively()
            }
        }
    }

    /**
     * Ensure TDLib database and cache directory hierarchy strictly exists on disk.
     * Prevents native C++ POSIX ENOENT (errno: 2) errors when TDLib creates temp files or chunks.
     */
    fun ensureDirectoriesExist() {
        try {
            val dbDir = File(context.filesDir, activeDbDirName)
            if (!dbDir.exists()) dbDir.mkdirs()
            dbDir.setReadable(true, true)
            dbDir.setWritable(true, true)
            dbDir.setExecutable(true, true)

            val cacheBase = File(context.cacheDir, "tdlib_files")
            if (!cacheBase.exists()) cacheBase.mkdirs()
            cacheBase.setReadable(true, true)
            cacheBase.setWritable(true, true)
            cacheBase.setExecutable(true, true)

            val subdirs = listOf("temp", "videos", "documents", "thumbnails", "profile_photos")
            for (sub in subdirs) {
                val d = File(cacheBase, sub)
                if (!d.exists()) d.mkdirs()
                d.setReadable(true, true)
                d.setWritable(true, true)
                d.setExecutable(true, true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ Error ensuring TDLib directory structure: ${e.message}", e)
        }
    }

    private fun initClient() {
        synchronized(clientLifecycleLock) {
            val gen = clientGeneration.incrementAndGet()
            setParamsFailureFlow.value = null
            firebaseFallbackPendingGen.set(0)
            closedSignals[gen] = CompletableDeferred()
            Log.i(TAG, "Initializing TDLib client (gen=$gen, db=$activeDbDirName)...")
            try {
                Client.execute(TdApi.SetLogVerbosityLevel(0))
                Client.execute(TdApi.SetLogStream(TdApi.LogStreamEmpty()))
            } catch (_: Exception) {}
            com.cineflix.android.util.StorageAndRamHygiene.cleanTdlibLogFiles(context.filesDir)
            client = Client.create(
                { result ->
                    if (result is TdApi.UpdateAuthorizationState && result.authorizationState is TdApi.AuthorizationStateClosed) {
                        closedSignals.remove(gen)?.complete(Unit)
                    }
                    if (gen == clientGeneration.get()) {
                        handleResult(result, gen)
                    }
                },
                { error -> Log.e(TAG, "TDLib Error: ${error.message}", error) },
                { error -> Log.e(TAG, "TDLib Default Error: ${error.message}", error) }
            )
        }
    }

    private suspend fun recoverFromSetTdlibParametersFailure(failedGen: Int, errCode: Int, errMessage: String) {
        authMutex.withLock {
            recoverFromSetTdlibParametersFailureLocked(failedGen, errCode, errMessage)
        }
    }

    private suspend fun recoverFromSetTdlibParametersFailureLocked(failedGen: Int, errCode: Int, errMessage: String) {
        if (failedGen != clientGeneration.get() ||
            (_authState.value !is AuthState.Unknown && !isSoftRestartingClient.get())
        ) {
            return
        }

        val attempt = setParamsRecoveryAttempts.incrementAndGet()
        if (attempt > MAX_SET_PARAMS_RECOVERY_ATTEMPTS) {
            Log.e(TAG, "❌ SetTdlibParameters exhausted $MAX_SET_PARAMS_RECOVERY_ATTEMPTS recovery attempts ($errCode: $errMessage)")
            _authState.value = AuthState.Error(
                "Error inicializando almacenamiento de Telegram ($errMessage). Reinicia la aplicación."
            )
            authStateEventSeq.incrementAndGet()
            return
        }

        isClientResetting.set(true)
        try {
            val prevDirName = activeDbDirName
            val prevDirFile = File(context.filesDir, prevDirName)
            val isProtectedSession = isDbDirProtectedByAuthenticatedSession(prevDirFile)

            val oldClient = client
            val oldSig = closedSignals[failedGen]
            clientGeneration.incrementAndGet() // Detach late callbacks from failedGen
            client = null
            runCatching { oldClient?.send(TdApi.Close()) {} }

            val closedInTime = if (oldClient != null && oldSig != null) {
                withTimeoutOrNull(3_500L) { oldSig.await() } != null
            } else {
                delay(200L)
                true
            }

            if (isProtectedSession) {
                // NEVER delete or rotate away from an existing authenticated td.binlog!
                Log.w(TAG, "⚠️ SetTdlibParameters failed on protected authenticated session ($prevDirName, attempt=$attempt); retrying safely without deleting td.binlog")
                if (!closedInTime && oldSig != null) {
                    withTimeoutOrNull(2_500L) { oldSig.await() }
                }
                delay(250L)
                com.cineflix.android.util.StorageAndRamHygiene.cleanTdlibLogFiles(context.filesDir)
                ensureDirectoriesExist()
                initClient()
                return
            }

            if (closedInTime) {
                runCatching {
                    if (prevDirFile.exists()) {
                        prevDirFile.listFiles()?.forEach { f -> runCatching { f.deleteRecursively() } }
                    }
                    ensureDirectoriesExist()
                }
            } else {
                val altDir = nextAlternateTdlibDbDirName(prevDirName)
                Log.w(TAG, "⚠️ SetTdlibParameters lock held on unauthenticated $prevDirName; rotating to $altDir (attempt=$attempt)")
                persistActiveDbDirName(altDir)
                runCatching {
                    val altFile = File(context.filesDir, altDir)
                    if (altFile.exists() && !isDbDirProtectedByAuthenticatedSession(altFile)) {
                        altFile.listFiles()?.forEach { f -> runCatching { f.deleteRecursively() } }
                    }
                    ensureDirectoriesExist()
                }
                oldSig?.invokeOnCompletion {
                    if (!isDbDirProtectedByAuthenticatedSession(prevDirFile)) {
                        runCatching { prevDirFile.deleteRecursively() }
                    }
                }
            }
            initClient()
        } finally {
            isClientResetting.set(false)
        }
    }

    // ── TDLib Event Handler ───────────────────────────────────────────────────
    private fun handleResult(result: TdApi.Object, gen: Int) {
        when (result) {
            is TdApi.UpdateAuthorizationState   -> handleAuthState(result.authorizationState, gen)
            is TdApi.UpdateConnectionState      -> handleConnectionState(result.state)
            is TdApi.UpdateFile                 -> handleUpdateFile(result.file)
            is TdApi.UpdateNewMessage           -> handleNewMessage(result.message)
            is TdApi.UpdateMessageEdited        -> handleMessageEdited(result)
            is TdApi.UpdateMessageSendSucceeded -> handleMessageSendSucceeded(result)
            is TdApi.UpdateMessageSendFailed    -> handleMessageSendFailed(result)
            else -> { /* ignore */ }
        }
    }

    private fun handleConnectionState(state: TdApi.ConnectionState) {
        val mapped = when (state) {
            is TdApi.ConnectionStateReady -> ConnectionHealth.READY
            is TdApi.ConnectionStateUpdating -> ConnectionHealth.UPDATING
            is TdApi.ConnectionStateConnecting,
            is TdApi.ConnectionStateConnectingToProxy -> ConnectionHealth.CONNECTING
            is TdApi.ConnectionStateWaitingForNetwork -> ConnectionHealth.WAITING_FOR_NETWORK
            else -> ConnectionHealth.UNKNOWN
        }
        val prev = _connectionHealth.value
        _connectionHealth.value = mapped
        if (mapped == ConnectionHealth.READY || mapped == ConnectionHealth.UPDATING) {
            lastConfirmedNetworkActivityElapsedMs = android.os.SystemClock.elapsedRealtime()
        }
        if (prev != mapped) {
            Log.i(TAG, "🌐 TDLib connection state: $prev -> $mapped")
        }
    }

    private fun handleMessageSendSucceeded(upd: TdApi.UpdateMessageSendSucceeded) {
        lastConfirmedNetworkActivityElapsedMs = android.os.SystemClock.elapsedRealtime()
        pendingSendStatuses.remove(upd.oldMessageId)?.complete(Pair(true, upd.message.id))
    }

    private fun handleMessageSendFailed(upd: TdApi.UpdateMessageSendFailed) {
        Log.w(TAG, "⚠️ Message send failed (oldId=${upd.oldMessageId}): ${upd.error?.code} ${upd.error?.message}")
        pendingSendStatuses.remove(upd.oldMessageId)?.complete(Pair(false, upd.message.id))
    }

    private fun extractSeasonButtons(kb: TdApi.ReplyMarkup?, messageId: Long): List<SeasonButton> {
        if (kb !is TdApi.ReplyMarkupInlineKeyboard) return emptyList()
        val buttons = mutableListOf<SeasonButton>()
        for (row in kb.rows) {
            for (btn in row) {
                val t = btn.type
                if (t is TdApi.InlineKeyboardButtonTypeCallback) {
                    buttons.add(
                        SeasonButton(
                            text = btn.text,
                            dataBase64 = android.util.Base64.encodeToString(t.data, android.util.Base64.NO_WRAP),
                            msgId = messageId,
                        )
                    )
                }
            }
        }
        return buttons
    }

    private fun extractSeasonResponse(msg: TdApi.Message): SeasonResponse? {
        if (msg.isOutgoing) return null
        val buttons = extractSeasonButtons(msg.replyMarkup, msg.id)
        if (buttons.isEmpty()) return null
        val bodyText = (msg.content as? TdApi.MessageText)?.text?.text ?: ""
        return SeasonResponse(msg.id, msg.chatId, bodyText, buttons)
    }

    private fun handleMessageEdited(upd: TdApi.UpdateMessageEdited) {
        lastConfirmedNetworkActivityElapsedMs = android.os.SystemClock.elapsedRealtime()
        val buttons = extractSeasonButtons(upd.replyMarkup, upd.messageId)
        if (buttons.isEmpty()) return
        for ((key, listener) in inlineKeyboardListeners) {
            if (upd.chatId == listener.chatId &&
                upd.messageId > listener.afterMsgId &&
                !listener.deferred.isCompleted
            ) {
                val response = SeasonResponse(upd.messageId, upd.chatId, "", buttons)
                listener.deferred.complete(response)
                inlineKeyboardListeners.remove(key)
            }
        }
    }

    private fun handleAuthState(state: TdApi.AuthorizationState, gen: Int) {
        Log.i(TAG, "Auth state (gen=$gen): ${state.javaClass.simpleName}")
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                ensureDirectoriesExist()
                val dbPath = File(context.filesDir, activeDbDirName).absolutePath
                val cachePath = File(context.cacheDir, "tdlib_files").absolutePath
                val realDeviceModel = resolveDeviceModel(context)
                val realSystemVersion = resolveSystemVersion()
                val realLangCode = resolveSystemLanguageCode()
                Log.i(TAG, "📱 TDLib device identity: model='$realDeviceModel', os='$realSystemVersion', lang='$realLangCode'")
                // Zero-SQLite-bloat mode: auth session lives in td.binlog (~32 KB), while personal
                // Telegram chats/groups/channels/messages are NEVER persisted into a growing db.sqlite!
                client?.send(TdApi.SetTdlibParameters(
                    false, dbPath, cachePath, null,
                    false, false, false, false,
                    API_ID, API_HASH,
                    realLangCode, realDeviceModel, realSystemVersion, "11.1.3"
                )) { res ->
                    if (res is TdApi.Error && gen == clientGeneration.get()) {
                        val errMsg = res.message ?: "SetTdlibParameters error"
                        Log.e(TAG, "❌ SetTdlibParameters failed (code=${res.code}): $errMsg")
                        setParamsFailureFlow.value = SetParamsFailure(gen, res.code, errMsg)
                        scope.launch {
                            recoverFromSetTdlibParametersFailure(gen, res.code, errMsg)
                        }
                    }
                }
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                setParamsRecoveryAttempts.set(0)
                firebaseFallbackAttempted = false
                firebaseFallbackPendingGen.set(0)
                persistSessionAuthenticatedFlag(false)
                _authState.value = AuthState.WaitPhone
                authStateEventSeq.incrementAndGet()
            }
            is TdApi.AuthorizationStateWaitOtherDeviceConfirmation -> {
                setParamsRecoveryAttempts.set(0)
                firebaseFallbackPendingGen.set(0)
                _authState.value = AuthState.WaitQrCode(state.link)
                authStateEventSeq.incrementAndGet()
            }
            is TdApi.AuthorizationStateWaitCode -> {
                setParamsRecoveryAttempts.set(0)
                when (val decision = classifyAuthenticationCodeInfo(state.codeInfo, firebaseFallbackAttempted)) {
                    is CodeInfoDecision.TryFirebaseFallback -> {
                        firebaseFallbackAttempted = true
                        firebaseFallbackPendingGen.set(gen)
                        if (decision.normalizedPhone.isNotEmpty()) {
                            lastSubmittedPhone = decision.normalizedPhone
                        }
                        Log.w(TAG, "⚠️ TDLib received Firebase code type (${state.codeInfo?.type?.javaClass?.simpleName}); requesting nextType fallback...")
                        val activeClient = client
                        if (activeClient == null) {
                            firebaseFallbackPendingGen.set(0)
                            _authState.value = AuthState.AuthRejected(
                                "SEND_CODE_UNAVAILABLE: Telegram requiere vincular escaneando el Código QR del panel izquierdo desde tu móvil (Ajustes > Dispositivos > Vincular dispositivo)."
                            )
                            authStateEventSeq.incrementAndGet()
                        } else {
                            activeClient.send(
                                TdApi.ResendAuthenticationCode(
                                    TdApi.ResendCodeReasonVerificationFailed("PLAY_SERVICES_NOT_AVAILABLE")
                                )
                            ) { res ->
                                if (res is TdApi.Error && gen == clientGeneration.get()) {
                                    if (firebaseFallbackPendingGen.compareAndSet(gen, 0)) {
                                        Log.w(TAG, "⚠️ Firebase nextType fallback rejected (${res.code}): ${res.message}")
                                        _authState.value = AuthState.AuthRejected(
                                            "SEND_CODE_UNAVAILABLE: Telegram requiere vincular escaneando el Código QR del panel izquierdo desde tu móvil (Ajustes > Dispositivos > Vincular dispositivo)."
                                        )
                                        authStateEventSeq.incrementAndGet()
                                    }
                                }
                            }
                            scope.launch {
                                delay(6_000L)
                                if (gen == clientGeneration.get() && firebaseFallbackPendingGen.compareAndSet(gen, 0)) {
                                    _authState.value = AuthState.AuthRejected(
                                        "SEND_CODE_UNAVAILABLE: Telegram requiere vincular escaneando el Código QR del panel izquierdo desde tu móvil (Ajustes > Dispositivos > Vincular dispositivo)."
                                    )
                                    authStateEventSeq.incrementAndGet()
                                }
                            }
                        }
                    }
                    is CodeInfoDecision.RejectUnsupportedDelivery -> {
                        firebaseFallbackPendingGen.set(0)
                        if (decision.normalizedPhone.isNotEmpty()) {
                            lastSubmittedPhone = decision.normalizedPhone
                        }
                        lastWaitCodeHasNextType = false
                        Log.w(TAG, "⚠️ Rejecting undeliverable Firebase code state (${state.codeInfo?.type?.javaClass?.simpleName}) -> guiding user to QR")
                        _authState.value = AuthState.AuthRejected(decision.reason)
                        authStateEventSeq.incrementAndGet()
                    }
                    is CodeInfoDecision.AcceptWaitCode -> {
                        firebaseFallbackPendingGen.set(0)
                        if (decision.normalizedPhone.isNotEmpty()) {
                            lastSubmittedPhone = decision.normalizedPhone
                        }
                        lastWaitCodeHasNextType = decision.waitCode.hasNextType
                        lastCodeDeliveryState = decision.waitCode
                        Log.i(TAG, "📩 WaitCode deliveryType=${decision.waitCode.deliveryType} len=${decision.waitCode.codeLength} hasNextType=${decision.waitCode.hasNextType}")
                        _authState.value = decision.waitCode
                        authStateEventSeq.incrementAndGet()
                    }
                }
            }
            is TdApi.AuthorizationStateWaitEmailCode -> {
                setParamsRecoveryAttempts.set(0)
                firebaseFallbackPendingGen.set(0)
                val pattern = state.codeInfo?.emailAddressPattern?.trim().orEmpty()
                _authState.value = AuthState.WaitEmailCode(pattern)
                authStateEventSeq.incrementAndGet()
            }
            is TdApi.AuthorizationStateWaitPassword -> {
                setParamsRecoveryAttempts.set(0)
                firebaseFallbackPendingGen.set(0)
                lastPasswordHint = state.passwordHint?.trim().orEmpty()
                _authState.value = AuthState.WaitPassword
                authStateEventSeq.incrementAndGet()
            }
            is TdApi.AuthorizationStateWaitRegistration -> {
                setParamsRecoveryAttempts.set(0)
                firebaseFallbackPendingGen.set(0)
                _authState.value = AuthState.AuthRejected(
                    "PHONE_UNREGISTERED: Este número no tiene cuenta de Telegram registrada. Revisa el prefijo (+34...) e inténtalo de nuevo."
                )
                authStateEventSeq.incrementAndGet()
            }
            is TdApi.AuthorizationStateWaitEmailAddress,
            is TdApi.AuthorizationStateWaitPremiumPurchase -> {
                setParamsRecoveryAttempts.set(0)
                firebaseFallbackPendingGen.set(0)
                _authState.value = AuthState.AuthRejected(
                    "SETUP_EMAIL_REQUIRED: Telegram requiere vincular escaneando el Código QR del panel izquierdo desde tu móvil (Ajustes > Dispositivos > Vincular dispositivo)."
                )
                authStateEventSeq.incrementAndGet()
            }
            is TdApi.AuthorizationStateReady -> {
                setParamsRecoveryAttempts.set(0)
                cachedBotChatId = null
                lastSubmittedPhone = ""
                lastWaitCodeHasNextType = false
                firebaseFallbackAttempted = false
                firebaseFallbackPendingGen.set(0)
                lastCodeDeliveryState = AuthState.WaitCode()
                lastPasswordHint = ""
                persistSessionAuthenticatedFlag(true)
                _authState.value = AuthState.Ready
                authStateEventSeq.incrementAndGet()
                if (isSoftRestartingClient.compareAndSet(true, false)) {
                    softRestartReadyDeferred?.complete(true)
                }
                client?.send(TdApi.SetNetworkType(resolveCurrentTdlibNetworkType())) {}
                client?.send(TdApi.SetOption("online", TdApi.OptionValueBoolean(isAppInForeground))) {}

                // Disable TDLib auto-downloads & background notification tracking completely
                val emptySettings = TdApi.AutoDownloadSettings().apply { isAutoDownloadEnabled = false }
                client?.send(TdApi.SetAutoDownloadSettings(emptySettings, TdApi.NetworkTypeWiFi())) {}
                client?.send(TdApi.SetAutoDownloadSettings(emptySettings, TdApi.NetworkTypeMobile())) {}
                client?.send(TdApi.SetAutoDownloadSettings(emptySettings, TdApi.NetworkTypeMobileRoaming())) {}
                client?.send(TdApi.SetAutoDownloadSettings(emptySettings, TdApi.NetworkTypeOther())) {}
                val curLimit = boundedVideoCache.getLimitBytes().coerceAtLeast(BoundedVideoCache.ALIGNMENT_BYTES)
                val initialActive = hasActiveStreamOwners()
                val approxUsable = lastBudgetEffectiveUsableBytes.takeIf { it > 0L } ?: (curLimit * 5L)
                val initialTdlibCapBytes = BoundedVideoCache.computeDynamicTdlibMaxFilesBytes(
                    usableSpaceBytes = approxUsable,
                    cacheLimitBytes = curLimit,
                    hasActiveStream = initialActive
                )
                client?.send(TdApi.SetOption("use_storage_optimizer", TdApi.OptionValueBoolean(true))) {}
                client?.send(TdApi.SetOption("storage_max_files_size", TdApi.OptionValueInteger(initialTdlibCapBytes))) { res ->
                    if (res is TdApi.Error) {
                        Log.w(TAG, "SetOption(storage_max_files_size=$initialTdlibCapBytes) error: ${res.code} ${res.message}")
                    }
                }
                client?.send(TdApi.SetOption("notification_group_count_max", TdApi.OptionValueInteger(0))) {}
                client?.send(TdApi.SetOption("ignore_inline_thumbnails", TdApi.OptionValueBoolean(true))) {}
                client?.send(TdApi.SetOption("disable_persistent_network_statistics", TdApi.OptionValueBoolean(true))) {}

                scope.launch(Dispatchers.IO) {
                    try {
                        com.cineflix.android.util.StorageAndRamHygiene.cleanTdlibDatabaseBloat(context.filesDir)
                        var cleanedIdle = false
                        synchronized(boundedVideoCache) {
                            if (!hasActiveStreamOwners()) {
                                com.cineflix.android.util.StorageAndRamHygiene.cleanTdlibTempFiles(context.cacheDir)
                                ensureDirectoriesExist()
                                cleanedIdle = true
                            } else {
                                ensureDirectoriesExist()
                            }
                        }
                        if (cleanedIdle) {
                            optimizeStorage(0L, immunityDelaySec = 0)
                        }
                        refreshDynamicVideoCacheBudget()
                    } catch (_: Exception) {}
                }
            }
            is TdApi.AuthorizationStateLoggingOut,
            is TdApi.AuthorizationStateClosing -> {
                firebaseFallbackPendingGen.set(0)
                cachedBotChatId = null
                if (!isSoftRestartingClient.get()) {
                    _authState.value = AuthState.LoggingOut
                }
            }
            is TdApi.AuthorizationStateClosed -> {
                synchronized(clientLifecycleLock) {
                    if (gen != clientGeneration.get()) return
                    firebaseFallbackPendingGen.set(0)
                    cachedBotChatId = null
                    client = null
                    if (!isSoftRestartingClient.get()) {
                        _authState.value = AuthState.Unknown
                    }
                    initClient()
                }
            }
            else -> {}
        }
    }

    private fun handleUpdateFile(file: TdApi.File) {
        val loc = file.local
        val p = loc?.path
        if (!p.isNullOrEmpty()) {
            val deferred = filePathEmitters[file.id]
            if (deferred != null && !deferred.isCompleted) {
                deferred.complete(p)
            }
        }

        if (loc != null) {
            val nowMs = android.os.SystemClock.elapsedRealtime()
            val dlBytes = loc.downloadedSize
            if (dlBytes <= 0L) {
                fileSpeedTrackers.remove(file.id)
            } else if (loc.isDownloadingActive || loc.isDownloadingCompleted) {
                val tracker = fileSpeedTrackers[file.id]
                if (tracker == null || dlBytes < tracker.lastDownloadedBytes || (nowMs - tracker.lastRealtimeMs) > 12_000L) {
                    if (loc.isDownloadingActive) {
                        lastConfirmedNetworkActivityElapsedMs = nowMs
                    }
                    fileSpeedTrackers[file.id] = FileSpeedTracker(dlBytes, nowMs)
                } else {
                    val deltaBytes = dlBytes - tracker.lastDownloadedBytes
                    val dtMs = nowMs - tracker.lastRealtimeMs
                    if (deltaBytes > 0L) {
                        lastConfirmedNetworkActivityElapsedMs = nowMs
                    }
                    if (deltaBytes >= 524_288L && dtMs >= 80L) {
                        tracker.lastDownloadedBytes = dlBytes
                        tracker.lastRealtimeMs = nowMs
                        recordNetworkThroughputSample(deltaBytes, dtMs)
                    }
                }
            }
        }

        fileProgressMonitors[file.id]?.let { mon ->
            synchronized(mon) { mon.notifyAll() }
        }

        // Only update FileState if an active caller explicitly subscribed to this fileId
        fileStates[file.id]?.let { flow ->
            flow.value = FileState(
                path = loc?.path ?: "",
                downloadedPrefixSize = loc?.downloadedPrefixSize ?: 0L,
                downloadedSize = loc?.downloadedSize ?: 0L,
                expectedSize = file.expectedSize.toLong(),
                isCompleted = loc?.isDownloadingCompleted == true
            )
        }
    }

    private fun handleNewMessage(msg: TdApi.Message) {
        if (!msg.isOutgoing) {
            lastConfirmedNetworkActivityElapsedMs = android.os.SystemClock.elapsedRealtime()
        }
        val content = msg.content
        val isVideo = content is TdApi.MessageDocument || content is TdApi.MessageVideo
        val textBody = (content as? TdApi.MessageText)?.text?.text

        // Check if this message is a bot keyboard reply we're waiting for
        if (!msg.isOutgoing) {
            val seasonResp = extractSeasonResponse(msg)
            if (seasonResp != null) {
                for ((key, listener) in inlineKeyboardListeners) {
                    if (msg.chatId == listener.chatId &&
                        msg.id > listener.afterMsgId &&
                        !listener.deferred.isCompleted
                    ) {
                        listener.deferred.complete(seasonResp)
                        inlineKeyboardListeners.remove(key)
                    }
                }
            }
        }

        // Notify active video collectors (deduplicated by msgId + detect completion/empty bot text)
        if (!msg.isOutgoing) {
            for ((_, collector) in msgCollectors) {
                if (msg.chatId == collector.chatId && msg.id > collector.afterMsgId) {
                    if (isVideo) {
                        val info = extractVideoInfo(msg)
                        if (info != null) {
                            synchronized(collector.videos) {
                                if (collector.seenMsgIds.add(info.msgId)) {
                                    collector.videos.add(info)
                                }
                            }
                            collector.lastReceived = System.currentTimeMillis()
                        }
                    } else if (!textBody.isNullOrBlank()) {
                        if (isBotCompletionReply(textBody)) {
                            collector.completionSeen = true
                        } else if (isBotEmptyOrNotFoundReply(textBody)) {
                            collector.emptyReplySeen = true
                        }
                    }
                }
            }
        }

        // Pre-cache fileId for instant playback (bounded to max 300 entries in RAM)
        if (isVideo) {
            val info = extractVideoInfo(msg) ?: return
            val cacheKey = "${msg.chatId}:${msg.id}"
            cacheMessageFileMeta(cacheKey, info.fileId, info.mimeType, info.fileSize)
        }
    }

    private fun extractVideoInfo(msg: TdApi.Message): VideoInfo? {
        return try {
            when (val c = msg.content) {
                is TdApi.MessageDocument -> {
                    val doc = c.document
                    val mime = doc.mimeType
                    val isMultipart = Regex("""\.(?:part0*\d+|0*\d+)$""", RegexOption.IGNORE_CASE).containsMatchIn(doc.fileName)
                    val isMedia = mime.contains("video") ||
                            doc.fileName.endsWith(".mp4") ||
                            doc.fileName.endsWith(".mkv") ||
                            doc.fileName.endsWith(".avi") ||
                            isMultipart
                    if (!isMedia) return null
                    VideoInfo(
                        msgId    = msg.id,
                        chatId   = msg.chatId,
                        fileId   = doc.document.id,
                        fileName = doc.fileName,
                        fileSize = doc.document.size,
                        mimeType = mime.ifEmpty { "video/mp4" },
                        caption  = c.caption.text,
                        date     = msg.date,
                    )
                }
                is TdApi.MessageVideo -> {
                    val vid = c.video
                    VideoInfo(
                        msgId       = msg.id,
                        chatId      = msg.chatId,
                        fileId      = vid.video.id,
                        fileName    = vid.fileName,
                        fileSize    = vid.video.size,
                        mimeType    = vid.mimeType.ifEmpty { "video/mp4" },
                        caption     = c.caption.text,
                        date        = msg.date,
                        durationSec = vid.duration,
                        width       = vid.width,
                        height      = vid.height,
                    )
                }
                else -> null
            }
        } catch (e: Exception) { null }
    }

    // ── Auth Operations (Serialized & Self-Healing) ──────────────────────────

    private suspend fun awaitNonUnknownAuthState(timeoutMs: Long = 8_000L): AuthState {
        val cur = _authState.value
        if (cur !is AuthState.Unknown && cur !is AuthState.LoggingOut) return cur
        return withTimeoutOrNull(timeoutMs) {
            authState.first { it !is AuthState.Unknown && it !is AuthState.LoggingOut }
        } ?: _authState.value
    }

    private suspend fun awaitFreshClientWaitPhoneOrReadyLocked(timeoutMs: Long = 8_000L): AuthState? {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val cur = _authState.value
            if (cur is AuthState.WaitPhone || cur is AuthState.Ready || cur is AuthState.Error) {
                return cur
            }
            val activeGen = clientGeneration.get()
            val pendingFail = setParamsFailureFlow.value
            if (pendingFail != null && pendingFail.gen == activeGen) {
                setParamsFailureFlow.value = null
                recoverFromSetTdlibParametersFailureLocked(pendingFail.gen, pendingFail.code, pendingFail.message)
                continue
            }
            val remaining = deadline - android.os.SystemClock.elapsedRealtime()
            if (remaining <= 0L) return _authState.value
            withTimeoutOrNull(remaining.coerceAtMost(250L)) {
                merge(
                    authState.filter { it is AuthState.WaitPhone || it is AuthState.Ready || it is AuthState.Error },
                    setParamsFailureFlow.filterNotNull().filter { it.gen == activeGen }
                ).first()
            }
        }
    }

    /**
     * Resets an unauthenticated TDLib session back to AuthState.WaitPhone.
     * Safe against stalled MTProto queries ("Another authorization query has started"), SetTdlibParameters
     * inline lock recovery (zero authMutex deadlock), and strictly preserves authenticated td.binlog*.
     */
    private suspend fun resetUnauthenticatedClientLocked(): Boolean {
        if (_authState.value is AuthState.Ready) return false
        Log.i(TAG, "Resetting unauthenticated TDLib client (current=${_authState.value})...")
        lastWaitCodeHasNextType = false
        firebaseFallbackAttempted = false
        firebaseFallbackPendingGen.set(0)
        lastCodeDeliveryState = AuthState.WaitCode()
        lastPasswordHint = ""

        val currentDbDir = File(context.filesDir, activeDbDirName)
        val isProtectedSession = isDbDirProtectedByAuthenticatedSession(currentDbDir)

        val oldClient = client
        if (oldClient != null && !isProtectedSession) {
            val destroyOk = CompletableDeferred<Boolean>()
            oldClient.send(TdApi.Destroy()) { res ->
                destroyOk.complete(res !is TdApi.Error)
            }
            val accepted = withTimeoutOrNull(2_500L) { destroyOk.await() } == true
            if (accepted) {
                val reached = awaitFreshClientWaitPhoneOrReadyLocked(5_500L)
                if (reached is AuthState.WaitPhone) {
                    return true
                }
                if (reached is AuthState.Ready) {
                    return false
                }
            }
        }

        if (_authState.value is AuthState.Ready) return false

        // Hard fallback when Destroy() was rejected ("Another authorization query has started"), timed out, or session is protected
        Log.w(TAG, "Recreating TDLib client safely (protectedSession=$isProtectedSession)...")
        isClientResetting.set(true)
        try {
            val oldGen = clientGeneration.get()
            val oldClosedSignal = closedSignals[oldGen]
            clientGeneration.incrementAndGet() // Silence any late state mutations from oldClient
            client = null
            _authState.value = AuthState.Unknown
            setParamsRecoveryAttempts.set(0)
            runCatching { oldClient?.send(TdApi.Close()) {} }

            val closedCleanly = if (oldClient != null && oldClosedSignal != null) {
                withTimeoutOrNull(3_500L) { oldClosedSignal.await() } != null
            } else {
                delay(200L)
                true
            }

            if (isProtectedSession) {
                // NEVER delete or rotate away from an existing authenticated td.binlog!
                if (!closedCleanly && oldClosedSignal != null) {
                    withTimeoutOrNull(2_500L) { oldClosedSignal.await() }
                }
                delay(200L)
                com.cineflix.android.util.StorageAndRamHygiene.cleanTdlibLogFiles(context.filesDir)
                ensureDirectoriesExist()
                initClient()
                val freshProtected = awaitFreshClientWaitPhoneOrReadyLocked(8_000L)
                return freshProtected is AuthState.WaitPhone
            }

            if (closedCleanly) {
                try {
                    val dbDir = File(context.filesDir, activeDbDirName)
                    if (dbDir.exists() && !isDbDirProtectedByAuthenticatedSession(dbDir)) {
                        dbDir.listFiles()?.forEach { f -> runCatching { f.deleteRecursively() } }
                    }
                    ensureDirectoriesExist()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed cleaning unauthenticated $activeDbDirName: ${e.message}")
                }
            } else {
                // oldClient C++ thread is still holding flock on td.binlog; switch to alternate DB directory
                // so the new Client never collides on td.binlog lock, and delete old dir once Close finishes.
                val lockedDirName = activeDbDirName
                val lockedDirFile = File(context.filesDir, lockedDirName)
                val nextDirName = nextAlternateTdlibDbDirName(lockedDirName)
                Log.w(TAG, "Old TDLib client gen=$oldGen still closing; rotating DB dir $lockedDirName -> $nextDirName")
                persistActiveDbDirName(nextDirName)
                runCatching {
                    val nextDir = File(context.filesDir, nextDirName)
                    if (nextDir.exists() && !isDbDirProtectedByAuthenticatedSession(nextDir)) {
                        nextDir.listFiles()?.forEach { f -> runCatching { f.deleteRecursively() } }
                    }
                    ensureDirectoriesExist()
                }
                oldClosedSignal?.invokeOnCompletion {
                    if (!isDbDirProtectedByAuthenticatedSession(lockedDirFile)) {
                        runCatching { lockedDirFile.deleteRecursively() }
                    }
                }
            }

            initClient()
            val freshState = awaitFreshClientWaitPhoneOrReadyLocked(8_000L)
            return freshState is AuthState.WaitPhone
        } finally {
            isClientResetting.set(false)
        }
    }

    private suspend fun executeAuthFunctionAndAwaitLocked(
        request: TdApi.Function<*>,
        timeoutMs: Long = 18_000L,
        mapTargetState: (AuthState) -> String?
    ): Result<String> = coroutineScope {
        val activeClient = client ?: return@coroutineScope Result.failure(
            IllegalStateException("Cliente TDLib reiniciándose. Inténtalo de nuevo.")
        )
        val outcome = CompletableDeferred<Result<String>>()

        val stateWatcher = launch {
            authState.collect { st ->
                if (st is AuthState.AuthRejected) {
                    if (outcome.complete(Result.failure(IllegalStateException(st.reason)))) {
                        cancel()
                    }
                    return@collect
                }
                if (st is AuthState.Error) {
                    if (outcome.complete(Result.failure(IllegalStateException(st.message)))) {
                        cancel()
                    }
                    return@collect
                }
                val mapped = mapTargetState(st)
                if (mapped != null) {
                    if (outcome.complete(Result.success(mapped))) {
                        cancel()
                    }
                }
            }
        }

        activeClient.send(request) { res ->
            if (res is TdApi.Error) {
                outcome.complete(Result.failure(IllegalStateException(res.message ?: "Error de Telegram")))
            }
        }

        val finalRes = withTimeoutOrNull(timeoutMs) {
            outcome.await()
        } ?: Result.failure(IllegalStateException("TIMEOUT: Tiempo de espera agotado conectando con Telegram."))

        stateWatcher.cancel()

        // If TDLib landed in AuthRejected (e.g. WaitRegistration / WaitEmailAddress / Firebase), clean up back to WaitPhone
        if (_authState.value is AuthState.AuthRejected) {
            resetUnauthenticatedClientLocked()
        }
        finalRes
    }

    fun formatCurrentAuthStateString(): String {
        return when (val s = _authState.value) {
            is AuthState.Ready         -> "READY"
            is AuthState.WaitPhone     -> "WAIT_PHONE"
            is AuthState.WaitCode      -> "WAIT_CODE"
            is AuthState.WaitEmailCode -> "WAIT_EMAIL_CODE|${s.emailPattern}"
            is AuthState.WaitPassword  -> "WAIT_PASSWORD"
            is AuthState.WaitQrCode    -> "WAIT_QR|${s.link}"
            is AuthState.AuthRejected  -> "AUTH_REJECTED|${s.reason}"
            is AuthState.Error         -> "ERROR: ${s.message}"
            else                       -> "UNKNOWN"
        }
    }

    suspend fun resetAuthSessionSuspend(): Result<String> {
        awaitNonUnknownAuthState(8_000L)
        return authMutex.withLock {
            val cur = awaitNonUnknownAuthState(2_500L)
            if (cur is AuthState.Ready) return@withLock Result.success("READY")
            lastSubmittedPhone = ""
            if (cur is AuthState.WaitPhone) return@withLock Result.success("WAIT_PHONE")
            val ok = resetUnauthenticatedClientLocked()
            if (ok || _authState.value is AuthState.WaitPhone) {
                Result.success("WAIT_PHONE")
            } else {
                Result.success(formatCurrentAuthStateString())
            }
        }
    }

    suspend fun requestQrLoginSuspend(forceReset: Boolean = false): Result<String> {
        awaitNonUnknownAuthState(8_000L)
        return authMutex.withLock {
            val cur = awaitNonUnknownAuthState(2_500L)
            when (cur) {
                is AuthState.Ready -> return@withLock Result.success("READY")
                is AuthState.WaitPassword -> return@withLock Result.success("WAIT_PASSWORD")
                is AuthState.WaitQrCode -> {
                    if (!forceReset && cur.link.isNotBlank()) {
                        // Already in WaitQrCode with a live token — return immediately without colliding in TDLib!
                        return@withLock Result.success("WAIT_QR|${cur.link}")
                    }
                    resetUnauthenticatedClientLocked()
                }
                is AuthState.WaitCode,
                is AuthState.WaitEmailCode -> {
                    if (!forceReset) {
                        return@withLock Result.success(formatCurrentAuthStateString())
                    }
                    resetUnauthenticatedClientLocked()
                }
                is AuthState.AuthRejected,
                is AuthState.Error -> {
                    resetUnauthenticatedClientLocked()
                }
                else -> {}
            }

            if (_authState.value !is AuthState.WaitPhone) {
                val resetOk = resetUnauthenticatedClientLocked()
                if (_authState.value is AuthState.Ready) return@withLock Result.success("READY")
                if (!resetOk && _authState.value !is AuthState.WaitPhone) {
                    return@withLock Result.failure(IllegalStateException("No se pudo iniciar la sesión QR. Revisa tu conexión."))
                }
            }

            val firstTry = executeAuthFunctionAndAwaitLocked(
                request = TdApi.RequestQrCodeAuthentication(LongArray(0)),
                timeoutMs = 15_000L
            ) { st ->
                when (st) {
                    is AuthState.WaitQrCode   -> if (st.link.isNotBlank()) "WAIT_QR|${st.link}" else null
                    is AuthState.Ready        -> "READY"
                    is AuthState.WaitPassword -> "WAIT_PASSWORD"
                    else -> null
                }
            }

            if (firstTry.isFailure && isTransientAuthQueryConflict(firstTry.exceptionOrNull()?.message)) {
                val curAfter = _authState.value
                if (curAfter is AuthState.WaitQrCode && curAfter.link.isNotBlank()) {
                    return@withLock Result.success("WAIT_QR|${curAfter.link}")
                }
                Log.w(TAG, "QR request hit transient conflict (${firstTry.exceptionOrNull()?.message}), self-healing...")
                if (resetUnauthenticatedClientLocked()) {
                    return@withLock executeAuthFunctionAndAwaitLocked(
                        request = TdApi.RequestQrCodeAuthentication(LongArray(0)),
                        timeoutMs = 15_000L
                    ) { st ->
                        when (st) {
                            is AuthState.WaitQrCode   -> if (st.link.isNotBlank()) "WAIT_QR|${st.link}" else null
                            is AuthState.Ready        -> "READY"
                            is AuthState.WaitPassword -> "WAIT_PASSWORD"
                            else -> null
                        }
                    }
                }
            }
            firstTry
        }
    }

    suspend fun loginWithPhoneSuspend(rawPhone: String): Result<String> {
        val normalizedPhone = normalizePhoneInput(rawPhone)
        if (normalizedPhone.isEmpty()) {
            return Result.failure(
                IllegalArgumentException("PHONE_NUMBER_INVALID: Introduce tu número completo con prefijo internacional (ej: +34 612 345 678).")
            )
        }

        awaitNonUnknownAuthState(8_000L)
        return authMutex.withLock {
            val cur = awaitNonUnknownAuthState(2_500L)
            if (cur is AuthState.Ready) {
                return@withLock Result.success("READY")
            }

            // Same phone already in WaitCode AND TDLib offers a nextType (e.g. SMS fallback): try ResendAuthenticationCode first
            if (cur is AuthState.WaitCode && normalizedPhone == lastSubmittedPhone && lastWaitCodeHasNextType) {
                Log.i(TAG, "Resending authentication code via nextType for $normalizedPhone...")
                val seqBeforeResend = authStateEventSeq.get()
                val resendDone = CompletableDeferred<TdApi.Object?>()
                client?.send(TdApi.ResendAuthenticationCode(TdApi.ResendCodeReasonUserRequest())) { res ->
                    resendDone.complete(res)
                }
                val resendRes = withTimeoutOrNull(10_000L) { resendDone.await() }
                if (resendRes is TdApi.Ok) {
                    val waitDeadline = android.os.SystemClock.elapsedRealtime() + 7_500L
                    while (android.os.SystemClock.elapsedRealtime() < waitDeadline) {
                        if (authStateEventSeq.get() > seqBeforeResend && firebaseFallbackPendingGen.get() == 0) {
                            break
                        }
                        delay(60L)
                    }
                    if (_authState.value is AuthState.AuthRejected) {
                        val reason = (_authState.value as AuthState.AuthRejected).reason
                        resetUnauthenticatedClientLocked()
                        return@withLock Result.failure(IllegalStateException(reason))
                    }
                    val updated = formatCurrentAuthStateString()
                    return@withLock Result.success(if (updated == "UNKNOWN") "WAIT_CODE" else updated)
                }
                val resendErrMsg = (resendRes as? TdApi.Error)?.message
                if (isFloodWaitError(resendErrMsg)) {
                    // Keep existing WaitCode session alive so previously sent app code stays valid!
                    return@withLock Result.failure(IllegalStateException(resendErrMsg ?: "FLOOD_WAIT_60"))
                }
                Log.w(TAG, "ResendAuthenticationCode failed ($resendErrMsg), resetting to send fresh code...")
            }

            // If TDLib is in WaitQrCode, WaitCode (different phone or no nextType), WaitEmailCode, WaitPassword, or AuthRejected -> clean reset!
            if (_authState.value !is AuthState.WaitPhone) {
                val resetOk = resetUnauthenticatedClientLocked()
                if (!resetOk && _authState.value !is AuthState.WaitPhone) {
                    if (_authState.value is AuthState.Ready) return@withLock Result.success("READY")
                    return@withLock Result.failure(
                        IllegalStateException("Error preparando la conexión con Telegram. Revisa tu internet e inténtalo de nuevo.")
                    )
                }
            }

            suspend fun attemptSetPhone(): Result<String> {
                firebaseFallbackAttempted = false
                return executeAuthFunctionAndAwaitLocked(
                    request = TdApi.SetAuthenticationPhoneNumber(normalizedPhone, buildSafePhoneAuthSettings()),
                    timeoutMs = 20_000L
                ) { st ->
                    when (st) {
                        is AuthState.WaitCode      -> "WAIT_CODE"
                        is AuthState.WaitEmailCode -> "WAIT_EMAIL_CODE|${st.emailPattern}"
                        is AuthState.WaitPassword  -> "WAIT_PASSWORD"
                        is AuthState.Ready         -> "READY"
                        else -> null
                    }
                }
            }

            var attempt = attemptSetPhone()
            if (attempt.isFailure && isTransientAuthQueryConflict(attempt.exceptionOrNull()?.message)) {
                Log.w(TAG, "SetAuthenticationPhoneNumber hit transient conflict (${attempt.exceptionOrNull()?.message}), self-healing...")
                if (resetUnauthenticatedClientLocked()) {
                    attempt = attemptSetPhone()
                }
            }

            if (attempt.isSuccess) {
                lastSubmittedPhone = normalizedPhone
            }
            attempt
        }
    }

    suspend fun signInWithCodeSuspend(rawCode: String): Result<String> {
        val cleanCode = sanitizeVerificationCode(rawCode)
        if (cleanCode.isEmpty()) {
            return Result.failure(IllegalArgumentException("PHONE_CODE_INVALID: Introduce el código recibido."))
        }

        awaitNonUnknownAuthState(4_000L)
        return authMutex.withLock {
            val cur = awaitNonUnknownAuthState(2_000L)
            when (cur) {
                is AuthState.Ready -> return@withLock Result.success("READY")
                is AuthState.WaitPassword -> return@withLock Result.success("WAIT_PASSWORD")
                is AuthState.WaitEmailCode -> {
                    return@withLock executeAuthFunctionAndAwaitLocked(
                        request = TdApi.CheckAuthenticationEmailCode(TdApi.EmailAddressAuthenticationCode(cleanCode)),
                        timeoutMs = 18_000L
                    ) { st ->
                        when (st) {
                            is AuthState.Ready        -> "READY"
                            is AuthState.WaitPassword -> "WAIT_PASSWORD"
                            is AuthState.WaitCode     -> "WAIT_CODE"
                            else -> null
                        }
                    }
                }
                is AuthState.WaitCode -> {
                    return@withLock executeAuthFunctionAndAwaitLocked(
                        request = TdApi.CheckAuthenticationCode(cleanCode),
                        timeoutMs = 18_000L
                    ) { st ->
                        when (st) {
                            is AuthState.Ready        -> "READY"
                            is AuthState.WaitPassword -> "WAIT_PASSWORD"
                            else -> null
                        }
                    }
                }
                else -> {
                    return@withLock Result.failure(
                        IllegalStateException("CHECKAUTHENTICATIONCODE UNEXPECTED: La sesión de verificación cambió o expiró. Pulsa Reenviar o Cambiar número.")
                    )
                }
            }
        }
    }

    suspend fun signInWithPasswordSuspend(password: String): Result<String> {
        if (password.isEmpty()) {
            return Result.failure(IllegalArgumentException("PASSWORD_HASH_INVALID: Introduce tu contraseña 2FA."))
        }
        awaitNonUnknownAuthState(4_000L)
        return authMutex.withLock {
            val cur = awaitNonUnknownAuthState(2_000L)
            if (cur is AuthState.Ready) {
                return@withLock Result.success("READY")
            }
            if (cur !is AuthState.WaitPassword) {
                return@withLock Result.failure(
                    IllegalStateException("La sesión cambió antes de verificar la contraseña. Vuelve atrás e inténtalo de nuevo.")
                )
            }
            executeAuthFunctionAndAwaitLocked(
                request = TdApi.CheckAuthenticationPassword(password),
                timeoutMs = 18_000L
            ) { st ->
                when (st) {
                    is AuthState.Ready -> "READY"
                    else -> null
                }
            }
        }
    }

    // Legacy callback wrappers preserved for compatibility
    fun requestQrLogin(onError: (String) -> Unit) {
        scope.launch {
            requestQrLoginSuspend(forceReset = false).onFailure { onError(it.message ?: "Error QR") }
        }
    }

    fun sendPhone(phone: String, onError: (String) -> Unit) {
        scope.launch {
            loginWithPhoneSuspend(phone).onFailure { onError(it.message ?: "Error enviando teléfono") }
        }
    }

    fun sendCode(code: String, onError: (String) -> Unit) {
        scope.launch {
            signInWithCodeSuspend(code).onFailure { onError(it.message ?: "Error verificando código") }
        }
    }

    fun sendPassword(password: String, onError: (String) -> Unit) {
        scope.launch {
            signInWithPasswordSuspend(password).onFailure { onError(it.message ?: "Error verificando contraseña") }
        }
    }

    suspend fun logoutSuspend(): String = authMutex.withLock {
        lastSubmittedPhone = ""
        lastWaitCodeHasNextType = false
        firebaseFallbackAttempted = false
        lastCodeDeliveryState = AuthState.WaitCode()
        lastPasswordHint = ""
        cachedBotChatId = null
        persistSessionAuthenticatedFlag(false)
        runCatching {
            context.getSharedPreferences("CineflixPrefs", Context.MODE_PRIVATE)
                .edit()
                .remove("user_phone")
                .remove("tg_session")
                .putBoolean(PREF_SESSION_AUTHENTICATED, false)
                .apply()
        }
        val c = client
        if (c == null) {
            _authState.value = AuthState.Unknown
            resetUnauthenticatedClientLocked()
            return@withLock "WAIT_PHONE"
        }
        val done = CompletableDeferred<TdApi.Object?>()
        c.send(TdApi.LogOut()) { res -> done.complete(res) }
        val logOutRes = withTimeoutOrNull(5_000L) { done.await() }
        if (logOutRes == null || logOutRes is TdApi.Error) {
            _authState.value = AuthState.Unknown
            resetUnauthenticatedClientLocked()
        } else {
            withTimeoutOrNull(6_000L) {
                authState.first { it is AuthState.WaitPhone }
            }
        }
        "WAIT_PHONE"
    }

    fun logout(onDone: () -> Unit) {
        scope.launch {
            logoutSuspend()
            onDone()
        }
    }

    fun getMe(onResult: (TdApi.User?) -> Unit) {
        client?.send(TdApi.GetMe()) { result ->
            onResult(if (result is TdApi.User) result else null)
        }
    }

    // ── Bot Operations ────────────────────────────────────────────────────────

    private suspend fun openBotChatAndFetchAnchorMsgId(chatId: Long): Long {
        val c = client ?: return 0L
        val openDef = CompletableDeferred<Unit>()
        c.send(TdApi.OpenChat(chatId)) { openDef.complete(Unit) }
        withTimeoutOrNull(1_500L) { openDef.await() }

        val anchorDef = CompletableDeferred<Long>()
        c.send(TdApi.GetChatHistory(chatId, 0L, 0, 1, false)) { hist ->
            val lastId = if (hist is TdApi.Messages && hist.messages.isNotEmpty()) {
                hist.messages[0].id
            } else {
                0L
            }
            anchorDef.complete(lastId)
        }
        return withTimeoutOrNull(4_000L) { anchorDef.await() } ?: 0L
    }

    private suspend fun fetchRecentBotMessages(chatId: Long, limit: Int = 25): List<TdApi.Message> {
        val c = client ?: return emptyList()
        val def = CompletableDeferred<List<TdApi.Message>>()
        c.send(TdApi.GetChatHistory(chatId, 0L, 0, limit, false)) { hist ->
            if (hist is TdApi.Messages) {
                def.complete(hist.messages.toList())
            } else {
                def.complete(emptyList())
            }
        }
        return withTimeoutOrNull(5_000L) { def.await() } ?: emptyList()
    }

    private suspend fun mergeHistoryVideosIntoCollector(
        chatId: Long,
        collector: MsgCollector,
        limit: Int = 40
    ): Int {
        val recent = fetchRecentBotMessages(chatId, limit)
        var newlyAdded = 0
        for (m in recent) {
            if (m.id <= collector.afterMsgId) continue
            if (m.isOutgoing) continue
            val info = extractVideoInfo(m)
            if (info != null) {
                val added = synchronized(collector.videos) {
                    if (collector.seenMsgIds.add(info.msgId)) {
                        collector.videos.add(info)
                        true
                    } else {
                        false
                    }
                }
                if (added) {
                    newlyAdded++
                    collector.lastReceived = System.currentTimeMillis()
                    cacheMessageFileMeta("${info.chatId}:${info.msgId}", info.fileId, info.mimeType, info.fileSize)
                }
            } else {
                val txt = (m.content as? TdApi.MessageText)?.text?.text
                if (isBotCompletionReply(txt)) {
                    collector.completionSeen = true
                } else if (isBotEmptyOrNotFoundReply(txt)) {
                    collector.emptyReplySeen = true
                }
            }
        }
        return newlyAdded
    }

    /** Send /start <payload> to bot, wait for inline keyboard reply (live updates + GetChatHistory fallback) */
    suspend fun sendBotCommand(payload: String): SeasonResponse? = withContext(Dispatchers.IO) {
        if (!ensureReady()) {
            throw IllegalStateException("AUTH_REQUIRED: No hay sesión activa en Telegram.")
        }
        ensureLiveConnection(forceSocketReset = false, reason = "sendBotCommand")
        val chatId = getBotChatId() ?: throw IllegalStateException("BOT_NOT_FOUND: No se pudo conectar con @$BOT_USERNAME")
        val anchorMsgId = openBotChatAndFetchAnchorMsgId(chatId)
        val deferred = CompletableDeferred<SeasonResponse?>()

        // Register a keyboard-reply listener BEFORE sending the command
        val listenerKey = "kbd_${listenerKeySeq.incrementAndGet()}"
        inlineKeyboardListeners[listenerKey] = InlineKeyboardListener(chatId, anchorMsgId, deferred)
        val genBeforeSend = clientGeneration.get()
        val sendCleanedUp = java.util.concurrent.atomic.AtomicBoolean(false)
        val trackedTempMsgId = java.util.concurrent.atomic.AtomicReference<Long?>(null)
        val sendStatusDef = java.util.concurrent.atomic.AtomicReference<CompletableDeferred<Pair<Boolean, Long>>?>(null)
        try {
            val text = TdApi.FormattedText("/start $payload", emptyArray())
            val activeClient = client ?: return@withContext null
            val sendAck = CompletableDeferred<TdApi.Object?>()
            activeClient.send(
                TdApi.SendMessage(
                    chatId, null, null, null, null,
                    TdApi.InputMessageText(text, null, false)
                )
            ) { sendResult ->
                if (!sendCleanedUp.get() && sendResult is TdApi.Message && sendResult.sendingState != null) {
                    val statusDef = CompletableDeferred<Pair<Boolean, Long>>()
                    trackedTempMsgId.set(sendResult.id)
                    sendStatusDef.set(statusDef)
                    pendingSendStatuses[sendResult.id] = statusDef
                    if (sendCleanedUp.get()) {
                        pendingSendStatuses.remove(sendResult.id)
                    }
                }
                sendAck.complete(sendResult)
            }

            val sendResult = withTimeoutOrNull(10_000L) { sendAck.await() }
            if (sendResult == null || sendResult is TdApi.Error) {
                val errDetail = (sendResult as? TdApi.Error)?.let { "${it.code} - ${it.message}" } ?: "timeout"
                Log.e(TAG, "SendMessage /start error: $errDetail")
                return@withContext null
            }

            // Parallel fallback: flush stuck pending sends & poll GetChatHistory in case UpdateNewMessage
            // was missed during a background reconnect gap.
            coroutineScope {
                val historyPoller = launch {
                    var nudgedPending = false
                    var effectiveAnchorMsgId = anchorMsgId
                    val startedAt = android.os.SystemClock.elapsedRealtime()
                    delay(1_800L)
                    while (isActive && !deferred.isCompleted) {
                        val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                        val pendingDef = sendStatusDef.get()
                        if (pendingDef != null && pendingDef.isCompleted) {
                            val (ok, realSentId) = pendingDef.await()
                            if (!ok) {
                                Log.w(TAG, "⚠️ /start message failed delivery — stopping wait")
                                deferred.complete(null)
                                break
                            }
                            if (realSentId > effectiveAnchorMsgId) {
                                effectiveAnchorMsgId = realSentId
                            }
                        } else if (!nudgedPending && elapsed >= 5_500L && pendingDef != null) {
                            nudgedPending = true
                            Log.w(TAG, "⚠️ /start message still pending after ${elapsed}ms — forcing TDLib socket reset")
                            ensureLiveConnection(forceSocketReset = true, reason = "sendBotCommand-pending-stuck")
                            if (clientGeneration.get() != genBeforeSend) {
                                // Client recycled while message was still unsent (useMessageDatabase=false)
                                Log.w(TAG, "⚠️ TDLib client recycled while /start was pending — aborting stale wait")
                                deferred.complete(null)
                                break
                            }
                        }
                        // Only poll history when we have a valid positive anchor to avoid returning stale bot menus
                        if (effectiveAnchorMsgId > 0L) {
                            val recent = fetchRecentBotMessages(chatId, 8)
                            for (m in recent) {
                                if (m.id <= effectiveAnchorMsgId) continue
                                val resp = extractSeasonResponse(m)
                                if (resp != null) {
                                    deferred.complete(resp)
                                    return@launch
                                }
                            }
                        }
                        delay(2_200L)
                    }
                }
                try {
                    // Wait up to 120s for the bot to reply with the keyboard (un-analyzed series take time to index)
                    withTimeoutOrNull(120_000L) { deferred.await() }
                } finally {
                    historyPoller.cancel()
                }
            }
        } finally {
            sendCleanedUp.set(true)
            inlineKeyboardListeners.remove(listenerKey)
            trackedTempMsgId.get()?.let { pendingSendStatuses.remove(it) }
        }
    }

    /**
     * Click an inline button (season) and wait for the bot to finish sending episode videos.
     * Web equivalent: clickInlineButton(msgId, data) + getVideoMessages()
     * Smart-wait: stops 1.5s after last video (or on completion message), with GetChatHistory fallback.
     */
    suspend fun clickInlineButton(chatId: Long, msgId: Long, dataBase64: String): List<VideoInfo> =
        withContext(Dispatchers.IO) {
            if (!ensureReady()) {
                throw IllegalStateException("AUTH_REQUIRED: No hay sesión activa en Telegram.")
            }
            ensureLiveConnection(forceSocketReset = false, reason = "clickInlineButton")
            val effectiveChatId = if (chatId != 0L) chatId else (getBotChatId()
                ?: throw IllegalStateException("BOT_NOT_FOUND: No se pudo conectar con @$BOT_USERNAME"))
            val latestAnchor = openBotChatAndFetchAnchorMsgId(effectiveChatId)
            val afterMsgId = maxOf(msgId, latestAnchor)
            val dataBytes = android.util.Base64.decode(dataBase64, android.util.Base64.DEFAULT)
            val collectorKey = "click_${listenerKeySeq.incrementAndGet()}"
            val collector = MsgCollector(chatId = effectiveChatId, afterMsgId = afterMsgId)
            msgCollectors[collectorKey] = collector
            try {
                suspend fun dispatchCallbackQuery(): TdApi.Object? {
                    val activeClient = client ?: return null
                    val cbDef = CompletableDeferred<TdApi.Object?>()
                    activeClient.send(
                        TdApi.GetCallbackQueryAnswer(
                            effectiveChatId, msgId, TdApi.CallbackQueryPayloadData(dataBytes)
                        )
                    ) { result ->
                        cbDef.complete(result)
                    }
                    // Must exceed Telegram's 10s BOT_RESPONSE_TIMEOUT so slow bots never trigger false retries
                    return withTimeoutOrNull(11_500L) { cbDef.await() }
                }

                // Send callback query — videoclubpacobot often returns BOT_RESPONSE_TIMEOUT while still sending episodes.
                // Only bounce sockets & retry once if TDLib timed out locally AND a live probe confirms the socket is dead!
                var cbResult = dispatchCallbackQuery()
                if (cbResult == null) {
                    val alreadyGotVideos = synchronized(collector.videos) { collector.videos.isNotEmpty() }
                    if (!alreadyGotVideos && !probeNetworkAlive(2_500L)) {
                        Log.w(TAG, "GetCallbackQueryAnswer timed out on dead socket — refreshing TDLib sockets and retrying once")
                        ensureLiveConnection(forceSocketReset = true, reason = "clickInlineButton-timeout")
                        cbResult = dispatchCallbackQuery()
                    }
                }
                if (cbResult is TdApi.CallbackQueryAnswer) {
                    Log.d(TAG, "GetCallbackQueryAnswer OK (${cbResult.text})")
                    if (isBotEmptyOrNotFoundReply(cbResult.text)) {
                        return@withContext emptyList()
                    }
                } else if (cbResult is TdApi.Error) {
                    Log.w(TAG, "GetCallbackQueryAnswer error (${cbResult.code}): ${cbResult.message} — still waiting for bot messages")
                }

                // Smart wait: stop 1.5s after last video (or on completion reply) OR after 90s max
                val silenceMs = 1_500L
                val maxWait   = 90_000L
                val start     = System.currentTimeMillis()
                var lastHistoryPollAt = start
                while (System.currentTimeMillis() - start < maxWait) {
                    delay(200)
                    val now = System.currentTimeMillis()
                    val since = now - collector.lastReceived
                    var hasVideos = synchronized(collector.videos) { collector.videos.isNotEmpty() }

                    // Periodically verify via GetChatHistory if live updates haven't delivered yet
                    if ((!hasVideos && now - lastHistoryPollAt >= 3_000L) ||
                        (hasVideos && since >= silenceMs && !collector.completionSeen && now - lastHistoryPollAt >= 2_500L)
                    ) {
                        lastHistoryPollAt = now
                        mergeHistoryVideosIntoCollector(effectiveChatId, collector, limit = 60)
                        hasVideos = synchronized(collector.videos) { collector.videos.isNotEmpty() }
                    }

                    if (hasVideos && (collector.completionSeen || (now - collector.lastReceived) >= silenceMs)) {
                        break
                    }
                    if (!hasVideos && collector.emptyReplySeen && now - start >= 2_600L) {
                        break
                    }
                }
                if (synchronized(collector.videos) { collector.videos.isEmpty() }) {
                    mergeHistoryVideosIntoCollector(effectiveChatId, collector, limit = 60)
                }
                synchronized(collector.videos) { collector.videos.sortedBy { it.msgId } }
            } finally {
                msgCollectors.remove(collectorKey)
            }
        }

    /**
     * Search for a movie using /peli command — exact equivalent of web's searchMovieByPayload.
     * The bot sends video files directly (no inline keyboard needed).
     * Verifies live MTProto connection first and falls back to GetChatHistory if UpdateNewMessage misses.
     */
    suspend fun searchMovieByPayload(searchTitle: String): List<VideoInfo> =
        withContext(Dispatchers.IO) {
            if (!ensureReady()) {
                throw IllegalStateException("AUTH_REQUIRED: No hay sesión activa en Telegram.")
            }
            ensureLiveConnection(forceSocketReset = false, reason = "searchMovieByPayload")
            val chatId = getBotChatId() ?: throw IllegalStateException("BOT_NOT_FOUND: No se pudo conectar con @$BOT_USERNAME")
            val anchorMsgId = openBotChatAndFetchAnchorMsgId(chatId)

            // Register collector BEFORE sending command
            val collectorKey = "peli_${listenerKeySeq.incrementAndGet()}"
            val collector = MsgCollector(chatId = chatId, afterMsgId = anchorMsgId)
            msgCollectors[collectorKey] = collector
            val genBeforeSend = clientGeneration.get()
            val sendCleanedUp = java.util.concurrent.atomic.AtomicBoolean(false)
            val trackedTempMsgId = java.util.concurrent.atomic.AtomicReference<Long?>(null)
            val sendStatusDef = java.util.concurrent.atomic.AtomicReference<CompletableDeferred<Pair<Boolean, Long>>?>(null)
            try {
                // Send /peli <title>
                val text = TdApi.FormattedText("/peli $searchTitle", emptyArray())
                val sendDeferred = CompletableDeferred<Boolean>()
                val activeClient = client
                    ?: throw IllegalStateException("BOT_SEND_FAILED: Cliente TDLib no disponible")
                activeClient.send(
                    TdApi.SendMessage(
                        chatId, null, null, null, null,
                        TdApi.InputMessageText(text, null, false)
                    )
                ) { result ->
                    if (result is TdApi.Error) {
                        Log.e(TAG, "SendMessage /peli error: ${result.code} - ${result.message}")
                        sendDeferred.complete(false)
                    } else {
                        if (!sendCleanedUp.get() && result is TdApi.Message && result.sendingState != null) {
                            val statusDef = CompletableDeferred<Pair<Boolean, Long>>()
                            trackedTempMsgId.set(result.id)
                            sendStatusDef.set(statusDef)
                            pendingSendStatuses[result.id] = statusDef
                            if (sendCleanedUp.get()) {
                                pendingSendStatuses.remove(result.id)
                            }
                        }
                        sendDeferred.complete(true)
                    }
                }

                if (withTimeoutOrNull(15_000L) { sendDeferred.await() } != true) {
                    throw IllegalStateException("BOT_SEND_FAILED: No se pudo enviar el comando al bot")
                }

                // Wait up to 14s total with live UpdateNewMessage + pending-flush self-heal + GetChatHistory fallback
                val silenceMs = 1_500L
                val maxWaitMs = 14_000L
                val start     = System.currentTimeMillis()
                var nudgedPending = false
                var hasValidHistoryAnchor = anchorMsgId > 0L
                var lastHistoryPollAt = start
                while (System.currentTimeMillis() - start < maxWaitMs) {
                    delay(200)
                    val now = System.currentTimeMillis()
                    val elapsed = now - start
                    val pendingDef = sendStatusDef.get()
                    if (pendingDef != null && pendingDef.isCompleted) {
                        val (ok, realSentId) = pendingDef.await()
                        if (!ok) break
                        if (realSentId > collector.afterMsgId) {
                            collector.afterMsgId = realSentId
                            hasValidHistoryAnchor = true
                        }
                    } else if (!nudgedPending && elapsed >= 3_500L && pendingDef != null) {
                        nudgedPending = true
                        Log.w(TAG, "⚠️ /peli message still pending after ${elapsed}ms — forcing TDLib socket reset")
                        ensureLiveConnection(forceSocketReset = true, reason = "searchMovie-pending-stuck")
                        if (clientGeneration.get() != genBeforeSend) {
                            Log.w(TAG, "⚠️ TDLib client recycled while /peli was pending — stopping stale wait")
                            break
                        }
                    }

                    var hasVideos = synchronized(collector.videos) { collector.videos.isNotEmpty() }
                    if (!hasVideos && hasValidHistoryAnchor && elapsed >= 3_200L && now - lastHistoryPollAt >= 3_000L) {
                        lastHistoryPollAt = now
                        mergeHistoryVideosIntoCollector(chatId, collector, limit = 30)
                        hasVideos = synchronized(collector.videos) { collector.videos.isNotEmpty() }
                    }

                    val since = System.currentTimeMillis() - collector.lastReceived
                    if (hasVideos && (collector.completionSeen || since >= silenceMs)) {
                        break
                    }
                    if (!hasVideos && collector.emptyReplySeen && elapsed >= 3_000L) {
                        break
                    }
                    if (!hasVideos && !nudgedPending && elapsed >= 7_500L) {
                        // Normal live connection with no reply from bot after 7.5s + history check
                        if (hasValidHistoryAnchor) {
                            mergeHistoryVideosIntoCollector(chatId, collector, limit = 30)
                        }
                        if (synchronized(collector.videos) { collector.videos.isEmpty() }) break
                    }
                }
                if (hasValidHistoryAnchor && synchronized(collector.videos) { collector.videos.isEmpty() }) {
                    mergeHistoryVideosIntoCollector(chatId, collector, limit = 30)
                }

                synchronized(collector.videos) { collector.videos.sortedBy { it.msgId } }
            } finally {
                sendCleanedUp.set(true)
                msgCollectors.remove(collectorKey)
                trackedTempMsgId.get()?.let { pendingSendStatuses.remove(it) }
            }
        }

    suspend fun waitForMyContentVideos(): List<VideoInfo> =
        withContext(Dispatchers.IO) {
            if (!ensureReady()) {
                throw IllegalStateException("AUTH_REQUIRED: No hay sesión activa en Telegram.")
            }
            ensureLiveConnection(forceSocketReset = false, reason = "waitForMyContentVideos")
            val chatId = getBotChatId() ?: throw IllegalStateException("BOT_NOT_FOUND: No se pudo conectar con @$BOT_USERNAME")

            // Get anchor message id
            val anchorDeferred = CompletableDeferred<Long>()
            client?.send(TdApi.GetChatHistory(chatId, 0L, 0, 1, false)) { hist ->
                val lastId = if (hist is TdApi.Messages && hist.messages.isNotEmpty())
                    hist.messages[0].id else 0L
                anchorDeferred.complete(lastId)
            }
            val anchorMsgId = withTimeoutOrNull(10_000L) { anchorDeferred.await() } ?: 0L

            // Open the chat to force TDLib to sync live updates
            client?.send(TdApi.OpenChat(chatId)) { }

            // Send /micontenido
            Log.d(TAG, "waitForMyContentVideos: anchorMsgId=$anchorMsgId, sending /micontenido")
            val text = TdApi.FormattedText("/micontenido", emptyArray())
            val sendDeferred = CompletableDeferred<Boolean>()
            client?.send(TdApi.SendMessage(chatId, null, null, null, null,
                TdApi.InputMessageText(text, null, false)
            )) { result -> 
                Log.d(TAG, "waitForMyContentVideos: SendMessage result: ${result.javaClass.simpleName}")
                sendDeferred.complete(result !is TdApi.Error) 
            }

            if (withTimeoutOrNull(15_000L) { sendDeferred.await() } != true) {
                Log.e(TAG, "waitForMyContentVideos: SendMessage failed or timed out")
                client?.send(TdApi.CloseChat(chatId)) { }
                return@withContext emptyList()
            }
            
            try {
                // Poll for completion message
                var isDone = false
                var attempts = 0
                while (!isDone && attempts < 120) {
                    delay(3000)
                    attempts++
                    Log.d(TAG, "waitForMyContentVideos: polling attempt $attempts")
                    
                    val recentDeferred = CompletableDeferred<List<TdApi.Message>>()
                    client?.send(TdApi.GetChatHistory(chatId, 0L, 0, 15, false)) { hist ->
                        if (hist is TdApi.Messages) {
                            recentDeferred.complete(hist.messages.toList())
                        } else {
                            Log.e(TAG, "waitForMyContentVideos: GetChatHistory returned ${hist.javaClass.simpleName}")
                            recentDeferred.complete(emptyList())
                        }
                    }
                    val recentMessages = withTimeoutOrNull(15_000L) { recentDeferred.await() } ?: emptyList()
                    Log.d(TAG, "waitForMyContentVideos: got ${recentMessages.size} recent messages")
                    
                    for (m in recentMessages) {
                        Log.d(TAG, "waitForMyContentVideos: checking message id=${m.id}, type=${m.content.javaClass.simpleName}")
                        if (m.id <= anchorMsgId) {
                            Log.d(TAG, "waitForMyContentVideos: reached anchor message id=${m.id} <= $anchorMsgId. Breaking.")
                            break
                        }
                        val content = m.content
                        if (content is TdApi.MessageText) {
                            val msgText = content.text.text
                            Log.d(TAG, "waitForMyContentVideos: text: '$msgText'")
                            if (msgText.contains("✅") || msgText == "/fin" || msgText.contains("El contenido está listo")) {
                                Log.d(TAG, "waitForMyContentVideos: found completion text!")
                                isDone = true
                                break
                            }
                        }
                    }
                }

                if (!isDone) throw Exception("Tiempo de espera agotado.")

                // Fetch videos after anchor
                val videosDeferred = CompletableDeferred<List<VideoInfo>>()
                val collected = mutableListOf<VideoInfo>()
                client?.send(TdApi.GetChatHistory(chatId, 0L, 0, 100, false)) { hist ->
                    if (hist is TdApi.Messages) {
                        for (m in hist.messages) {
                            if (m.id <= anchorMsgId) continue
                            val info = extractVideoInfo(m) ?: continue
                            collected.add(info)
                        }
                    }
                    videosDeferred.complete(collected)
                }
                (withTimeoutOrNull(20_000L) { videosDeferred.await() } ?: emptyList()).sortedBy { it.msgId }
            } finally {
                client?.send(TdApi.CloseChat(chatId)) { }
            }
        }

    // ── File / Streaming ──────────────────────────────────────────────────────

    data class FileState(
        val path: String,
        val downloadedPrefixSize: Long,
        val downloadedSize: Long,
        val expectedSize: Long,
        val isCompleted: Boolean
    )

    private val fileStates = ConcurrentHashMap<Int, kotlinx.coroutines.flow.MutableStateFlow<FileState?>>()

    fun getFileStateFlow(fileId: Int): kotlinx.coroutines.flow.StateFlow<FileState?> {
        return fileStates.getOrPut(fileId) { kotlinx.coroutines.flow.MutableStateFlow(null) }
    }

    private fun resolveKnownFileSizeSync(fileId: Int): Long {
        knownFileSizes[fileId]?.let { if (it > 0L) return it }
        val c = client ?: return 0L
        val latch = java.util.concurrent.CountDownLatch(1)
        var size = 0L
        c.send(TdApi.GetFile(fileId)) { res ->
            if (res is TdApi.File) {
                size = maxOf(res.size, res.expectedSize)
                if (size > 0L) {
                    knownFileSizes[fileId] = size
                }
            }
            latch.countDown()
        }
        try {
            latch.await(1_500, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return size
    }

    private fun clampLimitToKnownSize(fileId: Int, startOffset: Long, desiredLimit: Long): Long {
        if (desiredLimit <= 0L) return 0L
        val knownSize = resolveKnownFileSizeSync(fileId)
        if (knownSize <= 0L) return desiredLimit
        if (startOffset >= knownSize) return 0L
        return minOf(desiredLimit, knownSize - startOffset)
    }

    private fun queryDownloadedPrefixAtSync(fileId: Int, offset: Long): Long {
        val c = client ?: return 0L
        val latch = java.util.concurrent.CountDownLatch(1)
        var prefix = 0L
        c.send(TdApi.GetFileDownloadedPrefixSize(fileId, offset)) { res ->
            if (res is TdApi.FileDownloadedPrefixSize) {
                prefix = res.size
            }
            latch.countDown()
        }
        try {
            latch.await(1_500, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return -1L
        }
        return prefix
    }

    private fun queryLocalDownloadedBytesSync(fileId: Int): Long {
        if (fileId <= 0) return 0L
        val c = client ?: return -1L
        val latch = java.util.concurrent.CountDownLatch(1)
        var downloaded = -1L
        c.send(TdApi.GetFile(fileId)) { res ->
            when (res) {
                is TdApi.File -> {
                    val sz = maxOf(res.size, res.expectedSize)
                    if (sz > 0L) knownFileSizes[fileId] = sz
                    val loc = res.local
                    downloaded = if (loc != null && loc.isDownloadingActive) {
                        -1L
                    } else {
                        maxOf(loc?.downloadedSize ?: 0L, loc?.downloadedPrefixSize ?: 0L)
                    }
                }
                is TdApi.Error -> {
                    downloaded = 0L
                }
            }
            latch.countDown()
        }
        try {
            if (!latch.await(1_500, java.util.concurrent.TimeUnit.MILLISECONDS)) return -1L
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return -1L
        }
        return downloaded
    }

    /**
     * Checks `GetFileDownloadedPrefixSize` before calling `ReadFilePart` so cache probes
     * never spam TDLib with `ReadFilePart miss: 400` on uncached chunks.
     */
    private fun readCachedFilePartIfAvailableSync(fileId: Int, offset: Long, count: Long): ByteArray? {
        if (count <= 0L) return null
        val prefix = queryDownloadedPrefixAtSync(fileId, offset)
        if (prefix < count) return null
        return readFilePartSync(fileId, offset, count)
    }

    /**
     * Cancels an active TDLib download on [fileId] (or only if discontinuous from [onlyIfDiscontinuousFromOffset])
     * and waits up to [timeoutMs] for `DownloadFileActor` to confirm `isDownloadingActive == false`
     * so stale MTProto chunk requests never starve the first frame after a seek or stream switch.
     */
    private fun cancelActiveDownloadAndAwaitSync(
        c: Client,
        fileId: Int,
        onlyIfDiscontinuousFromOffset: Long = -1L,
        timeoutMs: Long = 650L
    ) {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        fun queryFileSync(): TdApi.File? {
            val remaining = (deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(80L)
            val latch = java.util.concurrent.CountDownLatch(1)
            var out: TdApi.File? = null
            c.send(TdApi.GetFile(fileId)) { res ->
                if (res is TdApi.File) {
                    val sz = maxOf(res.size, res.expectedSize)
                    if (sz > 0L) knownFileSizes[fileId] = sz
                    out = res
                }
                latch.countDown()
            }
            return try {
                if (latch.await(minOf(remaining, 600L), java.util.concurrent.TimeUnit.MILLISECONDS)) out else null
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            }
        }

        val initialLoc = queryFileSync()?.local ?: return
        if (!initialLoc.isDownloadingActive) return
        if (onlyIfDiscontinuousFromOffset >= 0L) {
            val activeStart = initialLoc.downloadOffset
            val activeFrontier = activeStart + initialLoc.downloadedPrefixSize + 262_144L
            if (onlyIfDiscontinuousFromOffset in activeStart..activeFrontier) {
                return
            }
        }

        val cancelLatch = java.util.concurrent.CountDownLatch(1)
        c.send(TdApi.CancelDownloadFile(fileId, false)) { cancelLatch.countDown() }
        try {
            cancelLatch.await(250L, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }

        val monitor = fileProgressMonitors.getOrPut(fileId) { Object() }
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val loc = queryFileSync()?.local ?: break
            if (!loc.isDownloadingActive) break
            synchronized(monitor) {
                try {
                    monitor.wait(30L)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    /** Hint TDLib to prioritize bytes starting at offset (for seek/read-ahead support) */
    fun hintDownloadOffset(fileId: Int, offset: Long, limit: Long = 2L * 1024 * 1024) {
        ensureDirectoriesExist()
        val safeLimit = clampLimitToKnownSize(fileId, offset, limit)
        if (safeLimit <= 0L) return
        // Specify a concrete clamped limit so TDLib prioritizes the exact streaming window
        // without rejecting limit > file.size near EOF.
        client?.send(TdApi.DownloadFile(fileId, 32, offset, safeLimit, false)) {}
    }

    /** Synchronously fetch a file chunk directly from TDLib's internal manager. Returns null if not downloaded yet. */
    fun readFilePartSync(fileId: Int, offset: Long, count: Long): ByteArray? {
        val latch = java.util.concurrent.CountDownLatch(1)
        var chunk: ByteArray? = null

        client?.send(TdApi.ReadFilePart(fileId, offset, count)) { result ->
            if (result is TdApi.Data) {
                if (result.data.isNotEmpty()) {
                    chunk = result.data
                }
            } else if (result is TdApi.Error) {
                Log.d(TAG, "ReadFilePart miss: ${result.code} ${result.message} fileId=$fileId offset=$offset count=$count")
            }
            latch.countDown()
        } ?: return null

        try {
            latch.await(5_000, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        return chunk
    }

    /**
     * Download a specific range from Telegram's CDN and read it, optionally keeping TDLib's
     * parallel MTProto download connections pipelined [aheadBytes] past `[offset, offset + count)`
     * inside the active [BoundedVideoCache] window so high-bitrate 4K Remuxes (~35–60 Mbps) never
     * suffer 2 MB stop-and-go stalls. Supports sub-100ms cancellation on seeks/zaps.
     */
    fun downloadRangeAndRead(fileId: Int, offset: Long, count: Long): ByteArray? =
        downloadRangeWithAhead(fileId, offset, count, aheadBytes = 0L, isCancelled = null)

    fun downloadRangeWithAhead(
        fileId: Int,
        offset: Long,
        count: Long,
        aheadBytes: Long,
        isCancelled: (() -> Boolean)? = null
    ): ByteArray? {
        val lock = downloadLocks.getOrPut(fileId) { Any() }
        synchronized(lock) {
            if (isCancelled?.invoke() == true) return null
            ensureDirectoriesExist()
            val c = client ?: return null

            // Single prefix check (zero redundant ReadFilePart 400 misses)
            val currentPrefix = queryDownloadedPrefixAtSync(fileId, offset)
            if (currentPrefix < 0L) return null
            if (currentPrefix >= count) {
                if (aheadBytes > 0L) {
                    val safeAhead = clampLimitToKnownSize(fileId, offset + count, aheadBytes)
                    if (safeAhead > 0L) {
                        c.send(TdApi.DownloadFile(fileId, 32, offset + count, safeAhead, false)) {}
                    }
                }
                readFilePartSync(fileId, offset, count)?.let { existing ->
                    if (existing.size.toLong() == count) return existing
                }
            }

            // Ensure any stale discontinuous download on this fileId is cancelled & settled first
            cancelActiveDownloadAndAwaitSync(c, fileId, onlyIfDiscontinuousFromOffset = offset, timeoutMs = 650L)
            if (isCancelled?.invoke() == true) return null

            if (aheadBytes > 0L) {
                val monitor = fileProgressMonitors.getOrPut(fileId) { Object() }
                val clampedAhead = clampLimitToKnownSize(fileId, offset + count, aheadBytes)
                if (clampedAhead > 0L) {
                    val windowLimit = count + clampedAhead
                    val asyncStartError = java.util.concurrent.atomic.AtomicBoolean(false)
                    val rangeReady = java.util.concurrent.atomic.AtomicBoolean(false)
                    val initLatch = java.util.concurrent.CountDownLatch(1)
                    val asyncStartedAt = android.os.SystemClock.elapsedRealtime()

                    c.send(TdApi.DownloadFile(fileId, 32, offset, windowLimit, false)) { res ->
                        if (res is TdApi.File) {
                            val sz = maxOf(res.size, res.expectedSize)
                            if (sz > 0L) knownFileSizes[fileId] = sz
                            val loc = res.local
                            if (loc != null && (loc.isDownloadingCompleted ||
                                    (offset >= loc.downloadOffset && loc.downloadOffset + loc.downloadedPrefixSize >= offset + count))
                            ) {
                                rangeReady.set(true)
                            }
                        } else if (res is TdApi.Error) {
                            asyncStartError.set(true)
                            Log.w(TAG, "DownloadFile(async window) error: ${res.code} ${res.message} fileId=$fileId offset=$offset limit=$windowLimit")
                        }
                        initLatch.countDown()
                    }

                    try {
                        initLatch.await(2_500, java.util.concurrent.TimeUnit.MILLISECONDS)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }

                    if (!asyncStartError.get()) {
                        val deadline = android.os.SystemClock.elapsedRealtime() + 30_000L
                        var lastPrefix = currentPrefix
                        var idleChecks = 0
                        while (!rangeReady.get() && android.os.SystemClock.elapsedRealtime() < deadline) {
                            if (isCancelled?.invoke() == true) {
                                cancelActiveDownloadAndAwaitSync(c, fileId, onlyIfDiscontinuousFromOffset = -1L, timeoutMs = 600L)
                                return null
                            }
                            val prefixNow = queryDownloadedPrefixAtSync(fileId, offset)
                            if (prefixNow < 0L) return null
                            if (prefixNow >= count) {
                                rangeReady.set(true)
                                lastPrefix = prefixNow
                                break
                            }
                            if (prefixNow > lastPrefix) {
                                lastPrefix = prefixNow
                                idleChecks = 0
                            } else if (android.os.SystemClock.elapsedRealtime() - asyncStartedAt >= 400L) {
                                val stateLatch = java.util.concurrent.CountDownLatch(1)
                                val active = java.util.concurrent.atomic.AtomicBoolean(true)
                                c.send(TdApi.GetFile(fileId)) { gRes ->
                                    if (gRes is TdApi.File) {
                                        val loc = gRes.local
                                        if (loc != null) {
                                            if (loc.isDownloadingCompleted ||
                                                (offset >= loc.downloadOffset && loc.downloadOffset + loc.downloadedPrefixSize >= offset + count)
                                            ) {
                                                rangeReady.set(true)
                                            }
                                            active.set(loc.isDownloadingActive)
                                        }
                                    } else if (gRes is TdApi.Error) {
                                        active.set(false)
                                    }
                                    stateLatch.countDown()
                                }
                                try {
                                    stateLatch.await(1_500, java.util.concurrent.TimeUnit.MILLISECONDS)
                                } catch (e: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    return null
                                }
                                if (rangeReady.get()) break
                                if (!active.get()) {
                                    idleChecks++
                                    if (idleChecks >= 3) break
                                } else {
                                    idleChecks = 0
                                }
                            }
                            synchronized(monitor) {
                                try {
                                    monitor.wait(85L)
                                } catch (e: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    return null
                                }
                            }
                        }

                        if (rangeReady.get()) {
                            val elapsedMs = android.os.SystemClock.elapsedRealtime() - asyncStartedAt
                            val fetchedBytes = maxOf(count, lastPrefix) - currentPrefix
                            if (fetchedBytes >= 262_144L && android.os.SystemClock.elapsedRealtime() - lastSpeedSampleRealtimeMs > 450L) {
                                recordNetworkThroughputSample(fetchedBytes, elapsedMs)
                            }
                            val data = readFilePartSync(fileId, offset, count)
                            if (data != null && data.size.toLong() == count) {
                                return data
                            }
                        }
                    }
                }
            }

            // Exact-range synchronous fallback (cancellable every 90ms so seeks never block 30s)
            if (isCancelled?.invoke() == true) return null
            val syncStartedAt = android.os.SystemClock.elapsedRealtime()
            val downloadLatch = java.util.concurrent.CountDownLatch(1)
            val isSuccess = java.util.concurrent.atomic.AtomicBoolean(false)
            c.send(TdApi.DownloadFile(fileId, 32, offset, count, true)) { result ->
                if (result is TdApi.File) {
                    isSuccess.set(true)
                } else if (result is TdApi.Error) {
                    Log.w(TAG, "DownloadFile(sync) error: ${result.code} ${result.message} fileId=$fileId offset=$offset count=$count")
                }
                downloadLatch.countDown()
            }

            val syncDeadline = android.os.SystemClock.elapsedRealtime() + 30_000L
            try {
                while (android.os.SystemClock.elapsedRealtime() < syncDeadline) {
                    if (isCancelled?.invoke() == true) {
                        cancelActiveDownloadAndAwaitSync(c, fileId, onlyIfDiscontinuousFromOffset = -1L, timeoutMs = 600L)
                        return null
                    }
                    if (downloadLatch.await(90L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        break
                    }
                }
                if (downloadLatch.count > 0L) {
                    Log.w(TAG, "downloadRangeAndRead TIMEOUT offset=$offset count=$count")
                    cancelActiveDownloadAndAwaitSync(c, fileId, onlyIfDiscontinuousFromOffset = -1L, timeoutMs = 600L)
                    return null
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }

            if (!isSuccess.get()) return null

            val syncElapsedMs = android.os.SystemClock.elapsedRealtime() - syncStartedAt
            val syncFetched = count - currentPrefix.coerceAtLeast(0L)
            if (syncFetched >= 262_144L && android.os.SystemClock.elapsedRealtime() - lastSpeedSampleRealtimeMs > 450L) {
                recordNetworkThroughputSample(syncFetched, syncElapsedMs)
            }

            // Bytes are guaranteed available. Read them.
            return readFilePartSync(fileId, offset, count)
        }
    }

    suspend fun isFileIdValid(fileId: Int): Boolean = withContext(Dispatchers.IO) {
        if (fileId <= 0) return@withContext false
        val c = client ?: return@withContext false
        val deferred = CompletableDeferred<Boolean>()
        c.send(TdApi.GetFile(fileId)) { res ->
            deferred.complete(res is TdApi.File)
        }
        withTimeoutOrNull(2000) { deferred.await() } ?: false
    }

    private suspend fun ensureChatKnownInSession(chatId: Long, botChatId: Long?) {
        if (chatId == 0L || chatId == botChatId) return
        val c = client ?: return
        val alreadyKnown = withTimeoutOrNull(1200) {
            val d = CompletableDeferred<Boolean>()
            c.send(TdApi.GetChat(chatId)) { res -> d.complete(res is TdApi.Chat) }
            d.await()
        } == true
        if (alreadyKnown) return
        withTimeoutOrNull(4000) {
            val d = CompletableDeferred<Unit>()
            c.send(TdApi.GetChats(null, 60)) { d.complete(Unit) }
            d.await()
        }
    }

    /**
     * Ensures [fileId] is valid in the current TDLib in-memory FileManager, transparently
     * re-resolving from `(chatId, msgId)` on Telegram's server if `fileId <= 0` or stale.
     */
    suspend fun ensureValidFileId(
        fileId: Int,
        chatId: Long,
        msgId: Long,
        fallbackSize: Long = 0L
    ): Pair<Int, Long>? = withContext(Dispatchers.IO) {
        if (fileId > 0 && isFileIdValid(fileId)) {
            val sz = if (fallbackSize > 0L) fallbackSize else resolveFileSizeForFileId(fileId)
            return@withContext Pair(fileId, sz)
        }
        if (msgId != 0L) {
            return@withContext resolveFileIdForMessage(chatId, msgId)
        }
        null
    }

    /**
     * Ensures every part in a multipart / `7z-copy` archive has a live TDLib `fileId` in the
     * current session, batch-recovering stale part `fileId`s from Telegram's server via `GetMessages`
     * whenever per-part `msgId`s are available.
     */
    suspend fun ensureValidMultipartParts(
        parts: List<com.cineflix.android.ui.player.FilePart>,
        chatId: Long
    ): List<com.cineflix.android.ui.player.FilePart>? = withContext(Dispatchers.IO) {
        if (parts.isEmpty()) return@withContext emptyList()
        val staleIndices = ArrayList<Int>()
        for (i in parts.indices) {
            val p = parts[i]
            if (p.fileId <= 0 || !isFileIdValid(p.fileId)) {
                staleIndices.add(i)
            }
        }
        if (staleIndices.isEmpty()) return@withContext parts

        val botChat = getBotChatId()
        val effectiveChatId = if (chatId != 0L) chatId else (botChat ?: return@withContext null)
        ensureChatKnownInSession(effectiveChatId, botChat)
        val c = client ?: return@withContext null

        val batchMsgIds = staleIndices
            .map { parts[it].msgId }
            .filter { it != 0L }
            .distinct()
            .toLongArray()

        val resolvedByMsgId = HashMap<Long, Pair<Int, Long>>()
        if (batchMsgIds.isNotEmpty()) {
            val batchDeferred = CompletableDeferred<Unit>()
            c.send(TdApi.GetMessages(effectiveChatId, batchMsgIds)) { result ->
                if (result is TdApi.Messages) {
                    for (msg in result.messages) {
                        if (msg == null) continue
                        val info = extractVideoInfo(msg)
                        if (info != null && info.fileId > 0) {
                            cacheMessageFileMeta("$effectiveChatId:${msg.id}", info.fileId, info.mimeType, info.fileSize)
                            resolvedByMsgId[msg.id] = Pair(info.fileId, info.fileSize)
                        }
                    }
                }
                batchDeferred.complete(Unit)
            }
            withTimeoutOrNull(7000) { batchDeferred.await() }
        }

        val updated = ArrayList<com.cineflix.android.ui.player.FilePart>(parts.size)
        for (i in parts.indices) {
            val orig = parts[i]
            if (i !in staleIndices) {
                updated.add(orig)
                continue
            }
            val recovered = resolvedByMsgId[orig.msgId]
                ?: (if (orig.msgId != 0L) resolveFileIdForMessage(effectiveChatId, orig.msgId) else null)
            if (recovered == null || recovered.first <= 0) {
                Log.e(TAG, "Failed to recover stale multipart part #$i (msgId=${orig.msgId}, oldFileId=${orig.fileId})")
                return@withContext null
            }
            val sz = if (orig.size > 0L) orig.size else recovered.second
            if (sz <= 0L) return@withContext null
            updated.add(com.cineflix.android.ui.player.FilePart(recovered.first, sz, orig.msgId))
        }
        updated
    }

    /**
     * Resolves the real TDLib fileId and fileSize for a given chatId and msgId.
     * Checks in-memory cache first, then queries TDLib via GetMessage and server-backed GetMessages.
     */
    suspend fun resolveFileIdForMessage(chatId: Long, msgId: Long): Pair<Int, Long>? = withContext(Dispatchers.IO) {
        if (msgId == 0L) return@withContext null
        val botChat = getBotChatId()
        val effectiveChatId = if (chatId != 0L) chatId else (botChat ?: return@withContext null)
        ensureChatKnownInSession(effectiveChatId, botChat)
        val cacheKey = "$effectiveChatId:$msgId"

        fileIdCache[cacheKey]?.let { pair ->
            if (isFileIdValid(pair.first)) {
                val cachedSize = fileSizeCache[cacheKey] ?: 0L
                val actualSize = if (cachedSize > 0L) cachedSize else resolveFileSizeForFileId(pair.first)
                if (actualSize > 0L) fileSizeCache[cacheKey] = actualSize
                return@withContext Pair(pair.first, actualSize)
            } else {
                fileIdCache.remove(cacheKey)
                fileSizeCache.remove(cacheKey)
            }
        }

        val c = client ?: return@withContext null
        val localDeferred = CompletableDeferred<Pair<Int, Long>?>()
        c.send(TdApi.GetMessage(effectiveChatId, msgId)) { result ->
            if (result is TdApi.Message) {
                val info = extractVideoInfo(result)
                if (info != null && info.fileId > 0) {
                    cacheMessageFileMeta(cacheKey, info.fileId, info.mimeType, info.fileSize)
                    localDeferred.complete(Pair(info.fileId, info.fileSize))
                } else {
                    localDeferred.complete(null)
                }
            } else {
                localDeferred.complete(null)
            }
        }
        val fromLocal = withTimeoutOrNull(2500) { localDeferred.await() }
        if (fromLocal != null) return@withContext fromLocal

        // Server-backed fallback (essential when useMessageDatabase = false)
        val serverDeferred = CompletableDeferred<Pair<Int, Long>?>()
        c.send(TdApi.GetMessages(effectiveChatId, longArrayOf(msgId))) { result ->
            if (result is TdApi.Messages && result.messages.isNotEmpty()) {
                val msg = result.messages.firstOrNull { it != null }
                val info = msg?.let { extractVideoInfo(it) }
                if (info != null && info.fileId > 0) {
                    cacheMessageFileMeta(cacheKey, info.fileId, info.mimeType, info.fileSize)
                    serverDeferred.complete(Pair(info.fileId, info.fileSize))
                } else {
                    serverDeferred.complete(null)
                }
            } else {
                serverDeferred.complete(null)
            }
        }
        withTimeoutOrNull(6000) { serverDeferred.await() }
    }

    suspend fun resolveFileSizeForFileId(fileId: Int): Long = withContext(Dispatchers.IO) {
        if (fileId <= 0) return@withContext 0L
        fileStates[fileId]?.value?.expectedSize?.takeIf { it > 0L }?.let { return@withContext it }
        val deferred = CompletableDeferred<Long>()
        client?.send(TdApi.GetFile(fileId)) { res ->
            if (res is TdApi.File) {
                val sz = if (res.size > 0L) res.size else res.expectedSize
                deferred.complete(sz.coerceAtLeast(0L))
            } else {
                deferred.complete(0L)
            }
        } ?: deferred.complete(0L)
        withTimeoutOrNull(2500) { deferred.await() } ?: 0L
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Fetch up to [limit] video messages from the bot chat newer than [minId].
     * Paginates up to 3 slices because TDLib's `GetChatHistory` may return only in-memory messages
     * on the first call before fetching older messages from Telegram's server.
     */
    suspend fun getVideoMessagesHistory(limit: Int = 50, minId: Long = 0L): List<VideoInfo> =
        withContext(Dispatchers.IO) {
            ensureLiveConnection(forceSocketReset = false, reason = "getVideoMessagesHistory")
            val chatId = getBotChatId() ?: return@withContext emptyList()
            val c = client ?: return@withContext emptyList()
            val targetLimit = limit.coerceIn(10, 260)
            val byMsgId = LinkedHashMap<Long, VideoInfo>()
            var fromMsgId = 0L
            var pages = 0

            while (pages < 4 && byMsgId.size < targetLimit) {
                pages++
                val pageDeferred = CompletableDeferred<Array<TdApi.Message>?>()
                c.send(TdApi.GetChatHistory(chatId, fromMsgId, 0, (targetLimit - byMsgId.size).coerceAtLeast(20), false)) { result ->
                    if (result is TdApi.Messages) {
                        pageDeferred.complete(result.messages)
                    } else {
                        pageDeferred.complete(null)
                    }
                }
                val batch = withTimeoutOrNull(8_000) { pageDeferred.await() } ?: break
                if (batch.isEmpty()) break

                var reachedMinId = false
                for (msg in batch) {
                    if (msg.id <= minId) {
                        reachedMinId = true
                        continue
                    }
                    val info = extractVideoInfo(msg)
                    if (info != null) {
                        byMsgId[info.msgId] = info
                    }
                }
                val oldestId = batch.last().id
                if (reachedMinId || oldestId <= 0L || oldestId == fromMsgId) break
                fromMsgId = oldestId
            }
            byMsgId.values.sortedBy { it.msgId }
        }

    @Volatile
    private var cachedBotChatId: Long? = null

    suspend fun ensureReady(): Boolean {
        if (isSoftRestartingClient.get()) {
            softRestartReadyDeferred?.let { waiter ->
                withTimeoutOrNull(10_000L) { waiter.await() }
            }
        }
        if (_authState.value is AuthState.Ready && client != null && !isSoftRestartingClient.get()) return true
        Log.i(TAG, "TDLib not ready yet (current: ${_authState.value}, clientNull=${client == null}), waiting for Ready state...")
        val reached = withTimeoutOrNull(15_000) {
            authState.first {
                (it is AuthState.Ready && client != null) ||
                it is AuthState.WaitPhone ||
                it is AuthState.WaitQrCode ||
                it is AuthState.WaitCode ||
                it is AuthState.WaitEmailCode ||
                it is AuthState.WaitPassword ||
                it is AuthState.AuthRejected ||
                it is AuthState.Error
            }
        }
        return reached is AuthState.Ready && client != null
    }

    private suspend fun getBotChatId(): Long? {
        if (!ensureReady()) {
            Log.e(TAG, "Cannot get bot chatId: TDLib is not ready (state: ${_authState.value})")
            return null
        }
        cachedBotChatId?.let { return it }

        return botChatMutex.withLock {
            cachedBotChatId?.let { return@withLock it }
            val c = client ?: run {
                Log.e(TAG, "TDLib client is null when getting bot chatId")
                return@withLock null
            }

            val savedId = context.getSharedPreferences("CineflixPrefs", Context.MODE_PRIVATE).getLong("bot_chat_id", 0L)
            if (savedId != 0L) {
                val knownInSession = withTimeoutOrNull(1500) {
                    val d = CompletableDeferred<Boolean>()
                    c.send(TdApi.GetChat(savedId)) { res -> d.complete(res is TdApi.Chat) }
                    d.await()
                } == true
                if (knownInSession) {
                    cachedBotChatId = savedId
                    return@withLock savedId
                }
            }

            val resolvedId = withTimeoutOrNull(12_000) {
                suspendCancellableCoroutine<Long?> { cont ->
                    try {
                        c.send(TdApi.SearchPublicChat(BOT_USERNAME)) { result ->
                            val id = if (result is TdApi.Chat) result.id else null
                            if (id != null) {
                                cachedBotChatId = id
                                context.getSharedPreferences("CineflixPrefs", Context.MODE_PRIVATE)
                                    .edit().putLong("bot_chat_id", id).apply()
                                Log.i(TAG, "Resolved and cached bot chatId: $id")
                                if (cont.isActive) cont.resume(id) {}
                            } else {
                                if (result is TdApi.Error) {
                                    Log.w(TAG, "SearchPublicChat failed (${result.code} - ${result.message}), trying SearchChatsOnServer...")
                                }
                                c.send(TdApi.SearchChatsOnServer(BOT_USERNAME, 5)) { searchRes ->
                                    val fallbackId = if (searchRes is TdApi.Chats && searchRes.chatIds.isNotEmpty()) {
                                        searchRes.chatIds[0]
                                    } else null
                                    if (fallbackId != null) {
                                        cachedBotChatId = fallbackId
                                        context.getSharedPreferences("CineflixPrefs", Context.MODE_PRIVATE)
                                            .edit().putLong("bot_chat_id", fallbackId).apply()
                                        Log.i(TAG, "Resolved bot chatId via SearchChatsOnServer: $fallbackId")
                                    }
                                    if (cont.isActive) cont.resume(fallbackId) {}
                                }
                            }
                        }
                    } catch (e: Exception) {
                        if (cont.isActive) cont.resume(null) {}
                    }
                }
            }
            resolvedId
        }
    }

    /** Public version for AndroidBridge (same logic, exposed outside package) */
    suspend fun getBotChatIdPublic(): Long? = getBotChatId()

    fun getClient(): Client? = client

    /**
     * Stop downloading and forcefully delete the file chunk from TDLib cache to free TV storage.
     */
    fun cancelAndDeleteVideo(fileId: Int) {
        if (fileId <= 0) return
        scope.launch(Dispatchers.IO) {
            val ok = boundedVideoCache.release(fileId)
            filePathEmitters.remove(fileId)
            fileStates.remove(fileId)
            Log.i(TAG, "Cleaning up TDLib cache fileId=$fileId ok=$ok")
        }
    }

    /**
     * Releases a specific set of old `fileId`s without disturbing any newly started stream's
     * `BoundedVideoCache` window or `tdlib_files` directory. Safe during channel zaps and movie switches.
     */
    fun releaseSpecificVideoFiles(fileIds: Collection<Int>) {
        val ids = fileIds.filter { it > 0 }.toSet()
        if (ids.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            for (fid in ids) {
                boundedVideoCache.release(fid)
                filePathEmitters.remove(fid)
                fileStates.remove(fid)
                fileProgressMonitors.remove(fid)
                knownFileSizes.remove(fid)
            }
        }
    }

    /**
     * Releases all active streaming caches, transient RAM maps, and wipes `tdlib_files` on disk
     * sequentially after confirming TDLib has cancelled and closed every open file handle —
     * while aborting the global folder wipe if a new stream started concurrently!
     */
    fun purgeAllStreamingCaches(extraFileIds: Collection<Int> = emptyList()) {
        val genAtRequest = streamingSessionGeneration.get()
        val snapshotIds = LinkedHashSet<Int>().apply {
            extraFileIds.forEach { if (it > 0) add(it) }
            filePathEmitters.keys.forEach { if (it > 0) add(it) }
            fileStates.keys.forEach { if (it > 0) add(it) }
            knownFileSizes.keys.forEach { if (it > 0) add(it) }
        }
        scope.launch(Dispatchers.IO) {
            try {
                if (streamingSessionGeneration.get() != genAtRequest || hasActiveStreamOwners()) {
                    Log.d(TAG, "purgeAllStreamingCaches: new stream active before purge started, aborting stale purge")
                    return@launch
                }
                var wipedGlobal = false
                synchronized(boundedVideoCache) {
                    if (streamingSessionGeneration.get() != genAtRequest || hasActiveStreamOwners()) {
                        Log.d(TAG, "purgeAllStreamingCaches: new stream active inside lock, skipped global purge")
                        return@synchronized
                    }
                    for (fid in snapshotIds) {
                        boundedVideoCache.release(fid)
                        filePathEmitters.remove(fid)
                        fileStates.remove(fid)
                        fileProgressMonitors.remove(fid)
                        knownFileSizes.remove(fid)
                    }
                    boundedVideoCache.releaseAll()
                    filePathEmitters.clear()
                    fileStates.clear()
                    fileProgressMonitors.clear()
                    knownFileSizes.clear()
                    fileSpeedTrackers.clear()
                    if (downloadLocks.size > 16) {
                        downloadLocks.clear()
                    }
                    com.cineflix.android.util.StorageAndRamHygiene.cleanTdlibTempFiles(context.cacheDir)
                    com.cineflix.android.util.StorageAndRamHygiene.cleanTdlibLogFiles(context.filesDir)
                    ensureDirectoriesExist()
                    wipedGlobal = true
                }
                if (wipedGlobal) {
                    refreshDynamicVideoCacheBudget()
                    optimizeStorage(0L, immunityDelaySec = 0)
                    logStreamStorage("post-playback-zero-purge")
                }
            } catch (e: Exception) {
                Log.w(TAG, "purgeAllStreamingCaches warning: ${e.message}")
            }
        }
    }

    /**
     * Synchronous version: cancel download + delete file and WAIT for TDLib
     * to confirm both operations (`downloadedSize == 0L` & `downloadedPrefixSize == 0L`,
     * including partial range files in `tdlib_files/temp/<id>` where `local.path` is `""`).
     * Retries `DeleteFile` if TDLib was still closing the cancelled `DownloadFileActor`.
     */
    fun cancelAndDeleteVideoSync(fileId: Int, timeoutMs: Long = 5000): Boolean {
        val lock = downloadLocks.getOrPut(fileId) { Any() }
        val ok = synchronized(lock) {
            val c = client ?: return false
            val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
            fun request(action: TdApi.Function<*>): TdApi.Object? {
                val latch = java.util.concurrent.CountDownLatch(1)
                var result: TdApi.Object? = null
                c.send(action) { result = it; latch.countDown() }
                val remaining = deadline - android.os.SystemClock.elapsedRealtime()
                if (remaining <= 0 || !latch.await(remaining, java.util.concurrent.TimeUnit.MILLISECONDS)) return null
                return result
            }
            try {
                // Fast-path: if file is unknown in TDLib or already 0 bytes & idle, nothing is on disk to purge!
                val initialObj = request(TdApi.GetFile(fileId)) ?: return@synchronized false
                if (initialObj is TdApi.Error) {
                    return@synchronized true
                }
                val initial = initialObj as? TdApi.File
                if (initial != null) {
                    val initPath = initial.local?.path.orEmpty()
                    val initExists = initPath.isNotEmpty() && java.io.File(initPath).exists()
                    if (isLocalFileFullyPurged(
                            isDownloadingActive = initial.local?.isDownloadingActive == true,
                            downloadedSize = initial.local?.downloadedSize ?: 0L,
                            downloadedPrefixSize = initial.local?.downloadedPrefixSize ?: 0L,
                            localPath = initPath,
                            pathExistsOnDisk = initExists
                        )
                    ) {
                        return@synchronized true
                    }
                }

                // Step 1: Cancel any active range download
                request(TdApi.CancelDownloadFile(fileId, false))

                // Step 2: Issue DeleteFile and poll until TDLib confirms 0 bytes on disk (including temp/)
                var lastDeleteWasError = request(TdApi.DeleteFile(fileId)) is TdApi.Error
                var pollStep = 0
                var confirmed = false
                while (android.os.SystemClock.elapsedRealtime() < deadline) {
                    val fileObj = request(TdApi.GetFile(fileId)) ?: break
                    if (fileObj is TdApi.Error) {
                        confirmed = true
                        break
                    }
                    val file = fileObj as? TdApi.File ?: break
                    val localPath = file.local?.path.orEmpty()
                    val existsOnDisk = localPath.isNotEmpty() && java.io.File(localPath).exists()
                    val active = file.local?.isDownloadingActive == true
                    val dlSize = file.local?.downloadedSize ?: 0L
                    val prefixSize = file.local?.downloadedPrefixSize ?: 0L
                    if (isLocalFileFullyPurged(active, dlSize, prefixSize, localPath, existsOnDisk)) {
                        confirmed = true
                        break
                    }
                    pollStep++
                    if (active && pollStep % 3 == 0) {
                        request(TdApi.CancelDownloadFile(fileId, false))
                    }
                    if (!active && (lastDeleteWasError || pollStep % 2 == 0)) {
                        val retryRes = request(TdApi.DeleteFile(fileId))
                        lastDeleteWasError = retryRes is TdApi.Error
                    }
                    Thread.sleep(40L)
                }
                confirmed
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
        if (ok) {
            filePathEmitters.remove(fileId)
            fileStates.remove(fileId)
            fileProgressMonitors.remove(fileId)
        }
        return ok
    }

    /**
     * Ask TDLib's native C++ engine to optimize disk usage by removing old cached chunks.
     * Safe to call during or after playback as it does not abort active downloads.
     */
    fun optimizeStorage(maxSizeBytes: Long = 0L, immunityDelaySec: Int = 0) {
        val allDisposableTypes: Array<TdApi.FileType> = arrayOf(
            TdApi.FileTypeVideo(),
            TdApi.FileTypeDocument(),
            TdApi.FileTypeThumbnail(),
            TdApi.FileTypeProfilePhoto(),
            TdApi.FileTypePhoto(),
            TdApi.FileTypeAnimation(),
            TdApi.FileTypeSticker(),
            TdApi.FileTypeAudio(),
            TdApi.FileTypeVoiceNote(),
            TdApi.FileTypeVideoNote(),
            TdApi.FileTypeUnknown()
        )
        val req = TdApi.OptimizeStorage(
            maxSizeBytes,
            0,            // ttl: 0 = eligible for deletion regardless of age
            0,            // count: 0 = no count limit
            immunityDelaySec, // immunityDelay: protect files accessed in the last N seconds
            allDisposableTypes,
            null,
            null,
            false,
            0
        )
        client?.send(req) { result ->
            Log.d(TAG, "🧹 TDLib optimizeStorage completed (max=${maxSizeBytes}B, immunity=${immunityDelaySec}s): ${result.javaClass.simpleName}")
        }
    }

    /**
     * Returns the app's files directory for direct disk access.
     */
    fun getAppFilesDir(): java.io.File {
        return context.filesDir
    }

    /**
     * Envía un archivo de log de error al bot (@videoclubpacobot) como documento .txt y mensaje.
     */
    fun sendLogDocumentToBot(
        logFile: java.io.File, 
        caption: String, 
        onComplete: ((Boolean, String?) -> Unit)? = null
    ) {
        scope.launch(Dispatchers.IO) {
            try {
                if (!ensureReady()) {
                    Log.e(TAG, "Cannot send log to bot: TDLib not ready")
                    onComplete?.invoke(false, "TDLib no está listo")
                    return@launch
                }
                val c = client
                if (c == null) {
                    Log.e(TAG, "Cannot send log to bot: TDLib client is null")
                    onComplete?.invoke(false, "TDLib no está conectado")
                    return@launch
                }

                val chatId = getBotChatId()
                if (chatId == null) {
                    Log.e(TAG, "Cannot send log to bot: bot chatId is null")
                    onComplete?.invoke(false, "No se pudo encontrar el bot @$BOT_USERNAME")
                    return@launch
                }

                // Ensure chat is initialized in TDLib's in-memory ChatManager (useChatInfoDatabase = false)
                withTimeoutOrNull(2500L) {
                    val initDef = CompletableDeferred<Unit>()
                    c.send(TdApi.CreatePrivateChat(chatId, false)) {
                        c.send(TdApi.OpenChat(chatId)) { initDef.complete(Unit) }
                    }
                    initDef.await()
                }

                // 1. Send instant plain-text summary first so it arrives in <200ms with zero file-upload delay
                val textSummaryOk = runCatching {
                    val fullTxt = if (logFile.exists()) logFile.readText() else ""
                    val tailSnippet = if (fullTxt.length > 2600) fullTxt.takeLast(2600) else fullTxt
                    val bodyStr = if (tailSnippet.isNotBlank()) "$caption\n\n$tailSnippet" else caption
                    val msgBody = TdApi.InputMessageText(
                        TdApi.FormattedText(bodyStr.take(3950), emptyArray()),
                        null,
                        false
                    )
                    val txtDef = CompletableDeferred<Boolean>()
                    c.send(TdApi.SendMessage(chatId, null, null, null, null, msgBody)) { tRes ->
                        txtDef.complete(tRes !is TdApi.Error)
                    }
                    withTimeoutOrNull(10_000L) { txtDef.await() } == true
                }.getOrDefault(false)

                // 2. Also attach full .txt document (logFile is kept alive for 3 min by ErrorLogCollector)
                var docQueuedOk = false
                var lastErr: String? = null
                if (logFile.exists() && logFile.length() > 0L) {
                    Log.i(TAG, "📤 Enviando log document (${logFile.name}, ${logFile.length()} bytes) a chatId=$chatId")
                    val inputFile = TdApi.InputFileLocal(logFile.absolutePath)
                    val formattedCaption = TdApi.FormattedText(caption.take(950), emptyArray())
                    val docContent = TdApi.InputMessageDocument(inputFile, null, false, formattedCaption)

                    val deferred = CompletableDeferred<Pair<Boolean, String?>>()
                    c.send(TdApi.SendMessage(chatId, null, null, null, null, docContent)) { res ->
                        if (res is TdApi.Error) {
                            Log.e(TAG, "Error sending log document to bot: ${res.code} - ${res.message}")
                            deferred.complete(Pair(false, res.message))
                        } else {
                            Log.i(TAG, "Log document encolado en TDLib para envío al bot")
                            deferred.complete(Pair(true, null))
                        }
                    }
                    val docOutcome = withTimeoutOrNull(15_000L) { deferred.await() }
                        ?: Pair(false, "Timeout esperando confirmación del envío")
                    docQueuedOk = docOutcome.first
                    lastErr = docOutcome.second
                }

                onComplete?.invoke(textSummaryOk || docQueuedOk, if (textSummaryOk || docQueuedOk) null else lastErr)
            } catch (e: Exception) {
                Log.e(TAG, "Exception enviando log al bot: ${e.message}", e)
                onComplete?.invoke(false, e.message)
            }
        }
    }
}
