package com.limelight.ui.host

import android.util.Log
import com.limelight.nvstream.jni.MoonBridge
import com.limelight.rust.RustBridge
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import java.net.Proxy
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier

/**
 * Pure-Kotlin + Rust HTTP/HTTPS mTLS client for Sunshine / Apollo hosts.
 * Replaces legacy Java `NvHTTP.java` and `PairingManager.java`.
 */
class NvHttpClient(
    private val address: String,
    private val httpPort: Int = 47989,
    private val httpsPort: Int = 47984,
    private val uniqueId: String = "0123456789ABCDEF",
    private val identity: ClientIdentity,
    private val serverCert: X509Certificate? = null,
) {
    data class AppEntry(
        val id: Int,
        val title: String,
        val hdrSupported: Boolean,
    )

    data class PairOutcome(
        val paired: Boolean,
        val serverCertPem: String? = null,
        val errorMessage: String? = null,
    )

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
        .protocols(listOf(Protocol.HTTP_1_1))
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    // Pairing requests block on Sunshine/Apollo while waiting for user PIN entry
    private val pairingHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
        .protocols(listOf(Protocol.HTTP_1_1))
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    private val httpsClient: OkHttpClient by lazy {
        val (sslCtx, trustManager) = identity.createSslContext(serverCert)
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .protocols(listOf(Protocol.HTTP_1_1))
            .proxy(Proxy.NO_PROXY)
            .sslSocketFactory(sslCtx.socketFactory, trustManager)
            .hostnameVerifier(HostnameVerifier { _, _ -> true })
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val pairingHttpsClient: OkHttpClient by lazy {
        // During pairing step 5, trust the newly presented server cert while presenting our client cert
        val (sslCtx, trustManager) = identity.createSslContext(null)
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .protocols(listOf(Protocol.HTTP_1_1))
            .proxy(Proxy.NO_PROXY)
            .sslSocketFactory(sslCtx.socketFactory, trustManager)
            .hostnameVerifier(HostnameVerifier { _, _ -> true })
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    private fun hostForUrl(): String =
        if (address.contains(':') && !address.startsWith('[')) "[$address]" else address

    private fun randomUuid(): String = UUID.randomUUID().toString()

    fun getServerInfoRaw(preferHttps: Boolean = true): String {
        val path = "/serverinfo?uniqueid=$uniqueId&uuid=${randomUuid()}"
        return if (preferHttps) {
            try {
                getHttps(path)
            } catch (_: Exception) {
                getHttp(path)
            }
        } else {
            getHttp(path)
        }
    }

    /**
     * Queries `/serverinfo` strictly over HTTPS mTLS so HTTP `<PairStatus>0</PairStatus>`
     * never falsely marks an already-paired host as unpaired.
     */
    fun getServerInfoHttpsOnly(): String? {
        return try {
            val path = "/serverinfo?uniqueid=$uniqueId&uuid=${randomUuid()}"
            val xml = getHttps(path)
            Log.i(TAG, "HTTPS /serverinfo OK for $address:$httpsPort (PairStatus=${extractTag(xml, "PairStatus")})")
            xml
        } catch (e: Exception) {
            Log.w(TAG, "HTTPS /serverinfo check failed for $address:$httpsPort: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    fun getAppList(): List<AppEntry> {
        val rawXml = getHttps("/applist?uniqueid=$uniqueId&uuid=${randomUuid()}")
        if (RustBridge.isNativeLoaded) {
            val arr = JSONArray(RustBridge.nativeParseAppListXml(rawXml))
            return (0 until arr.length()).map { idx ->
                val obj = arr.getJSONObject(idx)
                AppEntry(
                    id = obj.getInt("id"),
                    title = obj.getString("title"),
                    hdrSupported = obj.optBoolean("hdr_supported", false),
                )
            }
        }
        return parseAppListFallback(rawXml)
    }

    fun launchOrResumeApp(
        action: String,
        appId: Int,
        width: Int,
        height: Int,
        fps: Int,
        riKeyHex: String,
        riKeyId: Int,
        playAudioOnHost: Boolean,
        gamepadMask: Int,
    ): String {
        val sops = 0
        val localAudio = if (playAudioOnHost) 1 else 0
        val extra = MoonBridge.getLaunchUrlQueryParameters() ?: ""
        val query = buildString {
            append("/$action?uniqueid=$uniqueId&uuid=${randomUuid()}")
            append("&appid=$appId")
            append("&mode=${width}x${height}x${fps}")
            append("&additionalStates=1&sops=$sops")
            append("&rikey=$riKeyHex&rikeyid=$riKeyId")
            append("&localAudioPlayMode=$localAudio")
            append("&surroundAudioInfo=196610")
            append("&remoteControllersBitmap=$gamepadMask&gcmap=$gamepadMask")
            append("&gcp=0")
            if (extra.isNotBlank()) {
                if (!extra.startsWith('&')) append('&')
                append(extra)
            }
        }
        return getHttps(query)
    }

    fun cancelApp(): Boolean {
        return try {
            val resp = getHttps("/cancel?uniqueid=$uniqueId&uuid=${randomUuid()}")
            extractTag(resp, "cancel") == "1" || resp.contains("status_code=\"200\"")
        } catch (_: Exception) {
            false
        }
    }

    fun unpair(): Boolean {
        return try {
            getHttp("/unpair?uniqueid=$uniqueId&uuid=${randomUuid()}")
            true
        } catch (_: Exception) {
            false
        }
    }

    fun pair(pin: String): PairOutcome {
        identity.ensureLoaded()
        val serverInfoXml = getServerInfoRaw(preferHttps = false)
        val appVersion = extractTag(serverInfoXml, "appversion") ?: "7.1.431.-1"
        val ctx = MoonBridge.allocatePairingContext(
            pin,
            identity.getClientCertPem(),
            identity.getClientKeyPem(),
            uniqueId,
            "roth",
            appVersion,
        )
        if (ctx == 0L) {
            return PairOutcome(false, errorMessage = "Failed to initialize pairing context")
        }
        var lastServerCertPem: String? = null
        try {
            var prevBody: ByteArray? = null
            while (true) {
                val step = MoonBridge.nextPairingStep(ctx, prevBody)
                    ?: return PairOutcome(false, errorMessage = "Pairing step returned null")
                when (step.status) {
                    MoonBridge.LI_PS_OK -> {
                        Log.i(TAG, "Pairing SUCCESS (certLen=${lastServerCertPem?.length ?: 0})")
                        return PairOutcome(true, serverCertPem = lastServerCertPem)
                    }
                    MoonBridge.LI_PS_INCORRECT_PIN -> {
                        return PairOutcome(false, errorMessage = "Incorrect PIN entered on host")
                    }
                    MoonBridge.LI_PS_ALREADY_IN_PROGRESS -> {
                        return PairOutcome(false, errorMessage = "Pairing already in progress on host")
                    }
                    MoonBridge.LI_PS_SEND_REQ -> {
                        val req = step.nextRequest
                            ?: return PairOutcome(false, errorMessage = "Missing pairing request")
                        if (!req.unverifiedCertPem.isNullOrBlank()) {
                            lastServerCertPem = req.unverifiedCertPem
                        }
                        val fullPath = if (req.query.isNullOrBlank()) {
                            req.path
                        } else {
                            "${req.path}?${req.query}"
                        }
                        val responseText = if (req.useHttps) {
                            sendRequest(https = true, path = fullPath, pairing = true, postBody = req.postBody, contentType = req.contentType)
                        } else {
                            sendRequest(https = false, path = fullPath, pairing = true, postBody = req.postBody, contentType = req.contentType)
                        }
                        Log.i(TAG, "Pairing step: ${req.path} (https=${req.useHttps}) -> ${responseText.take(140)}")
                        prevBody = responseText.toByteArray(Charsets.UTF_8)
                    }
                    else -> return PairOutcome(false, errorMessage = "Pairing failed (status=${step.status})")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Pairing failed: ${e.message}")
            return PairOutcome(false, errorMessage = e.message ?: "Pairing error")
        } finally {
            MoonBridge.freePairingContext(ctx)
        }
    }

    private fun sendRequest(
        https: Boolean,
        path: String,
        pairing: Boolean = false,
        postBody: ByteArray? = null,
        contentType: String? = null,
    ): String {
        val scheme = if (https) "https" else "http"
        val port = if (https) httpsPort else httpPort
        val url = "$scheme://${hostForUrl()}:$port$path"
        val builder = Request.Builder().url(url)
        if (postBody != null) {
            builder.post(postBody.toRequestBody(contentType?.toMediaTypeOrNull()))
        } else {
            builder.get()
        }
        val baseClient = when {
            https && pairing -> pairingHttpsClient
            https -> httpsClient
            pairing -> pairingHttpClient
            else -> httpClient
        }
        // Fresh SSLContext per HTTPS call avoids Conscrypt TLS session-ticket resumption,
        // which Sunshine rejects with TLSV1_ALERT_INTERNAL_ERROR on the 2nd consecutive call.
        val client = if (https) {
            val (freshCtx, freshTm) = identity.createSslContext(if (pairing) null else serverCert)
            baseClient.newBuilder()
                .sslSocketFactory(freshCtx.socketFactory, freshTm)
                .build()
        } else {
            baseClient
        }
        client.newCall(builder.build()).execute().use { resp ->
            return resp.body?.string().orEmpty()
        }
    }

    private fun getHttp(path: String, pairing: Boolean = false): String =
        sendRequest(https = false, path = path, pairing = pairing)

    private fun getHttps(path: String, pairing: Boolean = false): String =
        sendRequest(https = true, path = path, pairing = pairing)

    companion object {
        private const val TAG = "MoonlightRust"

        fun extractTag(xml: String, tag: String): String? {
            val open = "<$tag>"
            val close = "</$tag>"
            val start = xml.indexOf(open)
            if (start < 0) return null
            val end = xml.indexOf(close, start + open.length)
            if (end < 0) return null
            return xml.substring(start + open.length, end).trim()
        }

        private fun parseAppListFallback(xml: String): List<AppEntry> {
            val list = mutableListOf<AppEntry>()
            var cursor = 0
            while (true) {
                val s = xml.indexOf("<App>", cursor)
                if (s < 0) break
                val e = xml.indexOf("</App>", s)
                if (e < 0) break
                val block = xml.substring(s, e)
                val id = extractTag(block, "ID")?.toIntOrNull()
                val title = extractTag(block, "AppTitle")
                if (id != null && title != null) {
                    list.add(AppEntry(id, title, extractTag(block, "IsHdrSupported") == "1"))
                }
                cursor = e + 6
            }
            return list
        }
    }
}
