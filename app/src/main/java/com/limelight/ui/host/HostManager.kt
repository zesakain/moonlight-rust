package com.limelight.ui.host

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.limelight.rust.RustBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Pure-Kotlin + Rust host manager replacing `ComputerManagerService.java`.
 *
 * - Persists hosts in Rust `HostStore` (`filesDir/rust_hosts.json`)
 * - Auto-migrates existing paired hosts from legacy `computers4.db` on first load
 * - Runs pure-Rust mDNS discovery (`_nvstream._tcp.local`) + periodic `/serverinfo` polling
 * - Performs pairing, `/applist`, `/cancel`, `/unpair`, and Wake-on-LAN without legacy Java services
 */
class HostManager(private val context: Context) {
    data class ManagedHost(
        val uuid: String,
        val name: String,
        val address: String,
        val localAddress: String? = null,
        val externalAddress: String? = null,
        val httpPort: Int = 47989,
        val httpsPort: Int = 47984,
        val macAddress: String? = null,
        val online: Boolean = false,
        val paired: Boolean = false,
        val runningGameId: Int = 0,
        val serverCertPem: String? = null,
    )

    val identity = ClientIdentity(context)
    val uniqueId: String = loadOrCreateUniqueId()
    private val storePath: String = File(context.filesDir, "rust_hosts.json").absolutePath
    private val certDir: File = File(context.filesDir, "server_certs").apply { mkdirs() }
    private val hosts = ConcurrentHashMap<String, ManagedHost>()
    private val executor = Executors.newScheduledThreadPool(2)
    private var pollTask: ScheduledFuture<*>? = null

    fun start(onHostsChanged: (List<ManagedHost>) -> Unit) {
        executor.execute {
            identity.ensureLoaded()
            loadPersistedAndMigrateLegacy()
            onHostsChanged(sortedHosts())
            discoverMdnsAndProbe(onHostsChanged)
            pollAllHostsOnce(onHostsChanged)
        }
        pollTask?.cancel(false)
        pollTask = executor.scheduleWithFixedDelay(
            { pollAllHostsOnce(onHostsChanged) },
            5,
            6,
            TimeUnit.SECONDS,
        )
    }

    fun stop() {
        pollTask?.cancel(false)
        pollTask = null
    }

    fun shutdown() {
        stop()
        executor.shutdownNow()
    }

    fun getHost(uuid: String): ManagedHost? = hosts[uuid]

    fun sortedHosts(): List<ManagedHost> = hosts.values.sortedBy { it.name.lowercase() }

    fun addManualHost(rawAddress: String, onHostsChanged: (List<ManagedHost>) -> Unit): ManagedHost? {
        val probed = HostRepository.persistProbedHost(storePath, rawAddress, timeoutMs = 3_500) ?: return null
        val existing = hosts[probed.uniqueId]
        val certPem = existing?.serverCertPem ?: loadSavedServerCertPem(probed.uniqueId)
        val isLan = isLanAddress(probed.host)
        val mergedLocal = if (isLan) probed.host else existing?.localAddress ?: existing?.address?.takeIf(::isLanAddress)
        val mergedExternal = if (!isLan) probed.host else existing?.externalAddress ?: existing?.address?.takeIf { !isLanAddress(it) }
        val activeAddress = if (isLan) probed.host else (mergedLocal ?: probed.host)
        val merged = ManagedHost(
            uuid = probed.uniqueId,
            name = probed.hostname,
            address = activeAddress,
            localAddress = mergedLocal,
            externalAddress = mergedExternal,
            httpPort = probed.httpPort,
            httpsPort = probed.httpsPort,
            macAddress = probed.macAddress ?: existing?.macAddress,
            online = true,
            paired = probed.paired || existing?.paired == true,
            runningGameId = existing?.runningGameId ?: 0,
            serverCertPem = certPem,
        )
        hosts[merged.uuid] = merged
        onHostsChanged(sortedHosts())
        return merged
    }

    /**
     * Updates a host's LAN and Tailscale/WAN addresses independently without duplicating
     * the host or clearing its UUID pairing / server certificate.
     */
    fun updateHostEndpoints(
        uuid: String,
        localAddress: String?,
        externalAddress: String?,
        onHostsChanged: (List<ManagedHost>) -> Unit,
    ): Boolean {
        val existing = hosts[uuid] ?: return false
        val cleanLocal = localAddress?.trim()?.ifBlank { null }
        val cleanExternal = externalAddress?.trim()?.ifBlank { null }
        val preferred = cleanLocal ?: cleanExternal ?: existing.address
        hosts[uuid] = existing.copy(
            address = preferred,
            localAddress = cleanLocal,
            externalAddress = cleanExternal,
        )
        HostRepository.updateHostEndpoints(storePath, uuid, cleanLocal, cleanExternal)
        onHostsChanged(sortedHosts())
        return true
    }

    /** Resolves LAN endpoint first (fast 400ms probe) and falls back cleanly to Tailscale/WAN. */
    fun resolveActiveAddress(host: ManagedHost, timeoutMs: Int = 400): String {
        return HostRepository.resolveBestEndpoint(
            localAddress = host.localAddress,
            externalAddress = host.externalAddress,
            fallbackAddress = host.address,
            httpPort = host.httpPort,
            timeoutMs = timeoutMs,
        )
    }

    fun removeHost(uuid: String, onHostsChanged: (List<ManagedHost>) -> Unit) {
        hosts.remove(uuid)
        File(certDir, "$uuid.pem").delete()
        executor.execute { HostRepository.removePersistedHost(storePath, uuid) }
        onHostsChanged(sortedHosts())
    }

    fun saveServerCertPem(uuid: String, pem: String?) {
        if (pem.isNullOrBlank()) return
        File(certDir, "$uuid.pem").writeText(pem)
        hosts[uuid]?.let { cur ->
            hosts[uuid] = cur.copy(paired = true, serverCertPem = pem)
        }
    }

    fun createHttpClient(host: ManagedHost): NvHttpClient {
        return NvHttpClient(
            address = host.address,
            httpPort = host.httpPort,
            httpsPort = host.httpsPort,
            uniqueId = uniqueId,
            identity = identity,
            serverCert = ClientIdentity.parseServerCertPem(host.serverCertPem),
        )
    }

    private fun discoverMdnsAndProbe(onHostsChanged: (List<ManagedHost>) -> Unit) {
        val discovered = HostRepository.discoverMdnsHosts(timeoutMs = 1_500)
        for (d in discovered) {
            addManualHost("${d.address}:${d.port}", onHostsChanged)
        }
    }

    private fun pollAllHostsOnce(onHostsChanged: (List<ManagedHost>) -> Unit) {
        var changed = false
        for (host in hosts.values.toList()) {
            // Fast 400ms probe selects LAN when home, or falls back to Tailscale automatically when away.
            val candidateAddr = resolveActiveAddress(host, timeoutMs = 400)
            var probed = HostRepository.persistProbedHost(
                storePath,
                "$candidateAddr:${host.httpPort}",
                timeoutMs = 2_000,
            )
            // If LAN probe passed TCP transiently but /serverinfo failed, retry Tailscale/external endpoint.
            if (probed == null && !host.externalAddress.isNullOrBlank() && candidateAddr != host.externalAddress) {
                probed = HostRepository.persistProbedHost(
                    storePath,
                    "${host.externalAddress}:${host.httpPort}",
                    timeoutMs = 2_000,
                )
            }
            if (probed != null) {
                val activeHost = host.copy(
                    address = probed.host,
                    localAddress = if (isLanAddress(probed.host)) probed.host else host.localAddress,
                    externalAddress = if (!isLanAddress(probed.host)) probed.host else host.externalAddress,
                )
                var paired = host.paired
                var runningGame = host.runningGameId
                try {
                    // Use strict HTTPS mTLS so HTTP <PairStatus>0</PairStatus> never clobbers a paired host!
                    val xml = createHttpClient(activeHost).getServerInfoHttpsOnly()
                    if (xml != null) {
                        val ps = NvHttpClient.extractTag(xml, "PairStatus")
                        if (ps != null) paired = ps == "1"
                        runningGame = NvHttpClient.extractTag(xml, "currentgame")?.toIntOrNull() ?: runningGame
                    } else if (host.serverCertPem != null) {
                        paired = host.paired
                    }
                } catch (_: Exception) {
                }
                val updated = activeHost.copy(
                    name = probed.hostname,
                    httpsPort = probed.httpsPort,
                    macAddress = probed.macAddress ?: host.macAddress,
                    online = true,
                    paired = paired,
                    runningGameId = runningGame,
                )
                if (updated != host) {
                    hosts[host.uuid] = updated
                    changed = true
                }
            } else if (host.online) {
                hosts[host.uuid] = host.copy(online = false)
                changed = true
            }
        }
        if (changed) {
            onHostsChanged(sortedHosts())
        }
    }

    private fun loadPersistedAndMigrateLegacy() {
        if (RustBridge.isNativeLoaded) {
            try {
                val arr = JSONArray(RustBridge.nativeLoadHostsJson(storePath))
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val uuid = obj.getString("uuid")
                    val addr = obj.getString("address")
                    val storedLocal = obj.optString("local_address").takeIf { it.isNotBlank() && it != "null" }
                    val storedExt = obj.optString("external_address").takeIf { it.isNotBlank() && it != "null" }
                    val localAddr = storedLocal ?: addr.takeIf(::isLanAddress)
                    val extAddr = storedExt ?: addr.takeIf { !isLanAddress(it) }
                    hosts[uuid] = ManagedHost(
                        uuid = uuid,
                        name = obj.optString("hostname", "Sunshine Host"),
                        address = addr,
                        localAddress = localAddr,
                        externalAddress = extAddr,
                        httpPort = obj.optInt("http_port", 47989),
                        httpsPort = obj.optInt("https_port", 47984),
                        macAddress = obj.optString("mac_address").ifBlank { null },
                        online = false,
                        paired = obj.optBoolean("paired", false),
                        runningGameId = obj.optInt("current_game", 0),
                        serverCertPem = loadSavedServerCertPem(uuid),
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load Rust HostStore: ${e.message}")
            }
        }

        // One-time seamless import from legacy Moonlight SQLite DB so existing paired hosts (e.g. ELERA) stay paired
        val legacyDbFile = context.getDatabasePath("computers4.db")
        if (legacyDbFile.exists()) {
            try {
                SQLiteDatabase.openDatabase(legacyDbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("SELECT UUID, ComputerName, Addresses, MacAddress, ServerCert FROM Computers", null).use { c ->
                        while (c.moveToNext()) {
                            val uuid = c.getString(0) ?: continue
                            val name = c.getString(1) ?: "Sunshine Host"
                            val addressesJson = c.getString(2) ?: "{}"
                            val mac = if (c.isNull(3)) null else c.getString(3)
                            val certPem = if (c.isNull(4)) {
                                null
                            } else {
                                val derBytes = c.getBlob(4)
                                if (derBytes != null && derBytes.isNotEmpty()) {
                                    ClientIdentity.encodePem("CERTIFICATE", derBytes)
                                } else {
                                    null
                                }
                            }
                            if (!certPem.isNullOrBlank()) {
                                File(certDir, "$uuid.pem").writeText(certPem)
                            }
                            val existing = hosts[uuid]
                            if (existing != null) {
                                // Merge legacy paired cert even if rust_hosts.json already had an entry with paired=false!
                                if (existing.serverCertPem.isNullOrBlank() && !certPem.isNullOrBlank()) {
                                    hosts[uuid] = existing.copy(
                                        paired = true,
                                        serverCertPem = certPem,
                                        macAddress = existing.macAddress ?: mac,
                                    )
                                    Log.i(TAG, "Merged legacy paired cert into existing host: ${existing.name} ($uuid)")
                                }
                                continue
                            }
                            val (addr, port) = parseBestAddress(addressesJson)
                            val (legacyLocal, legacyRemote) = parseDualAddresses(addressesJson)
                            if (addr != null) {
                                hosts[uuid] = ManagedHost(
                                    uuid = uuid,
                                    name = name,
                                    address = addr,
                                    localAddress = legacyLocal ?: addr.takeIf(::isLanAddress),
                                    externalAddress = legacyRemote ?: addr.takeIf { !isLanAddress(it) },
                                    httpPort = port,
                                    httpsPort = 47984,
                                    macAddress = mac,
                                    online = false,
                                    paired = !certPem.isNullOrBlank(),
                                    serverCertPem = certPem,
                                )
                                Log.i(TAG, "Migrated legacy host from computers4.db: $name ($addr:$port, lan=$legacyLocal, ext=$legacyRemote, paired=${!certPem.isNullOrBlank()})")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Legacy computers4.db migration skipped: ${e.message}")
            }
        }
    }

    private fun parseBestAddress(jsonStr: String): Pair<String?, Int> {
        return try {
            val root = JSONObject(jsonStr)
            for (key in listOf("manual", "local", "remote", "ipv6")) {
                val obj = root.optJSONObject(key) ?: continue
                val addr = obj.optString("address")
                if (addr.isNotBlank()) {
                    return addr to obj.optInt("port", 47989)
                }
            }
            null to 47989
        } catch (_: Exception) {
            null to 47989
        }
    }

    private fun parseDualAddresses(jsonStr: String): Pair<String?, String?> {
        return try {
            val root = JSONObject(jsonStr)
            val local = root.optJSONObject("local")?.optString("address")?.takeIf { it.isNotBlank() }
            val remote = root.optJSONObject("remote")?.optString("address")?.takeIf { it.isNotBlank() }
                ?: root.optJSONObject("manual")?.optString("address")?.takeIf { it.isNotBlank() && !isLanAddress(it) }
            local to remote
        } catch (_: Exception) {
            null to null
        }
    }

    private fun isLanAddress(host: String): Boolean {
        val h = host.trim().lowercase()
        if (h.endsWith(".local")) return true
        val parts = h.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        // RFC1918 LAN only (excludes Tailscale CGNAT 100.64.0.0/10).
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
    }

    private fun loadSavedServerCertPem(uuid: String): String? {
        val f = File(certDir, "$uuid.pem")
        return if (f.exists()) f.readText() else null
    }

    private fun loadOrCreateUniqueId(): String {
        // Match legacy IdentityManager.java file path (`filesDir/uniqueid`) so existing Sunshine pairings remain valid!
        val uidFile = File(context.filesDir, "uniqueid")
        if (uidFile.exists()) {
            val fromFile = uidFile.readText().trim()
            if (fromFile.length == 16) {
                Log.i(TAG, "Loaded legacy uniqueid from filesDir/uniqueid: $fromFile")
                return fromFile
            }
        }
        val prefs = context.getSharedPreferences("UniqueId", Context.MODE_PRIVATE)
        val existing = prefs.getString("uniqueid", null)
        if (!existing.isNullOrBlank() && existing.length == 16) {
            uidFile.writeText(existing)
            return existing
        }
        val rng = java.security.SecureRandom()
        val bytes = ByteArray(8).also { rng.nextBytes(it) }
        val generated = bytes.joinToString("") { "%02X".format(it) }
        uidFile.writeText(generated)
        prefs.edit().putString("uniqueid", generated).apply()
        Log.i(TAG, "Generated new uniqueid: $generated")
        return generated
    }

    companion object {
        private const val TAG = "MoonlightRust"
    }
}
