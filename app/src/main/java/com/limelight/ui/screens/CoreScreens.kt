package com.limelight.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Gamepad
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import android.content.Intent
import android.preference.PreferenceManager
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.platform.LocalContext
import com.limelight.platform.AudioMuteState
import com.limelight.platform.SettingsRepository
import com.limelight.rust.BuiltinProfiles
import com.limelight.rust.OperatingMode
import kotlin.math.max
import kotlin.math.min
import com.limelight.ui.shaders.lunarGlassSurface
import com.limelight.ui.theme.LocalLunarPalette
import com.limelight.ui.theme.LunarAccessibilityConfig
import com.limelight.ui.theme.LunarAppearance

data class PairedHostSummary(
    val id: String,
    val name: String,
    val address: String,
    val online: Boolean,
    val activeModeLabel: String,
    val paired: Boolean = false,
    val runningGameId: Int = 0,
    val macAddress: String? = null,
    val detailsText: String = "",
)

data class HostAppSummary(
    val id: String,
    val title: String,
    val category: String,
    val isRunning: Boolean = false,
    val hdrSupported: Boolean = false,
)

@Composable
fun HomeScreen(
    hosts: List<PairedHostSummary>,
    recentApps: List<HostAppSummary>,
    selectedMode: OperatingMode,
    onSelectMode: (OperatingMode) -> Unit,
    onAddHost: () -> Unit,
    onOpenHost: (PairedHostSummary) -> Unit,
    onLaunchApp: (HostAppSummary) -> Unit,
    onLaunchMode: (OperatingMode) -> Unit,
    onWakeHost: (String) -> Unit,
    onQuitRunningApp: (String) -> Unit,
    onUnpairHost: (String) -> Unit,
    onRemoveHost: (String) -> Unit,
    onEditEndpoints: (String) -> Unit = {},
    onTestNetwork: () -> Unit,
    onOpenStudio: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val palette = LocalLunarPalette.current
    var actionHost by remember { mutableStateOf<PairedHostSummary?>(null) }
    var detailsHost by remember { mutableStateOf<PairedHostSummary?>(null) }

    if (actionHost != null) {
        val h = actionHost!!
        AlertDialog(
            onDismissRequest = { actionHost = null },
            title = { Text(h.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${h.address} · ${h.activeModeLabel}", style = MaterialTheme.typography.bodyMedium)
                    if (!h.macAddress.isNullOrBlank()) {
                        FilterChip(
                            selected = false,
                            onClick = {
                                onWakeHost(h.id)
                                actionHost = null
                            },
                            label = { Text("Wake-on-LAN (WOL)") },
                        )
                    }
                    if (h.runningGameId != 0) {
                        FilterChip(
                            selected = false,
                            onClick = {
                                onQuitRunningApp(h.id)
                                actionHost = null
                            },
                            label = { Text("Quit Running App") },
                        )
                    }
                    FilterChip(
                        selected = false,
                        onClick = {
                            onTestNetwork()
                            actionHost = null
                        },
                        label = { Text("Test Network Connection") },
                    )
                    FilterChip(
                        selected = false,
                        onClick = {
                            onEditEndpoints(h.id)
                            actionHost = null
                        },
                        label = { Text("Edit LAN / Tailscale IPs") },
                    )
                    FilterChip(
                        selected = false,
                        onClick = {
                            detailsHost = h
                            actionHost = null
                        },
                        label = { Text("View Host Details") },
                    )
                    if (h.paired && h.online) {
                        FilterChip(
                            selected = false,
                            onClick = {
                                onUnpairHost(h.id)
                                actionHost = null
                            },
                            label = { Text("Unpair PC") },
                        )
                    }
                    FilterChip(
                        selected = false,
                        onClick = {
                            onRemoveHost(h.id)
                            actionHost = null
                        },
                        label = { Text("Delete PC") },
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { actionHost = null }) { Text("Close") }
            },
        )
    }

    if (detailsHost != null) {
        AlertDialog(
            onDismissRequest = { detailsHost = null },
            title = { Text("Host Details") },
            text = { Text(detailsHost!!.detailsText, style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(onClick = { detailsHost = null }) { Text("OK") }
            },
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
            .safeDrawingPadding(),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Moonlight Rust", style = MaterialTheme.typography.headlineMedium, color = palette.textPrimary)
                    Text("Precision streaming & programmable virtual input", style = MaterialTheme.typography.bodyMedium, color = palette.textSecondary)
                }
                Row {
                    IconButton(onClick = onAddHost) {
                        Icon(Icons.Rounded.Add, contentDescription = "Add PC", tint = palette.silverHighlight)
                    }
                    IconButton(onClick = onOpenStudio) {
                        Icon(Icons.Rounded.Tune, contentDescription = "Controller Studio", tint = palette.silverHighlight)
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Settings", tint = palette.silverHighlight)
                    }
                }
            }
        }

        item {
            Text("Operating Mode", style = MaterialTheme.typography.titleMedium, color = palette.textSecondary)
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                OperatingMode.entries.forEach { mode ->
                    val active = mode == selectedMode
                    val icon = when (mode) {
                        OperatingMode.GameStreaming -> Icons.Rounded.PlayArrow
                        OperatingMode.RemoteDesktop -> Icons.Rounded.DesktopWindows
                        OperatingMode.ControllerOnly -> Icons.Rounded.Gamepad
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(MaterialTheme.shapes.medium)
                            .lunarGlassSurface(active = active)
                            .clickable {
                                onSelectMode(mode)
                                onLaunchMode(mode)
                            }
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(icon, contentDescription = mode.label, tint = if (active) palette.lunarAccent else palette.silverHighlight)
                        Text(mode.label, style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                        Text(mode.subtitle, style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Paired & Discovered PCs", style = MaterialTheme.typography.titleMedium, color = palette.textSecondary)
                FilterChip(selected = false, onClick = onAddHost, label = { Text("+ Add IP") })
            }
            Spacer(Modifier.height(10.dp))
            if (hosts.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .lunarGlassSurface()
                        .clickable { onAddHost() }
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("Searching LAN for Sunshine / Apollo...", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    Text("Ensure Sunshine is running on the same Wi-Fi, or tap here to add your PC IP manually.", style = MaterialTheme.typography.bodyMedium, color = palette.textSecondary)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    hosts.forEach { host ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .lunarGlassSurface(active = host.online)
                                .clickable { onOpenHost(host) }
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Computer, contentDescription = null, tint = palette.silverHighlight, modifier = Modifier.size(28.dp))
                            Spacer(Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(host.name, style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                                Text("${host.address} · ${host.activeModeLabel}", style = MaterialTheme.typography.bodyMedium, color = palette.textSecondary)
                            }
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(if (host.online) palette.statusConnected else palette.statusOffline),
                            )
                            IconButton(onClick = { actionHost = host }) {
                                Icon(Icons.Rounded.MoreVert, contentDescription = "Host Options", tint = palette.textSecondary)
                            }
                        }
                    }
                }
            }
        }

        if (recentApps.isNotEmpty()) {
            item {
                Text("Host Applications", style = MaterialTheme.typography.titleMedium, color = palette.textSecondary)
                Spacer(Modifier.height(10.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(recentApps) { app ->
                        Column(
                            modifier = Modifier
                                .width(160.dp)
                                .clip(MaterialTheme.shapes.medium)
                                .lunarGlassSurface()
                                .clickable { onLaunchApp(app) }
                                .padding(14.dp),
                        ) {
                            Text(app.title, style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                            Spacer(Modifier.height(4.dp))
                            Text(app.category, style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun HostLibraryScreen(
    hostName: String,
    apps: List<HostAppSummary>,
    onLaunchApp: (HostAppSummary) -> Unit,
    onQuitRunningApp: () -> Unit,
    onBack: () -> Unit,
) {
    val palette = LocalLunarPalette.current
    var query by remember { mutableStateOf("") }
    val filtered = remember(apps, query) {
        if (query.isBlank()) apps else apps.filter { it.title.contains(query, ignoreCase = true) }
    }
    val hasRunning = apps.any { it.isRunning }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
            .safeDrawingPadding()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text(hostName, style = MaterialTheme.typography.headlineMedium, color = palette.textPrimary)
                Text("Host Application Library", style = MaterialTheme.typography.bodyMedium, color = palette.textSecondary)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (hasRunning) {
                    FilterChip(selected = true, onClick = onQuitRunningApp, label = { Text("Quit App") })
                }
                FilterChip(selected = false, onClick = onBack, label = { Text("Back") })
            }
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Filter games & desktop apps") },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 170.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(filtered) { app ->
                Column(
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.medium)
                        .lunarGlassSurface(active = app.isRunning)
                        .clickable { onLaunchApp(app) }
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(app.title, style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    val meta = buildString {
                        append(app.category)
                        if (app.isRunning) append(" · Running")
                        if (app.hdrSupported) append(" · HDR")
                    }
                    Text(meta, style = MaterialTheme.typography.labelMedium, color = if (app.isRunning) palette.statusConnected else palette.textSecondary)
                }
            }
        }
    }
}

@Composable
fun SettingsScreen(
    appearance: LunarAppearance,
    onAppearanceChange: (LunarAppearance) -> Unit,
    accessibility: LunarAccessibilityConfig,
    onAccessibilityChange: (LunarAccessibilityConfig) -> Unit,
    onTestNetwork: () -> Unit,
    onBack: () -> Unit,
) {
    val palette = LocalLunarPalette.current
    val context = LocalContext.current
    val prefs = remember { PreferenceManager.getDefaultSharedPreferences(context) }
    val dm = context.resources.displayMetrics
    val nativeRes = "${max(dm.widthPixels, dm.heightPixels)}x${min(dm.widthPixels, dm.heightPixels)}"
    var search by remember { mutableStateOf("") }
    var audioOnServer by remember { mutableStateOf(prefs.getBoolean("checkbox_host_audio", false)) }
    val controllerPrefs = remember(context) {
        context.getSharedPreferences("moonlight_rust_controller_layouts", android.content.Context.MODE_PRIVATE)
    }
    var defaultPresetId by remember {
        mutableStateOf(controllerPrefs.getString("active_profile_id", BuiltinProfiles.xboxStandard().id) ?: BuiltinProfiles.xboxStandard().id)
    }
    var resolution by remember { mutableStateOf(prefs.getString("list_resolution", "1280x720") ?: "1280x720") }
    var fps by remember { mutableStateOf(prefs.getString("list_fps", "60") ?: "60") }
    val settingsRepo = remember(context) { SettingsRepository(context) }
    var bitrateKbps by remember {
        mutableStateOf(
            settingsRepo.readStreamConfig().bitrateKbps.coerceIn(500, 150000)
        )
    }
    var videoFormat by remember { mutableStateOf(prefs.getString("video_format", "auto") ?: "auto") }
    var enableHdr by remember { mutableStateOf(prefs.getBoolean("checkbox_enable_hdr", false)) }
    var perfOverlay by remember { mutableStateOf(prefs.getBoolean("checkbox_enable_perf_overlay", false)) }
    var adaptiveBitrate by remember { mutableStateOf(prefs.getBoolean("adaptive_bitrate", true)) }
    var survivalMode by remember { mutableStateOf(prefs.getBoolean("checkbox_survival_mode", false)) }
    var activeSummary by remember {
        val cfg = settingsRepo.readStreamConfig()
        mutableStateOf("${cfg.width}×${cfg.height} @ ${cfg.fps} FPS · ${cfg.bitrateKbps / 1000f} Mbps · ${cfg.videoCodec.uppercase()}")
    }

    fun refreshSummary() {
        val cfg = settingsRepo.readStreamConfig()
        activeSummary = "${cfg.width}×${cfg.height} @ ${cfg.fps} FPS · ${cfg.bitrateKbps / 1000f} Mbps · ${cfg.videoCodec.uppercase()}"
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
            .safeDrawingPadding(),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Settings", style = MaterialTheme.typography.headlineMedium, color = palette.textPrimary)
                FilterChip(selected = false, onClick = onBack, label = { Text("Done") })
            }
        }

        item {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text("Search settings") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if ("video resolution fps bitrate codec hdr performance stream quality".contains(search.lowercase()) || search.isBlank()) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .lunarGlassSurface()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Video & Streaming Quality", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    Text("Active: $activeSummary", style = MaterialTheme.typography.labelMedium, color = palette.lunarAccent)

                    Text("Low-bandwidth presets (applies on next connection)", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                        listOf(Triple("640x360", 750, "360p · 0.75 Mbps"), Triple("854x480", 1500, "480p · 1.5 Mbps"), Triple("1280x720", 3000, "720p · 3 Mbps")).forEach { (res, rate, label) ->
                            FilterChip(
                                selected = resolution == res && fps == "30" && bitrateKbps == rate && !enableHdr,
                                onClick = {
                                    resolution = res
                                    fps = "30"
                                    bitrateKbps = rate
                                    enableHdr = false
                                    perfOverlay = true
                                    prefs.edit()
                                        .putString("list_resolution", res)
                                        .putString("list_fps", "30")
                                        .putBoolean("checkbox_unlock_fps", false)
                                        .putInt("seekbar_bitrate_kbps", rate)
                                        .putBoolean("checkbox_enable_hdr", false)
                                        .putBoolean("checkbox_enable_perf_overlay", true)
                                        .apply()
                                    refreshSummary()
                                },
                                label = { Text(label) },
                            )
                        }
                    }

                    Text("Resolution", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        listOf("640x360" to "360p", "854x480" to "480p", "1280x720" to "720p", "1920x1080" to "1080p", "2560x1440" to "1440p", "3840x2160" to "4K", nativeRes to "Native").forEach { (value, label) ->
                            FilterChip(
                                selected = resolution == value,
                                onClick = {
                                    resolution = value
                                    prefs.edit().putString("list_resolution", value).commit()
                                    refreshSummary()
                                },
                                label = { Text(label) },
                            )
                        }
                    }

                    Text("Frame Rate (FPS)", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        listOf("24", "30", "60", "90", "120").forEach { f ->
                            FilterChip(
                                selected = fps == f,
                                onClick = {
                                    fps = f
                                    prefs.edit()
                                        .putString("list_fps", f)
                                        .putBoolean("checkbox_unlock_fps", f.toInt() > 60)
                                        .commit()
                                    refreshSummary()
                                },
                                label = { Text("$f FPS") },
                            )
                        }
                    }

                    Text("Video Bitrate: ${bitrateKbps / 1000f} Mbps (0.5-150 Mbps)", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                    Slider(
                        value = bitrateKbps.toFloat(),
                        onValueChange = {
                            bitrateKbps = ((it.toInt() / 250) * 250).coerceIn(500, 150000)
                            prefs.edit().putInt("seekbar_bitrate_kbps", bitrateKbps).commit()
                            settingsRepo.clearLearnedOverrides()
                            refreshSummary()
                        },
                        valueRange = 500f..150000f,
                    )

                    Text("Video Codec", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        listOf("auto" to "Auto", "neverh265" to "H.264", "forceh265" to "HEVC", "forceav1" to "AV1").forEach { (value, label) ->
                            FilterChip(
                                selected = videoFormat == value,
                                onClick = {
                                    videoFormat = value
                                    prefs.edit().putString("video_format", value).commit()
                                    refreshSummary()
                                },
                                label = { Text(label) },
                            )
                        }
                    }

                    SettingToggleRow("Enable HDR", "Experimental HDR10 streaming", enableHdr) {
                        enableHdr = it
                        prefs.edit().putBoolean("checkbox_enable_hdr", it).commit()
                        refreshSummary()
                    }
                    SettingToggleRow("Performance Overlay", "Show rendered FPS, network RTT, decoder queue & IDR requests", perfOverlay) {
                        perfOverlay = it
                        prefs.edit().putBoolean("checkbox_enable_perf_overlay", it).commit()
                        refreshSummary()
                    }
                    SettingToggleRow("Adaptive bitrate", "Learn from sustained congestion; adjust the next connection, up to your selected bitrate.", adaptiveBitrate) {
                        adaptiveBitrate = it
                        settingsRepo.setAdaptiveBitrate(it)
                    }
                    SettingToggleRow(
                        "Survival Mode (<200 Kbps)",
                        "Emergency 720p 5–15 FPS (~150 Kbps), pauses client audio & prioritizes AV1/HEVC",
                        survivalMode,
                    ) {
                        survivalMode = it
                        settingsRepo.setSurvivalMode(it)
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = false,
                            onClick = {
                                resolution = "1280x720"
                                fps = "60"
                                bitrateKbps = 5000
                                videoFormat = "auto"
                                enableHdr = false
                                perfOverlay = false
                                adaptiveBitrate = true
                                survivalMode = false
                                settingsRepo.setAdaptiveBitrate(true, reset = true)
                                settingsRepo.setSurvivalMode(false)
                                prefs.edit()
                                    .putString("list_resolution", "1280x720")
                                    .putString("list_fps", "60")
                                    .putBoolean("checkbox_unlock_fps", false)
                                    .putInt("seekbar_bitrate_kbps", 5000)
                                    .putString("video_format", "auto")
                                    .putBoolean("checkbox_enable_hdr", false)
                                    .putBoolean("checkbox_enable_perf_overlay", false)
                                    .commit()
                                refreshSummary()
                            },
                            label = { Text("Reset Defaults") },
                        )
                        FilterChip(
                            selected = false,
                            onClick = onTestNetwork,
                            label = { Text("Test Network") },
                        )
                    }
                }
            }
        }

        if ("controller layout preset default xbox switch nintendo mmorpg gamepad".contains(search.lowercase()) || search.isBlank()) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .lunarGlassSurface()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Default Controller Layout", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    Text(
                        "Automatically loads this preset every time you start a stream or Controller-Only session.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textSecondary,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        BuiltinProfiles.allPresets().forEach { preset ->
                            FilterChip(
                                selected = defaultPresetId == preset.id,
                                onClick = {
                                    defaultPresetId = preset.id
                                    controllerPrefs.edit().putString("active_profile_id", preset.id).apply()
                                },
                                label = { Text(preset.name) },
                            )
                        }
                    }
                }
            }
        }

        if ("audio sound server client pc hp speaker".contains(search.lowercase()) || search.isBlank()) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .lunarGlassSurface()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Stream Audio Output", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    Text(
                        "Choose whether game & desktop audio plays on your phone (Client) or PC speakers (Server).",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textSecondary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !audioOnServer,
                            onClick = {
                                audioOnServer = false
                                AudioMuteState.clientAudioMuted = false
                                PreferenceManager.getDefaultSharedPreferences(context)
                                    .edit().putBoolean("checkbox_host_audio", false).apply()
                            },
                            label = { Text("Client (HP)") },
                        )
                        FilterChip(
                            selected = audioOnServer,
                            onClick = {
                                audioOnServer = true
                                AudioMuteState.clientAudioMuted = true
                                PreferenceManager.getDefaultSharedPreferences(context)
                                    .edit().putBoolean("checkbox_host_audio", true).apply()
                            },
                            label = { Text("Server (PC)") },
                        )
                    }
                }
            }
        }

        if ("appearance theme oled dark light".contains(search.lowercase()) || search.isBlank()) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .lunarGlassSurface()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Appearance", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LunarAppearance.entries.forEach { mode ->
                            FilterChip(
                                selected = mode == appearance,
                                onClick = { onAppearanceChange(mode) },
                                label = { Text(mode.label) },
                            )
                        }
                    }
                }
            }
        }

        if ("accessibility motion transparency shaders haptic left-handed".contains(search.lowercase()) || search.isBlank()) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .lunarGlassSurface()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("Rendering & Accessibility", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    SettingToggleRow("Reduced Motion", "Disable spring animations", accessibility.reducedMotion) {
                        onAccessibilityChange(accessibility.copy(reducedMotion = it))
                    }
                    SettingToggleRow("Reduced Transparency", "Opaque high-contrast surfaces", accessibility.reducedTransparency) {
                        onAccessibilityChange(accessibility.copy(reducedTransparency = it))
                    }
                    SettingToggleRow("Adaptive AGSL Shaders", "Procedural glass & lighting (API 33+)", accessibility.adaptiveShadersEnabled) {
                        onAccessibilityChange(accessibility.copy(adaptiveShadersEnabled = it))
                    }
                    SettingToggleRow("Left-Handed Controller Layout", "Mirror virtual controller horizontally", accessibility.leftHandedLayout) {
                        onAccessibilityChange(accessibility.copy(leftHandedLayout = it))
                    }
                    Text("Haptic Feedback Strength: ${(accessibility.hapticStrength * 100).toInt()}%", color = palette.textSecondary, style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = accessibility.hapticStrength,
                        onValueChange = { onAccessibilityChange(accessibility.copy(hapticStrength = it)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val palette = LocalLunarPalette.current
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
            Text(subtitle, style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
