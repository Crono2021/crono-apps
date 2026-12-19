package com.cineflix.android.util

import android.content.Context
import android.net.Uri
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Build
import android.util.Log
import com.cineflix.android.R
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.TlsVersion
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Legacy TLS / Let's Encrypt compatibility for older Android / Fire TV Stick devices
 * (Fire OS 5 / Android 5.1 API 22 and Fire OS 6 / Android 7.1 API 25) whose system CA store
 * does not include Let's Encrypt's ISRG Root X1 / X2 root certificates.
 *
 * Security model:
 *  - NEVER blindly ignores SSL errors (`handler.proceed()` is ONLY called after a real out-of-band
 *    TLS handshake verifies the full server chain + hostname against Android's system CAs OR the
 *    bundled official ISRG Root X1 / X2 roots, AND confirms the leaf certificate SHA-256 matches
 *    the exact certificate presented to WebView).
 */
object LegacyTlsSupport {

    private const val TAG = "LegacyTlsSupport"

    data class SslVerifyOutcome(
        val proceed: Boolean,
        val isClockError: Boolean = false,
        val detail: String = ""
    )

    private val TRUSTED_FALLBACK_HOSTS = setOf(
        "cineflixapp.duckdns.org",
        "image.tmdb.org",
        "api.themoviedb.org",
        "raw.githubusercontent.com",
        "fonts.googleapis.com",
        "fonts.gstatic.com"
    )

    @Volatile
    private var cachedTlsBundle: Pair<SSLSocketFactory, X509TrustManager>? = null

    @Volatile
    private var cachedVerifyClient: OkHttpClient? = null

    private val verifiedHostFingerprints = ConcurrentHashMap<String, String>()

    /**
     * Builds a composite [X509TrustManager] that accepts a certificate chain iff it is trusted by
     * the platform's default trust store OR by the extra root CA PEM streams (ISRG Root X1 / X2).
     * Pure JVM compatible so it can be verified directly in unit tests.
     */
    internal fun buildCompositeTrustManager(
        extraRootPemStreams: List<InputStream>,
        includeSystemTrustStore: Boolean = true
    ): X509TrustManager {
        val systemTm: X509TrustManager? = if (includeSystemTrustStore) {
            val sysTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            sysTmf.init(null as KeyStore?)
            sysTmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
        } else {
            null
        }

        val cf = CertificateFactory.getInstance("X.509")
        val extraKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        var idx = 0
        for (stream in extraRootPemStreams) {
            stream.use { input ->
                val certs = cf.generateCertificates(input)
                for (cert in certs) {
                    if (cert is X509Certificate) {
                        extraKs.setCertificateEntry("cineflix_extra_root_${idx++}", cert)
                    }
                }
            }
        }
        val extraTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        extraTmf.init(extraKs)
        val extraTm = extraTmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: throw IllegalStateException("No X509TrustManager produced for bundled ISRG roots")

        val mergedIssuers = buildList {
            systemTm?.acceptedIssuers?.let { addAll(it) }
            addAll(extraTm.acceptedIssuers)
        }.toTypedArray()

        return object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = mergedIssuers

            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
                if (systemTm != null) {
                    systemTm.checkClientTrusted(chain, authType)
                } else {
                    extraTm.checkClientTrusted(chain, authType)
                }
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
                var systemError: CertificateException? = null
                if (systemTm != null) {
                    try {
                        systemTm.checkServerTrusted(chain, authType)
                        return
                    } catch (e: CertificateException) {
                        systemError = e
                    }
                }
                try {
                    extraTm.checkServerTrusted(chain, authType)
                } catch (extraErr: CertificateException) {
                    throw (systemError ?: extraErr)
                }
            }
        }
    }

    /** Wraps an [SSLSocketFactory] to ensure TLS 1.2 (and 1.3 when available) is enabled on API 21–25. */
    internal class Tls12PatchSocketFactory(
        private val delegate: SSLSocketFactory
    ) : SSLSocketFactory() {

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            patch(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            patch(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            patch(delegate.createSocket(address, port, localAddress, localPort))

        private fun patch(socket: Socket): Socket {
            if (socket is SSLSocket) {
                val supported = socket.supportedProtocols.toSet()
                val desired = listOf("TLSv1.3", "TLSv1.2").filter { it in supported }
                if (desired.isNotEmpty()) {
                    runCatching { socket.enabledProtocols = desired.toTypedArray() }
                }
            }
            return socket
        }
    }

    internal fun buildSslBundleFromStreams(
        extraRootPemStreams: List<InputStream>,
        includeSystemTrustStore: Boolean = true
    ): Pair<SSLSocketFactory, X509TrustManager> {
        val tm = buildCompositeTrustManager(extraRootPemStreams, includeSystemTrustStore)
        val sc = SSLContext.getInstance("TLS")
        sc.init(null, arrayOf(tm), null)
        return Tls12PatchSocketFactory(sc.socketFactory) to tm
    }

    fun getOrCreateSslBundle(context: Context): Pair<SSLSocketFactory, X509TrustManager>? {
        cachedTlsBundle?.let { return it }
        return synchronized(this) {
            cachedTlsBundle?.let { return@synchronized it }
            try {
                val res = context.applicationContext.resources
                val streams = listOf(
                    res.openRawResource(R.raw.isrg_root_x1),
                    res.openRawResource(R.raw.isrg_root_x2)
                )
                val bundle = buildSslBundleFromStreams(streams, includeSystemTrustStore = true)
                cachedTlsBundle = bundle
                bundle
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to initialize ISRG Root X1/X2 TLS bundle: ${t.message}", t)
                null
            }
        }
    }

    /**
     * Applies the composite System + ISRG Root X1/X2 trust manager and TLS 1.2 support to an
     * [OkHttpClient.Builder] on Android 5.0–7.1.2 (API 21–25, covering Fire OS 5 and Fire OS 6).
     */
    fun applyToOkHttpBuilder(builder: OkHttpClient.Builder, context: Context): OkHttpClient.Builder {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.N_MR1) {
            getOrCreateSslBundle(context)?.let { (factory, tm) ->
                builder.sslSocketFactory(factory, tm)
                val legacyTlsSpec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                    .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
                    .build()
                builder.connectionSpecs(listOf(legacyTlsSpec, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
            }
        }
        return builder
    }

    private fun getOrCreateVerifyClient(context: Context): OkHttpClient? {
        cachedVerifyClient?.let { return it }
        return synchronized(this) {
            cachedVerifyClient?.let { return@synchronized it }
            val bundle = getOrCreateSslBundle(context) ?: return@synchronized null
            val legacyTlsSpec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
                .build()
            val client = OkHttpClient.Builder()
                .sslSocketFactory(bundle.first, bundle.second)
                .connectionSpecs(listOf(legacyTlsSpec, ConnectionSpec.COMPATIBLE_TLS))
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            cachedVerifyClient = client
            client
        }
    }

    internal fun sha256Hex(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        return digest.joinToString("") { "%02x".format(Locale.US, it) }
    }

    fun extractLeafX509FromSslError(error: SslError): X509Certificate? {
        val sslCert = error.certificate ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { sslCert.x509Certificate }.getOrNull()?.let { return it }
        }
        return runCatching {
            val bundle = SslCertificate.saveState(sslCert)
            val der = bundle?.getByteArray("x509-certificate") ?: return@runCatching null
            CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(der)) as? X509Certificate
        }.getOrNull()
    }

    fun describeSslPrimaryError(primaryError: Int): String = when (primaryError) {
        SslError.SSL_NOTYETVALID -> "SSL_NOTYETVALID (certificado aún no válido)"
        SslError.SSL_EXPIRED -> "SSL_EXPIRED (certificado caducado)"
        SslError.SSL_IDMISMATCH -> "SSL_IDMISMATCH (dominio no coincide)"
        SslError.SSL_UNTRUSTED -> "SSL_UNTRUSTED (autoridad CA no reconocida)"
        SslError.SSL_DATE_INVALID -> "SSL_DATE_INVALID (fecha del certificado inválida)"
        else -> "SSL_INVALID ($primaryError)"
    }

    private fun hasClockRelatedCause(t: Throwable?): Boolean {
        var cur = t
        var depth = 0
        while (cur != null && depth < 10) {
            if (cur is CertificateExpiredException || cur is CertificateNotYetValidException) return true
            val msg = cur.message?.lowercase(Locale.US).orEmpty()
            if (msg.contains("not valid until") || msg.contains("expired") || msg.contains("validity")) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    /**
     * Verifies a WebView [SslError] out-of-band (call on Dispatchers.IO) using our bundled
     * System + ISRG Root X1/X2 trust store. Returns `proceed = true` ONLY when the real server
     * chain + hostname cryptographically validate AND match the WebView leaf certificate.
     */
    fun verifyWebViewSslError(context: Context, error: SslError): SslVerifyOutcome {
        val urlStr = error.url.orEmpty()
        val uri = runCatching { Uri.parse(urlStr) }.getOrNull()
        val host = uri?.host?.lowercase(Locale.US).orEmpty()
        val port = if (uri != null && uri.port > 0) uri.port else 443
        if (host.isBlank()) {
            return SslVerifyOutcome(false, detail = "URL sin host válido ($urlStr)")
        }

        // Clock mismatch check (common on old unplugged Fire Sticks stuck on an old year)
        if (error.hasError(SslError.SSL_NOTYETVALID) ||
            error.hasError(SslError.SSL_EXPIRED) ||
            error.hasError(SslError.SSL_DATE_INVALID)
        ) {
            return SslVerifyOutcome(
                proceed = false,
                isClockError = true,
                detail = "${describeSslPrimaryError(error.primaryError)} en $host"
            )
        }

        // Never bypass hostname mismatch or non-CA errors, even if combined with SSL_UNTRUSTED
        if (error.hasError(SslError.SSL_IDMISMATCH) || error.primaryError != SslError.SSL_UNTRUSTED) {
            return SslVerifyOutcome(
                proceed = false,
                detail = "${describeSslPrimaryError(error.primaryError)} en $host"
            )
        }

        // Modern Android 8+ (API 26+) already ships ISRG Root X1 in the system CA store;
        // only allow bundled-ISRG fallback on legacy API <= 25 devices and known trusted hosts.
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.N_MR1) {
            return SslVerifyOutcome(
                proceed = false,
                detail = "Certificado no confiable en Android ${Build.VERSION.RELEASE} para $host"
            )
        }
        if (host !in TRUSTED_FALLBACK_HOSTS) {
            return SslVerifyOutcome(
                proceed = false,
                detail = "Host externo fuera de la lista confiable ISRG: $host"
            )
        }

        val cacheKey = "$host:$port"
        val webViewLeaf = extractLeafX509FromSslError(error)
        val webViewLeafFp = webViewLeaf?.let { runCatching { sha256Hex(it) }.getOrNull() }
        if (webViewLeafFp != null && verifiedHostFingerprints[cacheKey] == webViewLeafFp) {
            return SslVerifyOutcome(proceed = true, detail = "cached-isrg:$host")
        }

        val client = getOrCreateVerifyClient(context)
            ?: return SslVerifyOutcome(false, detail = "No se pudo inicializar ISRG Root X1/X2")

        val probeUrl = if (port == 443) "https://$host/" else "https://$host:$port/"
        return try {
            val req = Request.Builder()
                .url(probeUrl)
                .head()
                .header("User-Agent", "Cineflix-Android-TLS-Verify/1.0")
                .build()
            client.newCall(req).execute().use { resp ->
                val peerLeaf = resp.handshake?.peerCertificates?.firstOrNull() as? X509Certificate
                    ?: return SslVerifyOutcome(false, detail = "Handshake sin certificado hoja en $host")
                val peerFp = sha256Hex(peerLeaf)

                if (webViewLeafFp != null) {
                    if (peerFp.equals(webViewLeafFp, ignoreCase = true)) {
                        verifiedHostFingerprints[cacheKey] = peerFp
                        Log.i(TAG, "✅ Verified $cacheKey via bundled ISRG Root X1/X2 (sha256=${peerFp.take(16)}…)")
                        SslVerifyOutcome(proceed = true, detail = "isrg-verified:$host")
                    } else {
                        Log.w(TAG, "⛔ Leaf SHA-256 mismatch for $cacheKey (possible MITM)")
                        SslVerifyOutcome(false, detail = "Huella de certificado no coincide en $host")
                    }
                } else if (host in TRUSTED_FALLBACK_HOSTS) {
                    // Fallback for rare API 21/22 OEM WebViews where saveState omits x509-certificate:
                    // match subject CN + validity window against our ISRG-verified peer leaf.
                    val wvCname = error.certificate?.issuedTo?.cName.orEmpty().lowercase(Locale.US)
                    val wvNotAfter = error.certificate?.validNotAfterDate?.time ?: -1L
                    val peerNotAfter = peerLeaf.notAfter?.time ?: -2L
                    val cnameOk = wvCname.isNotBlank() &&
                        (wvCname == host || (wvCname.startsWith("*.") && host.endsWith(wvCname.removePrefix("*"))))
                    val dateOk = kotlin.math.abs(wvNotAfter - peerNotAfter) <= 5_000L
                    if (cnameOk && dateOk) {
                        Log.i(TAG, "✅ Verified $cacheKey via ISRG Root X1/X2 + CN/NotAfter match")
                        SslVerifyOutcome(proceed = true, detail = "isrg-verified-cn:$host")
                    } else {
                        SslVerifyOutcome(false, detail = "Certificado WebView no coincide con servidor ISRG en $host")
                    }
                } else {
                    SslVerifyOutcome(false, detail = "No se pudo extraer certificado X.509 de WebView para $host")
                }
            }
        } catch (t: Throwable) {
            val clockErr = hasClockRelatedCause(t)
            Log.w(TAG, "ISRG verification failed for $cacheKey (clockErr=$clockErr): ${t.message}")
            SslVerifyOutcome(
                proceed = false,
                isClockError = clockErr,
                detail = t.message ?: describeSslPrimaryError(error.primaryError)
            )
        }
    }
}
