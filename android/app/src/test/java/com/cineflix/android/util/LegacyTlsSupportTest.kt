package com.cineflix.android.util

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException

class LegacyTlsSupportTest {

    private fun openBundledIsrgStreams(): List<java.io.InputStream> {
        val rawDir = listOf(
            File("src/main/res/raw"),
            File("app/src/main/res/raw")
        ).first { it.isDirectory }
        val x1 = File(rawDir, "isrg_root_x1.pem")
        val x2 = File(rawDir, "isrg_root_x2.pem")
        assertTrue("isrg_root_x1.pem must exist", x1.isFile)
        assertTrue("isrg_root_x2.pem must exist", x2.isFile)
        return listOf(x1.inputStream(), x2.inputStream())
    }

    @Test
    fun bundledIsrgRootsAloneValidateLiveCineflixHttpsChain() {
        val (factory, tm) = LegacyTlsSupport.buildSslBundleFromStreams(
            extraRootPemStreams = openBundledIsrgStreams(),
            includeSystemTrustStore = false
        )
        assertEquals("Expected ISRG Root X1 and X2 only", 2, tm.acceptedIssuers.size)

        val client = OkHttpClient.Builder()
            .sslSocketFactory(factory, tm)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()

        val req = Request.Builder()
            .url("https://cineflixapp.duckdns.org/")
            .head()
            .build()
        client.newCall(req).execute().use { resp ->
            val peerLeaf = resp.handshake?.peerCertificates?.firstOrNull() as? X509Certificate
            assertNotNull("Expected X509 leaf certificate", peerLeaf)
            val fp = LegacyTlsSupport.sha256Hex(peerLeaf!!)
            assertEquals("Expected 64-char SHA-256 hex fingerprint", 64, fp.length)
            assertTrue("Expected HTTP 2xx/3xx from Cineflix, got ${resp.code}", resp.code in 200..399)
        }
    }

    @Test
    fun bundledIsrgRootsAloneRejectNonLetsEncryptCertificate() {
        val (factory, tm) = LegacyTlsSupport.buildSslBundleFromStreams(
            extraRootPemStreams = openBundledIsrgStreams(),
            includeSystemTrustStore = false
        )
        val client = OkHttpClient.Builder()
            .sslSocketFactory(factory, tm)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        try {
            client.newCall(Request.Builder().url("https://www.google.com/").head().build()).execute().use {
                fail("ISRG-only TrustManager must NOT trust Google Trust Services root")
            }
        } catch (expected: SSLHandshakeException) {
            // Expected — proves zero blind SSL bypass
        }
    }
}
