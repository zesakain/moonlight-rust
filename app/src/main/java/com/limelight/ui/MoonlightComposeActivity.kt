package com.limelight.ui

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.IBinder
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
import com.limelight.binding.PlatformBinding
import com.limelight.binding.crypto.AndroidCryptoProvider
import com.limelight.computers.ComputerManagerListener
import com.limelight.computers.ComputerManagerService
import com.limelight.nvstream.http.ComputerDetails
import com.limelight.nvstream.http.NvApp
import com.limelight.nvstream.http.NvHTTP
import com.limelight.nvstream.http.PairingManager.PairState
import com.limelight.rust.OperatingMode
import com.limelight.rust.RustBridge
import com.limelight.ui.controller.LiveStreamOverlayHost
import com.limelight.ui.host.HostRepository
import com.limelight.ui.screens.HostAppSummary
import com.limelight.ui.screens.PairedHostSummary
import com.limelight.utils.ServerHelper
import java.io.File
import java.io.StringReader

class MoonlightComposeActivity : ComponentActivity() {
    private var managerBinder: ComputerManagerService.ComputerManagerBinder? = null
    private var serviceBound = false
    private var runningPolling = false

    private val discoveredComputers = linkedMapOf<String, ComputerDetails>()
    private val hostSummaries = mutableStateListOf<PairedHostSummary>()
    private val selectedHostName = mutableStateOf("No Host Selected")
    private var selectedComputerUuid: String? = null
    private val hostApps = mutableStateListOf<HostAppSummary>()
    private val hostNvApps = linkedMapOf<String, NvApp>()
    private val showAddHostDialog = mutableStateOf(false)
    private val addHostInput = mutableStateOf("")
    private val addHostStatus = mutableStateOf<String?>(null)
    private val addHostBusy = mutableStateOf(false)
    private val pairingDialogText = mutableStateOf<String?>(null)
    private val networkTestDialogText = mutableStateOf<String?>(null)
    private val rustHostsPath: String
        get() = File(filesDir, "rust_hosts.json").absolutePath

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, binder: IBinder) {
            val localBinder = binder as ComputerManagerService.ComputerManagerBinder
            Thread {
                localBinder.waitForReady()
                managerBinder = localBinder
                startComputerUpdates()
                AndroidCryptoProvider(this@MoonlightComposeActivity).clientCertificate
            }.start()
        }

        override fun onServiceDisconnected(className: ComponentName) {
            managerBinder = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        serviceBound = bindService(
            Intent(this, ComputerManagerService::class.java),
            serviceConnection,
            BIND_AUTO_CREATE,
        )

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
                    val details = discoveredComputers[summary.id]
                    if (details != null) {
                        handleHostClick(details, onReadyForLibrary)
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
                    confirmButton = {},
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
        }
    }

    override fun onResume() {
        super.onResume()
        startComputerUpdates()
    }

    override fun onPause() {
        super.onPause()
        stopComputerUpdates(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (serviceBound) {
            stopComputerUpdates(false)
            unbindService(serviceConnection)
            serviceBound = false
        }
    }

    private fun startComputerUpdates() {
        val binder = managerBinder ?: return
        if (runningPolling) return
        runningPolling = true
        binder.startPolling(object : ComputerManagerListener {
            override fun notifyComputerUpdated(details: ComputerDetails) {
                runOnUiThread {
                    if (details.uuid == null) return@runOnUiThread
                    discoveredComputers[details.uuid] = details
                    rebuildHostSummaries()
                }
            }
        })
        Thread {
            val mdnsHosts = HostRepository.discoverMdnsHosts(timeoutMs = 1_200)
            for (h in mdnsHosts) {
                try {
                    val details = ComputerDetails().apply {
                        manualAddress = ComputerDetails.AddressTuple(h.address, h.port)
                    }
                    binder.addComputerBlocking(details)
                } catch (_: Exception) {
                }
            }
        }.start()
    }

    private fun addHostViaRust(rawAddress: String) {
        val binder = managerBinder ?: return
        addHostBusy.value = true
        addHostStatus.value = "Probing $rawAddress via Rust HTTP..."
        Thread {
            val probed = HostRepository.persistProbedHost(rustHostsPath, rawAddress, timeoutMs = 3_500)
            val targetHost = probed?.host ?: rawAddress.trim().substringBefore(':')
            val targetPort = probed?.httpPort ?: rawAddress.trim().substringAfter(':', "").toIntOrNull() ?: NvHTTP.DEFAULT_HTTP_PORT
            val added = try {
                val details = ComputerDetails().apply {
                    manualAddress = ComputerDetails.AddressTuple(targetHost, targetPort)
                }
                binder.addComputerBlocking(details)
            } catch (_: Exception) {
                false
            }
            runOnUiThread {
                addHostBusy.value = false
                if (added) {
                    val label = probed?.hostname ?: targetHost
                    showAddHostDialog.value = false
                    Toast.makeText(this, "Added host: $label", Toast.LENGTH_SHORT).show()
                } else {
                    addHostStatus.value = if (probed != null) {
                        "Reached ${probed.hostname}, but registration failed. Check firewall/ports."
                    } else {
                        "Could not reach $rawAddress on port $targetPort."
                    }
                }
            }
        }.start()
    }

    private fun stopComputerUpdates(wait: Boolean) {
        val binder = managerBinder ?: return
        if (!runningPolling) return
        runningPolling = false
        binder.stopPolling()
        if (wait) {
            binder.waitForPollingStopped()
        }
    }

    private fun rebuildHostSummaries() {
        hostSummaries.clear()
        for (details in discoveredComputers.values) {
            val online = details.state == ComputerDetails.State.ONLINE
            val paired = details.pairState == PairState.PAIRED
            val statusText = when {
                !online -> "Offline"
                paired -> "Online · Paired"
                else -> "Online · Tap to Pair"
            }
            val addr = details.activeAddress?.address
                ?: details.localAddress?.address
                ?: details.manualAddress?.address
                ?: "Discovering..."
            val info = buildString {
                appendLine("Name: ${details.name ?: "Unknown"}")
                appendLine("UUID: ${details.uuid}")
                appendLine("State: ${details.state} · Pair: ${details.pairState}")
                appendLine("Active: ${details.activeAddress ?: "None"}")
                appendLine("Local: ${details.localAddress ?: "None"}")
                appendLine("Remote: ${details.remoteAddress ?: "None"}")
                appendLine("Manual: ${details.manualAddress ?: "None"}")
                appendLine("IPv6: ${details.ipv6Address ?: "None"}")
                appendLine("MAC: ${details.macAddress ?: "Unknown"}")
                appendLine("HTTPS Port: ${details.httpsPort}")
                append("Running App ID: ${details.runningGameId}")
            }
            hostSummaries.add(
                PairedHostSummary(
                    id = details.uuid,
                    name = details.name ?: "Sunshine Host",
                    address = addr,
                    online = online,
                    activeModeLabel = statusText,
                    paired = paired,
                    runningGameId = details.runningGameId,
                    macAddress = details.macAddress,
                    detailsText = info,
                )
            )
        }
    }

    private fun handleHostClick(details: ComputerDetails, onReadyForLibrary: () -> Unit) {
        if (details.state != ComputerDetails.State.ONLINE || details.activeAddress == null) {
            Toast.makeText(this, getString(R.string.pair_pc_offline), Toast.LENGTH_SHORT).show()
            return
        }
        if (details.pairState != PairState.PAIRED) {
            doPair(details, onReadyForLibrary)
        } else {
            loadAppsForHost(details, onReadyForLibrary)
        }
    }

    private fun doPair(computer: ComputerDetails, onPaired: () -> Unit) {
        val binder = managerBinder ?: return
        Toast.makeText(this, getString(R.string.pairing), Toast.LENGTH_SHORT).show()
        Thread {
            var message: String? = null
            var success = false
            try {
                stopComputerUpdates(true)
                val httpConn = NvHTTP(
                    ServerHelper.getCurrentAddressFromComputer(computer),
                    computer.httpsPort,
                    binder.uniqueId,
                    computer.serverCert,
                    PlatformBinding.getCryptoProvider(this),
                )
                if (httpConn.pairState == PairState.PAIRED) {
                    success = true
                } else {
                    val pinStr = HostRepository.generatePairPin()
                    runOnUiThread {
                        pairingDialogText.value =
                            "${getString(R.string.pair_pairing_msg)} $pinStr\n\n${getString(R.string.pair_pairing_help)}"
                    }
                    val pm = httpConn.pairingManager
                    when (pm.pair(httpConn.getServerInfo(true), pinStr)) {
                        PairState.PIN_WRONG -> message = getString(R.string.pair_incorrect_pin)
                        PairState.FAILED -> message = getString(R.string.pair_fail)
                        PairState.ALREADY_IN_PROGRESS -> message = getString(R.string.pair_already_in_progress)
                        PairState.PAIRED -> {
                            success = true
                            binder.getComputer(computer.uuid)?.serverCert = pm.pairedCert
                            computer.serverCert = pm.pairedCert
                            computer.pairState = PairState.PAIRED
                            binder.invalidateStateForComputer(computer.uuid)
                        }
                        else -> message = getString(R.string.pair_fail)
                    }
                }
            } catch (e: Exception) {
                message = e.message ?: getString(R.string.pair_fail)
            } finally {
                runOnUiThread { pairingDialogText.value = null }
                startComputerUpdates()
            }

            runOnUiThread {
                if (message != null) {
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
                if (success) {
                    loadAppsForHost(computer, onPaired)
                }
            }
        }.start()
    }

    private fun loadAppsForHost(computer: ComputerDetails, onLoaded: () -> Unit) {
        val binder = managerBinder ?: return
        selectedComputerUuid = computer.uuid
        selectedHostName.value = computer.name ?: "Sunshine Host"
        Thread {
            try {
                val rawList = if (!computer.rawAppList.isNullOrBlank()) {
                    computer.rawAppList
                } else {
                    val httpConn = NvHTTP(
                        ServerHelper.getCurrentAddressFromComputer(computer),
                        computer.httpsPort,
                        binder.uniqueId,
                        computer.serverCert,
                        PlatformBinding.getCryptoProvider(this),
                    )
                    httpConn.appListRaw
                }
                val parsed: List<NvApp> = if (RustBridge.isNativeLoaded) {
                    val jsonArr = org.json.JSONArray(RustBridge.nativeParseAppListXml(rawList))
                    (0 until jsonArr.length()).map { idx ->
                        val obj = jsonArr.getJSONObject(idx)
                        NvApp(obj.getString("title"), obj.getInt("id"), obj.optBoolean("hdr_supported", false))
                    }
                } else {
                    NvHTTP.getAppListByReader(StringReader(rawList))
                }
                runOnUiThread {
                    hostApps.clear()
                    hostNvApps.clear()
                    for (app in parsed) {
                        val idStr = app.appId.toString()
                        hostNvApps[idStr] = app
                        hostApps.add(
                            HostAppSummary(
                                id = idStr,
                                title = app.appName,
                                category = if (app.appName.contains("Desktop", ignoreCase = true)) "Remote Desktop" else "Sunshine App",
                                isRunning = computer.runningGameId != 0 && computer.runningGameId == app.appId,
                                hdrSupported = app.isHdrSupported,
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
        val binder = managerBinder ?: return
        val uuid = selectedComputerUuid ?: return
        val computer = discoveredComputers[uuid] ?: return
        val nvApp = hostNvApps[appSummary.id] ?: return
        val intent = ServerHelper.createStartIntent(this, nvApp, computer, binder)
        intent.putExtra(LiveStreamOverlayHost.EXTRA_OPERATING_MODE, operatingMode)
        startActivity(intent)
    }

    private fun launchModeOnPairedHost(mode: OperatingMode) {
        val onlinePaired = discoveredComputers.values.firstOrNull {
            it.state == ComputerDetails.State.ONLINE && it.pairState == PairState.PAIRED
        }
        if (onlinePaired == null) {
            Toast.makeText(this, "Pair an online Sunshine host first (tap + or tap a discovered PC)", Toast.LENGTH_LONG).show()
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
        val computer = discoveredComputers[hostId] ?: return
        val mac = computer.macAddress
        if (mac.isNullOrBlank()) {
            Toast.makeText(this, "No MAC address available for ${computer.name}", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            val ok = if (RustBridge.isNativeLoaded) {
                RustBridge.nativeSendWol(mac, "255.255.255.255") == 0
            } else {
                try {
                    com.limelight.nvstream.wol.WakeOnLanSender.sendWolPacket(computer)
                    true
                } catch (_: Exception) {
                    false
                }
            }
            runOnUiThread {
                val msg = if (ok) {
                    "Wake-on-LAN sent via Rust to ${computer.name}"
                } else {
                    "Wake-on-LAN failed for ${computer.name}"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun quitRunningApp(hostId: String) {
        val binder = managerBinder ?: return
        val computer = discoveredComputers[hostId] ?: return
        if (computer.runningGameId == 0) {
            Toast.makeText(this, "No app currently running on ${computer.name}", Toast.LENGTH_SHORT).show()
            return
        }
        val runningApp = hostNvApps[computer.runningGameId.toString()]
            ?: NvApp("app", computer.runningGameId, false)
        ServerHelper.doQuit(this, computer, runningApp, binder) {
            computer.runningGameId = 0
            runOnUiThread { rebuildHostSummaries() }
        }
    }

    private fun unpairHost(hostId: String) {
        val binder = managerBinder ?: return
        val computer = discoveredComputers[hostId] ?: return
        if (computer.state == ComputerDetails.State.OFFLINE || computer.activeAddress == null) {
            Toast.makeText(this, getString(R.string.error_pc_offline), Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, getString(R.string.unpairing), Toast.LENGTH_SHORT).show()
        Thread {
            var message: String
            try {
                val httpConn = NvHTTP(
                    ServerHelper.getCurrentAddressFromComputer(computer),
                    computer.httpsPort,
                    binder.uniqueId,
                    computer.serverCert,
                    PlatformBinding.getCryptoProvider(this),
                )
                httpConn.unpair()
                message = if (httpConn.pairState == PairState.NOT_PAIRED) {
                    computer.pairState = PairState.NOT_PAIRED
                    binder.invalidateStateForComputer(computer.uuid)
                    getString(R.string.unpair_success)
                } else {
                    getString(R.string.unpair_fail)
                }
            } catch (_: Exception) {
                message = getString(R.string.unpair_error)
            }
            runOnUiThread {
                rebuildHostSummaries()
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun removeHost(hostId: String) {
        val binder = managerBinder ?: return
        val computer = discoveredComputers.remove(hostId) ?: return
        binder.removeComputer(computer)
        Thread { HostRepository.removePersistedHost(rustHostsPath, hostId) }.start()
        rebuildHostSummaries()
        Toast.makeText(this, "Removed ${computer.name}", Toast.LENGTH_SHORT).show()
    }

    private fun runRustNetworkTest() {
        val target = selectedComputerUuid?.let { discoveredComputers[it] }
            ?: discoveredComputers.values.firstOrNull()
        val host = target?.activeAddress?.address
            ?: target?.localAddress?.address
            ?: target?.manualAddress?.address
        if (host.isNullOrBlank()) {
            networkTestDialogText.value = "Add or discover a Sunshine/Apollo host first to run Rust port diagnostics."
            return
        }
        val httpPort = target?.activeAddress?.port ?: NvHTTP.DEFAULT_HTTP_PORT
        val httpsPort = target?.httpsPort?.takeIf { it > 0 } ?: 47984
        networkTestDialogText.value = "Testing TCP ports on $host via Rust..."
        Thread {
            val report = HostRepository.testHostConnectivity(host, httpPort, httpsPort)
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
