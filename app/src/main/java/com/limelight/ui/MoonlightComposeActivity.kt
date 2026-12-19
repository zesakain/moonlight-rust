package com.limelight.ui

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.limelight.R
import com.limelight.rust.OperatingMode
import com.limelight.rust.RustBridge
import com.limelight.ui.controller.LiveStreamOverlayHost
import com.limelight.ui.host.ClientIdentity
import com.limelight.ui.host.HostManager
import com.limelight.ui.host.HostRepository
import com.limelight.ui.host.NvHttpClient
import com.limelight.ui.screens.HostAppSummary
import com.limelight.ui.screens.PairedHostSummary

/**
 * Primary Moonlight Rust entry Activity — 100% Kotlin + Rust host management,
 * pairing, mDNS discovery, WOL, diagnostics, and Compose/AGSL/Canvas UI.
 */
class MoonlightComposeActivity : ComponentActivity() {
    private lateinit var hostManager: HostManager

    private val hostSummaries = mutableStateListOf<PairedHostSummary>()
    private val selectedHostName = mutableStateOf("No Host Selected")
    private var selectedHostUuid: String? = null
    private val hostApps = mutableStateListOf<HostAppSummary>()
    private val appEntries = linkedMapOf<String, NvHttpClient.AppEntry>()

    private val showAddHostDialog = mutableStateOf(false)
    private val addHostInput = mutableStateOf("")
    private val addHostStatus = mutableStateOf<String?>(null)
    private val addHostBusy = mutableStateOf(false)
    private val pairingDialogText = mutableStateOf<String?>(null)
    private val networkTestDialogText = mutableStateOf<String?>(null)

    private val editEndpointsHostUuid = mutableStateOf<String?>(null)
    private val editLocalIpInput = mutableStateOf("")
    private val editExternalIpInput = mutableStateOf("")

    private val showControllerOnlyDialog = mutableStateOf(false)
    private val coHostInput = mutableStateOf("")
    private val coPortInput = mutableStateOf(ControllerOnlyActivity.DEFAULT_PORT.toString())
    private val coSecretInput = mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        hostManager = HostManager(this)

        setContent {
            MoonlightRootApp(
                hosts = hostSummaries,
                apps = hostApps,
                activeHostName = selectedHostName.value,
                onAddHostManually = {
                    addHostInput.value = ""
                    addHostStatus.value = null
                    addHostBusy.value = false
                    showAddHostDialog.value = true
                },
                onSelectHost = { summary, onReadyForLibrary ->
                    val host = hostManager.getHost(summary.id)
                    if (host != null) {
                        handleHostClick(host, onReadyForLibrary)
                    }
                },
                onLaunchApp = { appSummary ->
                    launchAppOnSelectedHost(appSummary, LiveStreamOverlayHost.MODE_GAME_STREAMING)
                },
                onLaunchModeSession = { mode ->
                    launchModeOnPairedHost(mode)
                },
                onWakeHost = { hostId -> sendWol(hostId) },
                onQuitRunningApp = { hostId -> quitRunningApp(hostId) },
                onUnpairHost = { hostId -> unpairHost(hostId) },
                onRemoveHost = { hostId -> removeHost(hostId) },
                onEditEndpoints = { hostId ->
                    val h = hostManager.getHost(hostId)
                    if (h != null) {
                        editLocalIpInput.value = h.localAddress.orEmpty()
                        editExternalIpInput.value = h.externalAddress.orEmpty()
                        editEndpointsHostUuid.value = hostId
                    }
                },
                onTestNetwork = { runRustNetworkTest() },
                onLandscapeModeChanged = { landscape ->
                    applyOrientationAndFullscreen(landscape)
                },
            )

            if (showAddHostDialog.value) {
                AlertDialog(
                    onDismissRequest = {
                        if (!addHostBusy.value) showAddHostDialog.value = false
                    },
                    title = { Text("Add Host Manually (Rust)") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "Enter Sunshine/Apollo IP address or hostname (optional :port, default 47989).",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            OutlinedTextField(
                                value = addHostInput.value,
                                onValueChange = { addHostInput.value = it },
                                label = { Text("Host Address") },
                                placeholder = { Text("192.168.1.10 or 100.x.x.x:47989") },
                                singleLine = true,
                                enabled = !addHostBusy.value,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            addHostStatus.value?.let { status ->
                                Text(
                                    text = status,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(
                            enabled = !addHostBusy.value && addHostInput.value.isNotBlank(),
                            onClick = { addHostViaRust(addHostInput.value) },
                        ) {
                            Text(if (addHostBusy.value) "Probing..." else "Add Host")
                        }
                    },
                    dismissButton = {
                        TextButton(
                            enabled = !addHostBusy.value,
                            onClick = { showAddHostDialog.value = false },
                        ) {
                            Text("Cancel")
                        }
                    },
                )
            }

            pairingDialogText.value?.let { pinMsg ->
                AlertDialog(
                    onDismissRequest = {},
                    title = { Text(getString(R.string.pair_pairing_title)) },
                    text = { Text(pinMsg) },
                    confirmButton = {
                        TextButton(onClick = { pairingDialogText.value = null }) {
                            Text("Dismiss")
                        }
                    },
                )
            }

            networkTestDialogText.value?.let { report ->
                AlertDialog(
                    onDismissRequest = { networkTestDialogText.value = null },
                    title = { Text("Rust Network Diagnostics") },
                    text = { Text(report) },
                    confirmButton = {
                        TextButton(onClick = { networkTestDialogText.value = null }) {
                            Text("Close")
                        }
                    },
                )
            }

            editEndpointsHostUuid.value?.let { targetUuid ->
                AlertDialog(
                    onDismissRequest = { editEndpointsHostUuid.value = null },
                    title = { Text("Edit LAN & Tailscale IPs") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "Moonlight auto-probes LAN first (400ms) and falls back to Tailscale when away. Pairing & UUID stay intact.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            OutlinedTextField(
                                value = editLocalIpInput.value,
                                onValueChange = { editLocalIpInput.value = it },
                                label = { Text("LAN IP (localAddress)") },
                                placeholder = { Text("192.168.100.27") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = editExternalIpInput.value,
                                onValueChange = { editExternalIpInput.value = it },
                                label = { Text("Tailscale / Remote IP (externalAddress)") },
                                placeholder = { Text("100.113.74.123") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(
                            enabled = editLocalIpInput.value.isNotBlank() || editExternalIpInput.value.isNotBlank(),
                            onClick = {
                                hostManager.updateHostEndpoints(
                                    uuid = targetUuid,
                                    localAddress = editLocalIpInput.value,
                                    externalAddress = editExternalIpInput.value,
                                ) { hosts -> runOnUiThread { rebuildHostSummaries(hosts) } }
                                editEndpointsHostUuid.value = null
                                Toast.makeText(this@MoonlightComposeActivity, "Updated dual endpoints", Toast.LENGTH_SHORT).show()
                            },
                        ) {
                            Text("Save")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { editEndpointsHostUuid.value = null }) {
                            Text("Cancel")
                        }
                    },
                )
            }

            if (showControllerOnlyDialog.value) {
                AlertDialog(
                    onDismissRequest = { showControllerOnlyDialog.value = false },
                    title = { Text("Controller-Only Mode (No Video/Audio)") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "Connects via encrypted UDP to moonlight-controller-host on your PC (zero video/audio).",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            OutlinedTextField(
                                value = coHostInput.value,
                                onValueChange = { coHostInput.value = it },
                                label = { Text("Host IP") },
                                placeholder = { Text("192.168.100.27 or 100.x.x.x") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = coPortInput.value,
                                onValueChange = { coPortInput.value = it.filter(Char::isDigit) },
                                label = { Text("UDP Port") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = coSecretInput.value,
                                onValueChange = { coSecretInput.value = it },
                                label = { Text("Pairing Secret (min 8 chars)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(
                            enabled = coHostInput.value.isNotBlank() && coSecretInput.value.length >= 8,
                            onClick = {
                                val host = coHostInput.value.trim()
                                val port = coPortInput.value.toIntOrNull() ?: ControllerOnlyActivity.DEFAULT_PORT
                                val secret = coSecretInput.value
                                getSharedPreferences("moonlight_controller_only", MODE_PRIVATE).edit()
                                    .putString("host", host)
                                    .putInt("port", port)
                                    .putString("secret", secret)
                                    .apply()
                                showControllerOnlyDialog.value = false
                                val intent = Intent(this@MoonlightComposeActivity, ControllerOnlyActivity::class.java).apply {
                                    putExtra(ControllerOnlyActivity.EXTRA_HOST, host)
                                    putExtra(ControllerOnlyActivity.EXTRA_PORT, port)
                                    putExtra(ControllerOnlyActivity.EXTRA_SECRET, secret)
                                }
                                startActivity(intent)
                            },
                        ) {
                            Text("Connect")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showControllerOnlyDialog.value = false }) {
                            Text("Cancel")
                        }
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hostManager.start { hosts ->
            runOnUiThread { rebuildHostSummaries(hosts) }
        }
    }

    override fun onPause() {
        super.onPause()
        hostManager.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        hostManager.shutdown()
    }

    private fun rebuildHostSummaries(hosts: List<HostManager.ManagedHost>) {
        hostSummaries.clear()
        for (h in hosts) {
            val statusText = when {
                !h.online -> "Offline"
                h.paired -> "Online · Paired"
                else -> "Online · Tap to Pair"
            }
            val info = buildString {
                appendLine("Name: ${h.name}")
                appendLine("UUID: ${h.uuid}")
                appendLine("Status: $statusText")
                appendLine("Active Address: ${h.address}:${h.httpPort}")
                appendLine("LAN IP: ${h.localAddress ?: "—"}")
                appendLine("Tailscale / Remote IP: ${h.externalAddress ?: "—"}")
                appendLine("HTTPS Port: ${h.httpsPort}")
                appendLine("MAC: ${h.macAddress ?: "Unknown"}")
                append("Running App ID: ${h.runningGameId}")
            }
            hostSummaries.add(
                PairedHostSummary(
                    id = h.uuid,
                    name = h.name,
                    address = h.address,
                    online = h.online,
                    activeModeLabel = statusText,
                    paired = h.paired,
                    runningGameId = h.runningGameId,
                    macAddress = h.macAddress,
                    detailsText = info,
                )
            )
        }
    }

    private fun addHostViaRust(rawAddress: String) {
        addHostBusy.value = true
        addHostStatus.value = "Probing $rawAddress via Rust HTTP..."
        Thread {
            val added = hostManager.addManualHost(rawAddress) { hosts ->
                runOnUiThread { rebuildHostSummaries(hosts) }
            }
            runOnUiThread {
                addHostBusy.value = false
                if (added != null) {
                    showAddHostDialog.value = false
                    Toast.makeText(this, "Added host: ${added.name}", Toast.LENGTH_SHORT).show()
                } else {
                    addHostStatus.value = "Could not reach $rawAddress over HTTP /serverinfo."
                }
            }
        }.start()
    }

    private fun handleHostClick(host: HostManager.ManagedHost, onReadyForLibrary: () -> Unit) {
        if (!host.online) {
            Toast.makeText(this, getString(R.string.pair_pc_offline), Toast.LENGTH_SHORT).show()
            return
        }
        if (!host.paired) {
            doPair(host, onReadyForLibrary)
        } else {
            loadAppsForHost(host, onReadyForLibrary)
        }
    }

    private fun doPair(host: HostManager.ManagedHost, onPaired: () -> Unit) {
        Toast.makeText(this, getString(R.string.pairing), Toast.LENGTH_SHORT).show()
        Thread {
            val pinStr = HostRepository.generatePairPin()
            runOnUiThread {
                pairingDialogText.value =
                    "${getString(R.string.pair_pairing_msg)} $pinStr\n\n${getString(R.string.pair_pairing_help)}"
            }
            val outcome = try {
                hostManager.createHttpClient(host).pair(pinStr)
            } finally {
                runOnUiThread { pairingDialogText.value = null }
            }

            if (outcome.paired) {
                hostManager.saveServerCertPem(host.uuid, outcome.serverCertPem)
                val updated = hostManager.getHost(host.uuid) ?: host.copy(paired = true)
                runOnUiThread {
                    rebuildHostSummaries(hostManager.sortedHosts())
                    loadAppsForHost(updated, onPaired)
                }
            } else {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        outcome.errorMessage ?: getString(R.string.pair_fail),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }.start()
    }

    private fun loadAppsForHost(host: HostManager.ManagedHost, onLoaded: () -> Unit) {
        selectedHostUuid = host.uuid
        selectedHostName.value = host.name
        Thread {
            try {
                val parsed = hostManager.createHttpClient(host).getAppList()
                runOnUiThread {
                    hostApps.clear()
                    appEntries.clear()
                    for (app in parsed) {
                        val idStr = app.id.toString()
                        appEntries[idStr] = app
                        hostApps.add(
                            HostAppSummary(
                                id = idStr,
                                title = app.title,
                                category = if (app.title.contains("Desktop", ignoreCase = true)) {
                                    "Remote Desktop"
                                } else {
                                    "Sunshine App"
                                },
                                isRunning = host.runningGameId != 0 && host.runningGameId == app.id,
                                hdrSupported = app.hdrSupported,
                            )
                        )
                    }
                    onLoaded()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Failed to load apps: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun launchAppOnSelectedHost(appSummary: HostAppSummary, operatingMode: String) {
        val uuid = selectedHostUuid ?: return
        val host = hostManager.getHost(uuid) ?: return
        val app = appEntries[appSummary.id] ?: return
        val intent = Intent(this, StreamingActivity::class.java).apply {
            putExtra("Host", host.address)
            putExtra("LocalAddress", host.localAddress)
            putExtra("ExternalAddress", host.externalAddress)
            putExtra("Port", host.httpPort)
            putExtra("HttpsPort", host.httpsPort)
            putExtra("AppName", app.title)
            putExtra("AppId", app.id)
            putExtra("HDR", app.hdrSupported)
            putExtra("UniqueId", hostManager.uniqueId)
            putExtra("UUID", host.uuid)
            putExtra("PcName", host.name)
            putExtra(LiveStreamOverlayHost.EXTRA_OPERATING_MODE, operatingMode)
            ClientIdentity.parseServerCertPem(host.serverCertPem)?.let { cert ->
                putExtra("ServerCert", cert.encoded)
            }
        }
        startActivity(intent)
    }

    private fun launchModeOnPairedHost(mode: OperatingMode) {
        val onlinePaired = hostManager.sortedHosts().firstOrNull { it.online && it.paired }
        if (onlinePaired == null) {
            Toast.makeText(
                this,
                "Pair an online Sunshine host first (tap + or tap a discovered PC)",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val modeExtra = when (mode) {
            OperatingMode.GameStreaming -> LiveStreamOverlayHost.MODE_GAME_STREAMING
            OperatingMode.RemoteDesktop -> LiveStreamOverlayHost.MODE_REMOTE_DESKTOP
            OperatingMode.ControllerOnly -> LiveStreamOverlayHost.MODE_CONTROLLER_ONLY
        }
        loadAppsForHost(onlinePaired) {
            val desktop = hostApps.firstOrNull { it.title.contains("Desktop", ignoreCase = true) }
                ?: hostApps.firstOrNull()
            if (desktop != null) {
                launchAppOnSelectedHost(desktop, modeExtra)
            } else {
                Toast.makeText(this, "No apps returned by ${onlinePaired.name}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun sendWol(hostId: String) {
        val host = hostManager.getHost(hostId) ?: return
        val mac = host.macAddress
        if (mac.isNullOrBlank()) {
            Toast.makeText(this, "No MAC address available for ${host.name}", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            val ok = RustBridge.isNativeLoaded && RustBridge.nativeSendWol(mac, "255.255.255.255") == 0
            runOnUiThread {
                val msg = if (ok) {
                    "Wake-on-LAN sent via Rust to ${host.name}"
                } else {
                    "Wake-on-LAN failed for ${host.name}"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun quitRunningApp(hostId: String) {
        val host = hostManager.getHost(hostId) ?: return
        if (host.runningGameId == 0) {
            Toast.makeText(this, "No app currently running on ${host.name}", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            val ok = hostManager.createHttpClient(host).cancelApp()
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (ok) "Quit app on ${host.name}" else "Failed to quit app on ${host.name}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }.start()
    }

    private fun unpairHost(hostId: String) {
        val host = hostManager.getHost(hostId) ?: return
        if (!host.online) {
            Toast.makeText(this, getString(R.string.error_pc_offline), Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, getString(R.string.unpairing), Toast.LENGTH_SHORT).show()
        Thread {
            val ok = hostManager.createHttpClient(host).unpair()
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (ok) getString(R.string.unpair_success) else getString(R.string.unpair_fail),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }.start()
    }

    private fun removeHost(hostId: String) {
        val host = hostManager.getHost(hostId) ?: return
        hostManager.removeHost(hostId) { hosts ->
            runOnUiThread { rebuildHostSummaries(hosts) }
        }
        Toast.makeText(this, "Removed ${host.name}", Toast.LENGTH_SHORT).show()
    }

    private fun runRustNetworkTest() {
        val target = selectedHostUuid?.let { hostManager.getHost(it) }
            ?: hostManager.sortedHosts().firstOrNull()
        if (target == null) {
            networkTestDialogText.value = "Add or discover a Sunshine/Apollo host first to run Rust port diagnostics."
            return
        }
        networkTestDialogText.value = "Testing TCP ports on ${target.address} via Rust..."
        Thread {
            val report = HostRepository.testHostConnectivity(target.address, target.httpPort, target.httpsPort)
            runOnUiThread { networkTestDialogText.value = report }
        }.start()
    }

    private fun applyOrientationAndFullscreen(landscape: Boolean) {
        requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (landscape) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}
