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
}
