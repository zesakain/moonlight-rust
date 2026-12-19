package com.limelight.ui.host

import android.util.Log
import com.limelight.rust.RustBridge
import org.json.JSONArray
import org.json.JSONObject

/**
 * Thin Kotlin repository delegating host discovery (mDNS), HTTP `/serverinfo` probing,
 * Wake-on-LAN, app-list XML parsing, and pairing PIN generation to the Rust core via JNI.
 *
 * Phase 2 of ADR-0003 (Zero-Java migration): replaces legacy `AddComputerManually.java`,
 * `MdnsDiscoveryAgent.java`, and `PairingManager.generatePinString()`.
 */
object HostRepository {
    private const val TAG = "MoonlightRust"

    data class DiscoveredMdnsHost(
        val hostname: String,
        val address: String,
        val port: Int,
    )

    data class ProbedHost(
        val host: String,
        val httpPort: Int,
        val hostname: String,
        val uniqueId: String,
        val httpsPort: Int,
        val paired: Boolean,
        val macAddress: String?,
    )

    fun discoverMdnsHosts(timeoutMs: Int = 1_500): List<DiscoveredMdnsHost> {
        if (!RustBridge.isNativeLoaded) return emptyList()
        return try {
            val raw = RustBridge.nativeDiscoverMdnsHosts(timeoutMs)
            val arr = JSONArray(raw)
            val list = ArrayList<DiscoveredMdnsHost>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    DiscoveredMdnsHost(
                        hostname = obj.optString("hostname", "Sunshine Host"),
                        address = obj.getString("address"),
                        port = obj.optInt("port", 47989),
                    )
                )
            }
            if (list.isNotEmpty()) {
                Log.i(TAG, "Rust mDNS discovered ${list.size} host(s): ${list.joinToString { "${it.hostname}@${it.address}" }}")
            }
            list
        } catch (e: Exception) {
            Log.w(TAG, "Rust mDNS discovery failed: ${e.message}")
            emptyList()
        }
    }

    fun probeHost(address: String, timeoutMs: Int = 3_000): ProbedHost? {
        if (!RustBridge.isNativeLoaded) return null
        return try {
            val raw = RustBridge.nativeProbeHost(address.trim(), timeoutMs)
            if (raw.isBlank()) return null
            val root = JSONObject(raw)
            val info = root.getJSONObject("server_info")
            val result = ProbedHost(
                host = root.getString("host"),
                httpPort = root.optInt("http_port", 47989),
                hostname = info.optString("hostname", root.getString("host")),
                uniqueId = info.getString("unique_id"),
                httpsPort = info.optInt("https_port", 47984),
                paired = info.optBoolean("paired", false),
                macAddress = info.optString("mac_address").ifBlank { null },
            )
            Log.i(TAG, "Rust probeHost OK: ${result.hostname} (${result.host}:${result.httpPort}, uuid=${result.uniqueId})")
            result
        } catch (e: Exception) {
            Log.w(TAG, "Rust probeHost failed for '$address': ${e.message}")
            null
        }
    }

    fun generatePairPin(): String {
        return if (RustBridge.isNativeLoaded) {
            RustBridge.nativeGeneratePairPin()
        } else {
            String.format("%04d", java.security.SecureRandom().nextInt(10_000))
        }
    }

    fun persistProbedHost(storePath: String, rawAddress: String, timeoutMs: Int = 3_000): ProbedHost? {
        if (!RustBridge.isNativeLoaded) return null
        val raw = RustBridge.nativeProbeHost(rawAddress.trim(), timeoutMs)
        if (raw.isBlank()) return null
        RustBridge.nativeUpsertHostFromProbe(storePath, raw)
        return try {
            val root = JSONObject(raw)
            val info = root.getJSONObject("server_info")
            ProbedHost(
                host = root.getString("host"),
                httpPort = root.optInt("http_port", 47989),
                hostname = info.optString("hostname", root.getString("host")),
                uniqueId = info.getString("unique_id"),
                httpsPort = info.optInt("https_port", 47984),
                paired = info.optBoolean("paired", false),
                macAddress = info.optString("mac_address").ifBlank { null },
            )
        } catch (_: Exception) {
            null
        }
    }

    fun removePersistedHost(storePath: String, uuid: String) {
        if (RustBridge.isNativeLoaded) {
            RustBridge.nativeRemoveHost(storePath, uuid)
        }
    }

    fun updateHostEndpoints(
        storePath: String,
        uuid: String,
        localAddress: String?,
        externalAddress: String?,
    ): Boolean {
        if (!RustBridge.isNativeLoaded) return false
        return RustBridge.nativeUpdateHostEndpoints(
            storePath,
            uuid,
            localAddress?.trim().orEmpty(),
            externalAddress?.trim().orEmpty(),
        ) == 0
    }

    /**
     * Performs a fast probe (default 400ms) on `localAddress:httpPort`.
     * Selects `localAddress` when reachable on LAN; otherwise falls back automatically
     * to `externalAddress` (Tailscale/WAN) without throwing.
     */
    fun resolveBestEndpoint(
        localAddress: String?,
        externalAddress: String?,
        fallbackAddress: String,
        httpPort: Int = 47989,
        timeoutMs: Int = 400,
    ): String {
        val local = localAddress?.trim().orEmpty()
        val ext = externalAddress?.trim().orEmpty()
        val fb = fallbackAddress.trim()
        if (local.isEmpty() && ext.isEmpty()) return fb
        if (RustBridge.isNativeLoaded) {
            val resolved = RustBridge.nativeResolveBestHostEndpoint(local, ext, fb, httpPort, timeoutMs)
            if (resolved.isNotBlank()) return resolved
        }
        return if (local.isNotEmpty() && isTcpReachable(local, httpPort, timeoutMs)) {
            local
        } else {
            ext.ifEmpty { local.ifEmpty { fb } }
        }
    }

    private fun isTcpReachable(host: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            java.net.Socket().use { sock ->
                sock.connect(java.net.InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    data class PersistedHost(
        val uuid: String,
        val hostname: String,
        val address: String,
        val localAddress: String?,
        val externalAddress: String?,
        val httpPort: Int,
        val httpsPort: Int,
        val macAddress: String?,
        val paired: Boolean,
        val currentGame: Int,
    )

    data class RemoteApp(
        val id: Int,
        val title: String,
        val hdrSupported: Boolean,
    )

    fun initIdentity(identityDir: String): String {
        if (!RustBridge.isNativeLoaded) return "0123456789ABCDEF"
        return RustBridge.nativeInitIdentity(identityDir).ifBlank { "0123456789ABCDEF" }
    }

    fun loadPersistedHosts(storePath: String): List<PersistedHost> {
        if (!RustBridge.isNativeLoaded) return emptyList()
        return try {
            val arr = JSONArray(RustBridge.nativeLoadHostsJson(storePath))
            (0 until arr.length()).map { idx ->
                val obj = arr.getJSONObject(idx)
                PersistedHost(
                    uuid = obj.getString("uuid"),
                    hostname = obj.optString("hostname", "Sunshine Host"),
                    address = obj.getString("address"),
                    localAddress = obj.optString("local_address").takeIf { it.isNotBlank() && it != "null" },
                    externalAddress = obj.optString("external_address").takeIf { it.isNotBlank() && it != "null" },
                    httpPort = obj.optInt("http_port", 47989),
                    httpsPort = obj.optInt("https_port", 47984),
                    macAddress = obj.optString("mac_address").ifBlank { null },
                    paired = obj.optBoolean("paired", false),
                    currentGame = obj.optInt("current_game", 0),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun pairHostMtls(
        identityDir: String,
        host: String,
        httpPort: Int,
        httpsPort: Int,
        pin: String,
    ): Result<String> {
        if (!RustBridge.isNativeLoaded) return Result.failure(IllegalStateException("Rust JNI not loaded"))
        val resp = RustBridge.nativePairHostMtls(identityDir, host, httpPort, httpsPort, pin)
        return if (resp.startsWith("OK:")) {
            Result.success(resp.removePrefix("OK:"))
        } else {
            Result.failure(IllegalStateException(resp.removePrefix("ERR:")))
        }
    }

    fun fetchAppListMtls(identityDir: String, host: String, httpsPort: Int): List<RemoteApp> {
        if (!RustBridge.isNativeLoaded) return emptyList()
        return try {
            val arr = JSONArray(RustBridge.nativeFetchAppListMtls(identityDir, host, httpsPort))
            (0 until arr.length()).map { idx ->
                val obj = arr.getJSONObject(idx)
                RemoteApp(
                    id = obj.getInt("id"),
                    title = obj.getString("title"),
                    hdrSupported = obj.optBoolean("hdr_supported", false),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun launchAppMtls(
        identityDir: String,
        host: String,
        httpsPort: Int,
        appId: Int,
        width: Int,
        height: Int,
        fps: Int,
        riKeyHex: String,
        riKeyId: Int,
        localAudio: Boolean,
        resume: Boolean,
    ): String? {
        if (!RustBridge.isNativeLoaded) return null
        return RustBridge.nativeLaunchAppMtls(
            identityDir,
            host,
            httpsPort,
            appId,
            width,
            height,
            fps,
            riKeyHex,
            riKeyId,
            if (localAudio) 1 else 0,
            if (resume) 1 else 0,
        ).ifBlank { null }
    }

    fun cancelAppMtls(identityDir: String, host: String, httpsPort: Int): Boolean {
        return RustBridge.isNativeLoaded &&
            RustBridge.nativeCancelAppMtls(identityDir, host, httpsPort) == 0
    }

    fun unpairHostMtls(identityDir: String, host: String, httpPort: Int): Boolean {
        return RustBridge.isNativeLoaded &&
            RustBridge.nativeUnpairHostMtls(identityDir, host, httpPort) == 0
    }

    fun testHostConnectivity(host: String, httpPort: Int = 47989, httpsPort: Int = 47984): String {
        if (!RustBridge.isNativeLoaded) {
            return "Rust transport library not loaded."
        }
        val raw = RustBridge.nativeTestHostConnectivity(host, httpPort, httpsPort)
        if (raw.isBlank()) return "Connectivity test failed for $host."
        return try {
            val root = JSONObject(raw)
            val checks = root.getJSONArray("checks")
            buildString {
                appendLine("Host: ${root.optString("host", host)}")
                appendLine()
                for (i in 0 until checks.length()) {
                    val c = checks.getJSONObject(i)
                    val mark = if (c.optBoolean("reachable")) "OK" else "BLOCKED"
                    appendLine("• Port ${c.optInt("port")} (${c.optString("label")}): $mark")
                }
            }.trimEnd()
        } catch (e: Exception) {
            "Connectivity test parse error: ${e.message}"
        }
    }
}
