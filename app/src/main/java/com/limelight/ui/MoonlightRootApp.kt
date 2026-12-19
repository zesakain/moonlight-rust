package com.limelight.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.limelight.rust.BuiltinProfiles
import com.limelight.rust.ControllerMaterialPreset
import com.limelight.rust.OperatingMode
import com.limelight.ui.screens.ControllerOnlyScreen
import com.limelight.ui.screens.ControllerStudioScreen
import com.limelight.ui.screens.HomeScreen
import com.limelight.ui.screens.HostAppSummary
import com.limelight.ui.screens.HostLibraryScreen
import com.limelight.ui.screens.PairedHostSummary
import com.limelight.ui.screens.RemoteDesktopScreen
import com.limelight.ui.screens.SettingsScreen
import com.limelight.ui.screens.StreamingScreen
import com.limelight.ui.theme.LunarAccessibilityConfig
import com.limelight.ui.theme.LunarAppearance
import com.limelight.ui.theme.MoonlightLunarTheme

@Composable
fun MoonlightRootApp(
    hosts: List<PairedHostSummary>,
    apps: List<HostAppSummary>,
    activeHostName: String,
    onAddHostManually: () -> Unit,
    onSelectHost: (PairedHostSummary, onReadyForLibrary: () -> Unit) -> Unit,
    onLaunchApp: (HostAppSummary) -> Unit,
    onLaunchModeSession: (OperatingMode) -> Unit,
    onWakeHost: (String) -> Unit,
    onQuitRunningApp: (String) -> Unit,
    onUnpairHost: (String) -> Unit,
    onRemoveHost: (String) -> Unit,
    onEditEndpoints: (String) -> Unit = {},
    onTestNetwork: () -> Unit,
    onLandscapeModeChanged: (Boolean) -> Unit,
) {
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: "home"

    LaunchedEffect(currentRoute) {
        val landscape = currentRoute in setOf("controller_only", "streaming", "remote_desktop", "studio")
        onLandscapeModeChanged(landscape)
    }

    val ctx = androidx.compose.ui.platform.LocalContext.current
    var appearance by remember { mutableStateOf(LunarAppearance.Dark) }
    var accessibility by remember { mutableStateOf(LunarAccessibilityConfig()) }
    var selectedMode by remember { mutableStateOf(OperatingMode.GameStreaming) }
    var activeProfile by remember {
        val prefs = ctx.getSharedPreferences("moonlight_rust_controller_layouts", android.content.Context.MODE_PRIVATE)
        val savedId = prefs.getString("active_profile_id", null)
        val base = BuiltinProfiles.allPresets().find { it.id == savedId } ?: BuiltinProfiles.xboxStandard()
        val loaded = prefs.getString("layout_v2_${base.id}", null)
            ?.let { runCatching { com.limelight.rust.ControllerProfileJson.fromJson(it) }.getOrNull() }
            ?.takeIf { it.components.isNotEmpty() }
            ?: base
        mutableStateOf(loaded)
    }
    var materialPreset by remember { mutableStateOf(ControllerMaterialPreset.FrostedGlass) }
    var controllerOpacity by remember { mutableFloatStateOf(0.85f) }
    val displayHostName = hosts.firstOrNull()?.name ?: activeHostName

    MoonlightLunarTheme(appearance = appearance, accessibility = accessibility) {
        NavHost(navController = navController, startDestination = "home") {
            composable("home") {
                HomeScreen(
                    hosts = hosts,
                    recentApps = apps,
                    selectedMode = selectedMode,
                    onSelectMode = { selectedMode = it },
                    onAddHost = onAddHostManually,
                    onOpenHost = { host ->
                        onSelectHost(host) {
                            navController.navigate("library")
                        }
                    },
                    onLaunchApp = onLaunchApp,
                    onLaunchMode = { mode ->
                        onLaunchModeSession(mode)
                    },
                    onWakeHost = onWakeHost,
                    onQuitRunningApp = onQuitRunningApp,
                    onUnpairHost = onUnpairHost,
                    onRemoveHost = onRemoveHost,
                    onEditEndpoints = onEditEndpoints,
                    onTestNetwork = onTestNetwork,
                    onOpenStudio = { navController.navigate("studio") },
                    onOpenSettings = { navController.navigate("settings") },
                )
            }
            composable("library") {
                val activeHostId = hosts.firstOrNull { it.name == activeHostName }?.id
                HostLibraryScreen(
                    hostName = activeHostName,
                    apps = apps,
                    onLaunchApp = onLaunchApp,
                    onQuitRunningApp = { if (activeHostId != null) onQuitRunningApp(activeHostId) },
                    onBack = { navController.popBackStack() },
                )
            }
            // `streaming`, `controller_only`, and `remote_desktop` Compose routes are kept only
            // for future wiring; real sessions run inside `StreamingActivity`. Previously they
            // silently dropped every touch via empty `{}` lambdas.
            composable("streaming") {
                StreamingScreen(
                    hostName = displayHostName,
                    profile = activeProfile,
                    material = materialPreset,
                    opacity = controllerOpacity,
                    onTouchEvent = {
                        android.util.Log.w("MoonlightRust", "Preview StreamingScreen has no active session; launch from Home")
                    },
                    onOpenStudio = { navController.navigate("studio") },
                    onExit = { navController.popBackStack() },
                )
            }
            composable("controller_only") {
                ControllerOnlyScreen(
                    hostName = displayHostName,
                    profile = activeProfile,
                    material = materialPreset,
                    opacity = controllerOpacity,
                    onTouchEvent = {
                        android.util.Log.w("MoonlightRust", "Controller-Only preview has no companion transport")
                    },
                    onExit = { navController.popBackStack() },
                )
            }
            composable("remote_desktop") {
                RemoteDesktopScreen(
                    hostName = displayHostName,
                    onRelativeMove = { _, _ ->
                        android.util.Log.w("MoonlightRust", "Preview RemoteDesktopScreen has no active session")
                    },
                    onMouseButton = { _, _ -> },
                    onScroll = {},
                    onInvokeKeyboard = {},
                    onExit = { navController.popBackStack() },
                )
            }
            composable("studio") {
                ControllerStudioScreen(
                    initialProfile = activeProfile,
                    initialMaterial = materialPreset,
                    initialOpacity = controllerOpacity,
                    onApplyProfile = { p, m, o ->
                        activeProfile = p
                        materialPreset = m
                        controllerOpacity = o
                        // Persist using the same schema v2 key LiveStreamControllerOverlay loads.
                        ctx.getSharedPreferences("moonlight_rust_controller_layouts", android.content.Context.MODE_PRIVATE)
                            .edit()
                            .putString("layout_v2_${p.id}", com.limelight.rust.ControllerProfileJson.toRustJson(p))
                            .putString("active_profile_id", p.id)
                            .apply()
                    },
                    onBack = { navController.popBackStack() },
                )
            }
            composable("settings") {
                SettingsScreen(
                    appearance = appearance,
                    onAppearanceChange = { appearance = it },
                    accessibility = accessibility,
                    onAccessibilityChange = { accessibility = it },
                    onTestNetwork = onTestNetwork,
                    onBack = { navController.popBackStack() },
                )
            }
        }
    }
}
