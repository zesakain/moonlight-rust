package com.limelight.ui

import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.limelight.nvstream.NvConnectionListener
import com.limelight.nvstream.av.audio.AudioRenderer
import com.limelight.nvstream.av.video.VideoDecoderRenderer
import com.limelight.nvstream.jni.MoonBridge
import com.limelight.platform.AudioMuteState
import com.limelight.platform.AudioTrackSink
import com.limelight.platform.CoalescingInputSink
import com.limelight.platform.ControllerPowerGuard
import com.limelight.platform.KeyEventTranslator
import com.limelight.platform.StreamDiagnostics
import com.limelight.platform.StreamDiagnostics.Counter
import com.limelight.platform.StreamTouchpadController
import com.limelight.platform.InputProtocolConstants
import com.limelight.platform.MediaCodecVideoSink
import com.limelight.platform.NativeMoonBridgeInputSink
import com.limelight.platform.SettingsRepository
import com.limelight.rust.RustBridge
import com.limelight.ui.controller.LiveInputDispatcher
import com.limelight.ui.controller.LiveStreamOverlayHost
import com.limelight.ui.host.HostRepository
import com.limelight.ui.host.NvHttpClient
import java.io.File
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin live streaming Activity replacing legacy Java `Game.java`.
 *
 * Orchestrates:
 * - Rust mTLS `/launch` & `/resume` (with `NvHttpClient` fallback for existing identity)
 * - Native `MoonBridge` connection & RTP callbacks
 * - Thin Kotlin `MediaCodecVideoSink` (hardware video) & `AudioTrackSink` (low-latency audio)
 * - Rust-backed `LiveStreamOverlayHost` (Xbox, Nintendo Switch, Custom, Remote Desktop, Controller-Only)
 */
class StreamingActivity : ComponentActivity(), SurfaceHolder.Callback {
    private lateinit var rootContainer: FrameLayout
    private lateinit var surfaceView: StreamSurfaceView
    private var inputDispatcher: LiveInputDispatcher? = null

    private var videoSink: MediaCodecVideoSink? = null
    private var audioSink: AudioTrackSink? = null
    private var controllerPowerGuard: ControllerPowerGuard? = null
    private var recoveryPowerGuard: ControllerPowerGuard? = null
    private var controllerOnlySink: CoalescingInputSink? = null
    private var controllerOnlyWatchdog: Runnable? = null
    private var recoveryMonitor: Runnable? = null
    @Volatile
    private var activeSurface: Surface? = null
    private val streamStarted = AtomicBoolean(false)
    private val streamStopped = AtomicBoolean(false)
    private val reconnecting = AtomicBoolean(false)
    private val pendingResyncIdr = AtomicBoolean(false)
    private val recoveryLock = Any()
    private val recoveryState = IntArray(4)
    private val congestionHandler = Handler(Looper.getMainLooper())
    private var congestionMonitor: Runnable? = null
    @Volatile
    private var connected = false
    @Volatile
    private var lowBw1080pUnstable = false
    @Volatile
    private var survivalModeActive = false
    @Volatile
    private var survivalRenderIntervalMs = 0L
    // Session-scoped emergency overrides (in-memory only; never leaked to new sessions).
    @Volatile
    private var sessionEmergencyBitrateKbps: Int = 0
    @Volatile
    private var sessionEmergencyFps: Int = 0
    @Volatile
    private var audioResyncUntilMs = 0L
    private var activeStreamWidth: Int = 0
    private var activeStreamHeight: Int = 0
    private var activeStreamBitrateKbps: Int = 0

    private var hostAddress: String = ""
    private var localHostAddress: String? = null
    private var externalHostAddress: String? = null
    private var httpPort: Int = 47989
    private var httpsPort: Int = 47984
    private var appId: Int = 0
    private var appName: String = "Desktop"
    private var operatingMode: String = LiveStreamOverlayHost.MODE_GAME_STREAMING

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveFullscreen()

        hostAddress = intent.getStringExtra("Host") ?: ""
        localHostAddress = intent.getStringExtra("LocalAddress")?.trim()?.ifBlank { null }
        externalHostAddress = intent.getStringExtra("ExternalAddress")?.trim()?.ifBlank { null }
        httpPort = intent.getIntExtra("Port", 47989)
        httpsPort = intent.getIntExtra("HttpsPort", 47984)
        appId = intent.getIntExtra("AppId", 0)
        appName = intent.getStringExtra("AppName") ?: "Desktop"
        operatingMode = intent.getStringExtra(LiveStreamOverlayHost.EXTRA_OPERATING_MODE)
            ?: LiveStreamOverlayHost.MODE_GAME_STREAMING

        if (hostAddress.isBlank()) {
            Toast.makeText(this, "Missing host address", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val isControllerOnlyMode = operatingMode == LiveStreamOverlayHost.MODE_CONTROLLER_ONLY
        if (isControllerOnlyMode) {
            controllerPowerGuard = ControllerPowerGuard(this).also { it.acquire() }
            controllerOnlySink = CoalescingInputSink(NativeMoonBridgeInputSink)
        }
        val activeSink: com.limelight.platform.StreamInputSink =
            controllerOnlySink ?: NativeMoonBridgeInputSink
        val sinkSupplier = { if (connected) activeSink else null }
        val touchpadController = StreamTouchpadController(sinkSupplier)

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        surfaceView = StreamSurfaceView(
            context = this,
            onKeyFromIme = { ev -> dispatchKeyEvent(ev) },
            onTextFromIme = { text -> sendCommittedText(text) },
            touchpadController = touchpadController,
        ).apply {
            holder.addCallback(this@StreamingActivity)
        }
        rootContainer.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        setContentView(rootContainer)

        inputDispatcher = LiveStreamOverlayHost.attachSink(
            activity = this,
            rootContainer = rootContainer,
            operatingMode = operatingMode,
            sinkSupplier = sinkSupplier,
            touchpadController = touchpadController,
            onToggleKeyboard = { toggleSoftwareKeyboard() },
            onDisconnect = {
                stopStream()
                finish()
            },
        )
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        activeSurface = holder.surface
        if (streamStarted.compareAndSet(false, true)) {
            startStreamAsync(holder.surface)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Surface dimensions managed by SurfaceView
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        activeSurface = null
        stopStream()
        if (!isFinishing) {
            finish()
        }
    }

    override fun onPause() {
        super.onPause()
        inputDispatcher?.releaseAll()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopStream()
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (connected && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
            val vk = KeyEventTranslator.toWindowsVk(event.keyCode)
            if (vk != 0) {
                val action = if (event.action == KeyEvent.ACTION_DOWN) {
                    InputProtocolConstants.KEY_DOWN
                } else {
                    InputProtocolConstants.KEY_UP
                }
                NativeMoonBridgeInputSink.sendKeyboardInput(
                    (0x8000 or vk).toShort(),
                    action,
                    KeyEventTranslator.modifierByte(event.metaState),
                    0,
                )
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.unicodeChar != 0) {
                NativeMoonBridgeInputSink.sendUtf8Text(event.unicodeChar.toChar().toString())
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun startStreamAsync(surface: Surface) {
        val isControllerOnly = operatingMode == LiveStreamOverlayHost.MODE_CONTROLLER_ONLY
        StreamDiagnostics.reset()
        StreamDiagnostics.transition("STARTING", "$appName @ $hostAddress mode=$operatingMode")
        val settingsRepo = SettingsRepository(this)
        val settings = settingsRepo.readStreamConfig()
        val bandwidthKey = "$hostAddress:$httpPort:$httpsPort"
        val learnedBitrate = if (isControllerOnly) 500 else settingsRepo.learnedBitrate(bandwidthKey, settings)
        // User configuration is always the source of truth on a fresh session.
        // Emergency survival/FPS overrides are strictly in-memory for the current session only.
        val reqWidth = if (isControllerOnly) 640 else settings.width
        val reqHeight = if (isControllerOnly) 360 else settings.height
        val isExact720p = !isControllerOnly && reqWidth == 1280 && reqHeight == 720
        val isExact1080p = !isControllerOnly && reqWidth == 1920 && reqHeight == 1080
        val emergencyRate = sessionEmergencyBitrateKbps
        // Survival Mode (<200 Kbps) ONLY activates on exact 720p when manually toggled ON
        // or when the CURRENT session already collapsed <=250 kbps and is reconnecting.
        val isSurvivalMode = isExact720p && (settings.survivalMode || (emergencyRate in 80..250))
        val reqBitrate = when {
            isControllerOnly -> 500
            isSurvivalMode -> if (emergencyRate in 80..250) emergencyRate else 150
            emergencyRate in 500..settings.bitrateKbps -> emergencyRate
            else -> learnedBitrate.coerceIn(500, settings.bitrateKbps)
        }
        // Dedicated <5 Mbps hacks ONLY apply to exact 1080p or exact 720p.
        val isSub5mHack = !isControllerOnly && !isSurvivalMode &&
            (isExact1080p || isExact720p) && reqBitrate in 251..4_999
        val reqFps = when {
            isControllerOnly -> 30
            isSurvivalMode -> 15
            sessionEmergencyFps in 30 until settings.fps && isExact1080p && reqBitrate < 10_000 -> sessionEmergencyFps
            else -> settings.fps
        }
        activeStreamWidth = reqWidth
        activeStreamHeight = reqHeight
        activeStreamBitrateKbps = reqBitrate
        lowBw1080pUnstable = false
        survivalModeActive = isSurvivalMode
        StreamDiagnostics.survivalActive = isSurvivalMode
        survivalRenderIntervalMs = if (isSurvivalMode) {
            val targetFps = when {
                reqBitrate <= 100 -> 5L
                reqBitrate <= 150 -> 10L
                else -> 15L
            }
            1_000L / targetFps
        } else {
            0L
        }
        if (isSurvivalMode) {
            Log.i(TAG, "720p Survival Mode ACTIVE: ${reqWidth}x${reqHeight}@${reqFps} (${reqBitrate}kbps, renderEvery=${survivalRenderIntervalMs}ms, audio paused)")
        } else if (isSub5mHack) {
            Log.i(TAG, "Sub-5Mbps optimization ACTIVE for ${reqWidth}x${reqHeight}@${reqFps} (${reqBitrate}kbps)")
        }
        val reqPlayAudioOnHost = if (isControllerOnly || isSurvivalMode) true else settings.playAudioOnHost

        AudioMuteState.clientAudioMuted = reqPlayAudioOnHost
        Log.i(
            TAG,
            "Stream config: mode=$operatingMode ${reqWidth}x${reqHeight}@${reqFps} (${reqBitrate}kbps), " +
                "playAudioOnHost=$reqPlayAudioOnHost (clientAudioMuted=${AudioMuteState.clientAudioMuted})",
        )

        Thread {
            try {
                val rng = SecureRandom()
                val riAesKey = ByteArray(16).also { rng.nextBytes(it) }
                val riAesIv = ByteArray(16).also { rng.nextBytes(it) }
                val riKeyHex = riAesKey.joinToString("") { "%02x".format(it) }
                val riKeyId = ByteBuffer.wrap(riAesIv, 0, 4).int

                // Dual-endpoint fast probe (400ms LAN -> automatic Tailscale fallback).
                // Also runs automatically on every auto-reconnect when switching Wi-Fi <-> cellular.
                if (!localHostAddress.isNullOrBlank() || !externalHostAddress.isNullOrBlank()) {
                    val resolved = HostRepository.resolveBestEndpoint(
                        localAddress = localHostAddress,
                        externalAddress = externalHostAddress,
                        fallbackAddress = hostAddress,
                        httpPort = httpPort,
                        timeoutMs = 400,
                    )
                    if (resolved.isNotBlank() && resolved != hostAddress) {
                        Log.i(TAG, "Dual-endpoint switched active host: $hostAddress -> $resolved")
                        hostAddress = resolved
                    }
                }
                val identity = com.limelight.ui.host.ClientIdentity(this).apply { ensureLoaded() }
                val uniqueId = intent.getStringExtra("UniqueId") ?: "0123456789ABCDEF"
                val httpClient = NvHttpClient(
                    address = hostAddress,
                    httpPort = httpPort,
                    httpsPort = httpsPort,
                    uniqueId = uniqueId,
                    identity = identity,
                )

                val serverInfoXml = httpClient.getServerInfoRaw(preferHttps = true)
                val appVersion = NvHttpClient.extractTag(serverInfoXml, "appversion") ?: "7.1.431.-1"
                val gfeVersion = NvHttpClient.extractTag(serverInfoXml, "GfeVersion") ?: "3.23.0.74"
                val serverCodecModeSupport = NvHttpClient.extractTag(serverInfoXml, "ServerCodecModeSupport")
                    ?.toIntOrNull()
                    ?.takeIf { it != 0 }
                    ?: 262145
                val currentGame = NvHttpClient.extractTag(serverInfoXml, "currentgame")?.toIntOrNull() ?: 0
                val action = if (currentGame != 0 && currentGame == appId) "resume" else "launch"

                Log.i(TAG, "Launching $appName (id=$appId, action=$action, codecSupport=$serverCodecModeSupport) on $hostAddress")

                val launchXml = httpClient.launchOrResumeApp(
                    action = action,
                    appId = appId,
                    width = reqWidth,
                    height = reqHeight,
                    fps = reqFps,
                    riKeyHex = riKeyHex,
                    riKeyId = riKeyId,
                    playAudioOnHost = reqPlayAudioOnHost,
                    gamepadMask = if (operatingMode == LiveStreamOverlayHost.MODE_REMOTE_DESKTOP) 0 else 1,
                )
                val rtspUrl = NvHttpClient.extractTag(launchXml, "sessionUrl0")
                    ?: "rtsp://$hostAddress:48010"

                val videoRenderer = if (isControllerOnly) createNoOpVideoRenderer() else createVideoRenderer(surface)
                val audioRenderer = if (isControllerOnly) createNoOpAudioRenderer() else createAudioRenderer()
                val listener = createConnectionListener {
                    if (isControllerOnly) {
                        startControllerOnlyWatchdog()
                    } else {
                        startRecoveryMonitor()
                        if (settings.adaptiveBitrate) {
                            startCongestionMonitor(settingsRepo, bandwidthKey, settings, reqBitrate)
                        }
                    }
                }

                // MoonBridge owns process-wide native state. Serialize start/stop
                // across activities so a late teardown cannot destroy a new stream.
                synchronized(nativeLifecycleLock) {
                if (streamStopped.get() || !surface.isValid) return@Thread
                check(nativeOwner == null) { "Previous streaming session is still closing" }
                nativeOwner = this@StreamingActivity
                MoonBridge.setupBridge(videoRenderer, audioRenderer, listener)

                val videoFormats = when {
                    isControllerOnly -> MoonBridge.VIDEO_FORMAT_H264
                    settings.videoCodec == "neverh265" -> MoonBridge.VIDEO_FORMAT_H264
                    settings.videoCodec == "forceh265" ->
                        if (settings.enableHdr) {
                            MoonBridge.VIDEO_FORMAT_H265 or MoonBridge.VIDEO_FORMAT_H265_MAIN10
                        } else {
                            MoonBridge.VIDEO_FORMAT_H265
                        }
                    settings.videoCodec == "forceav1" ->
                        if (settings.enableHdr) {
                            MoonBridge.VIDEO_FORMAT_AV1_MAIN8 or MoonBridge.VIDEO_FORMAT_AV1_MAIN10
                        } else {
                            MoonBridge.VIDEO_FORMAT_AV1_MAIN8
                        }
                    else -> {
                        var base = MoonBridge.VIDEO_FORMAT_H264 or MoonBridge.VIDEO_FORMAT_H265
                        if (settings.enableHdr) base = base or MoonBridge.VIDEO_FORMAT_H265_MAIN10
                        // 1080p <10 Mbps: prioritize AV1 (if HW decoder exists) > HEVC > H.264.
                        // High-bandwidth (>=10 Mbps) LAN auto negotiation stays unchanged.
                        val wantAv1Priority = isSurvivalMode ||
                            (isExact1080p && reqBitrate < 10_000) ||
                            (isExact720p && reqBitrate < 5_000)
                        if (wantAv1Priority && hasHardwareDecoder(MediaFormat.MIMETYPE_VIDEO_AV1)) {
                            base = base or MoonBridge.VIDEO_FORMAT_AV1_MAIN8
                            if (settings.enableHdr && !isSurvivalMode) base = base or MoonBridge.VIDEO_FORMAT_AV1_MAIN10
                            Log.i(TAG, "Low-BW ${reqWidth}x${reqHeight} (${reqBitrate}kbps): advertising HW AV1 > HEVC > H.264 priority")
                        }
                        base
                    }
                }

                val colorSpace = if (!isControllerOnly && settings.enableHdr) {
                    MoonBridge.COLORSPACE_REC_2020
                } else {
                    MoonBridge.COLORSPACE_REC_709
                }
                val colorRange = if (!isControllerOnly && settings.enableHdr) {
                    MoonBridge.COLOR_RANGE_FULL
                } else {
                    MoonBridge.COLOR_RANGE_LIMITED
                }

                StreamDiagnostics.recordVideoConfig(
                    width = reqWidth,
                    height = reqHeight,
                    targetFps = reqFps,
                    bitrateKbps = reqBitrate,
                    codec = if (isControllerOnly) "NO-DECODE" else settings.videoCodec.uppercase(),
                    hdr = !isControllerOnly && settings.enableHdr,
                    configuredCapKbps = if (isControllerOnly) reqBitrate else settings.bitrateKbps,
                )

                // STREAM_CFG_AUTO (2) lets moonlight-common-c auto-detect WAN/Tailscale vs LAN
                // and optimize FEC/pacing; 1024-byte packets prevent IP fragmentation on VPN/Tailscale.
                // The new decoder has not been validated for reference-frame
                // invalidation or intra-refresh. Do not advertise unsupported
                // recovery capabilities that can leave the reference chain broken.
                // 1392B UDP packets on RFC1918 LAN reduce pps by 36% at >30 Mbps; keep 1024B on Tailscale/WAN.
                val isLan = isLanAddress(hostAddress)
                val packetSize = try {
                    RustBridge.nativeRecommendedPacketSize(
                        reqWidth, reqHeight, reqBitrate, isLan, isSurvivalMode,
                    )
                } catch (_: UnsatisfiedLinkError) {
                    when {
                        isSurvivalMode -> 512
                        isLan -> 1392
                        isSub5mHack -> 768
                        else -> 1024
                    }
                }
                Log.i(TAG, "Transport packetSize=$packetSize for host=$hostAddress (bitrate=${reqBitrate}kbps)")

                val videoCapabilities = 0

                if (streamStopped.get()) return@Thread

                val err = MoonBridge.startConnection(
                    hostAddress,
                    appVersion,
                    gfeVersion,
                    rtspUrl,
                    serverCodecModeSupport,
                    reqWidth,
                    reqHeight,
                    reqFps,
                    reqBitrate,
                    packetSize,
                    2, // STREAM_CFG_AUTO
                    MoonBridge.AUDIO_CONFIGURATION_STEREO.toInt(),
                    videoFormats,
                    reqFps * 100,
                    riAesKey,
                    riAesIv,
                    videoCapabilities,
                    colorSpace,
                    colorRange,
                )
                if (err != 0 && !streamStopped.get()) {
                    if (!attemptAutoReconnect(err, "startConnection err=$err")) {
                        runOnUiThread {
                            if (!streamStopped.get() && !isFinishing) {
                                Toast.makeText(this, "Stream connection failed (err=$err)", Toast.LENGTH_LONG).show()
                                finish()
                            }
                        }
                    }
                }
                }
            } catch (e: Exception) {
                Log.e(TAG, "StreamingActivity start failed", e)
                runOnUiThread {
                    if (!streamStopped.get()) {
                        Toast.makeText(this, "Stream error: ${e.message}", Toast.LENGTH_LONG).show()
                        finish()
                    }
                }
            }
        }.start()
    }

    private fun createVideoRenderer(surface: Surface): VideoDecoderRenderer {
        return object : VideoDecoderRenderer() {
            private var queueLimit = 0
            private var decoderFps = 0
            private var overloadedSince = 0L
            private var lastRefresh = 0L

            override fun setup(format: Int, width: Int, height: Int, redrawRate: Int): Int {
                decoderFps = redrawRate
                overloadedSince = 0
                lastRefresh = 0
                // Rust owns the queue budget. Older native libraries retain common-c's
                // built-in overflow recovery instead of crashing on a missing symbol.
                queueLimit = try {
                    RustBridge.nativeVideoQueueLimit(redrawRate)
                } catch (_: UnsatisfiedLinkError) {
                    Log.w(TAG, "Rust latency policy unavailable; using native queue overflow recovery")
                    0
                }
                val (mime, codecLabel) = when {
                    (format and MoonBridge.VIDEO_FORMAT_H265_MAIN10) != 0 -> MediaFormat.MIMETYPE_VIDEO_HEVC to "HEVC 10-bit"
                    (format and MoonBridge.VIDEO_FORMAT_MASK_H265) != 0 -> MediaFormat.MIMETYPE_VIDEO_HEVC to "HEVC"
                    (format and MoonBridge.VIDEO_FORMAT_AV1_MAIN10) != 0 -> MediaFormat.MIMETYPE_VIDEO_AV1 to "AV1 10-bit"
                    (format and MoonBridge.VIDEO_FORMAT_MASK_AV1) != 0 -> MediaFormat.MIMETYPE_VIDEO_AV1 to "AV1"
                    else -> MediaFormat.MIMETYPE_VIDEO_AVC to "H.264"
                }
                StreamDiagnostics.recordVideoConfig(
                    width = width,
                    height = height,
                    targetFps = redrawRate,
                    bitrateKbps = StreamDiagnostics.videoBitrateKbps,
                    codec = codecLabel,
                    hdr = (format and (MoonBridge.VIDEO_FORMAT_H265_MAIN10 or MoonBridge.VIDEO_FORMAT_AV1_MAIN10)) != 0,
                )
                return try {
                    videoSink = MediaCodecVideoSink(mime, width, height, surface, redrawRate) { reason ->
                        runOnUiThread {
                            if (!streamStopped.get()) {
                                Log.e(TAG, reason)
                                Toast.makeText(this@StreamingActivity, reason, Toast.LENGTH_LONG).show()
                                stopStream()
                                finish()
                            }
                        }
                    }.also {
                        it.survivalRenderIntervalMs = survivalRenderIntervalMs
                        it.start()
                    }
                    0
                } catch (e: Exception) {
                    Log.e(TAG, "MediaCodecVideoSink setup failed", e)
                    -1
                }
            }

            override fun start() {}

            override fun stop() {
                videoSink?.stop()
                videoSink = null
            }

            override fun submitDecodeUnit(
                decodeUnitData: ByteArray,
                decodeUnitLength: Int,
                decodeUnitType: Int,
                frameNumber: Int,
                frameType: Int,
                frameHostProcessingLatency: Char,
                receiveTimeUs: Long,
                enqueueTimeUs: Long,
            ): Int {
                val isCodecConfig = decodeUnitType != 0
                val isKey = !isCodecConfig && frameType == MoonBridge.FRAME_TYPE_IDR
                // A large native decode queue means we are playing old frames. Drop the
                // dependent compressed frames through common-c's IDR recovery path rather
                // than skipping arbitrary P-frames and corrupting the reference chain.
                val now = android.os.SystemClock.elapsedRealtime()
                if (!isCodecConfig && pendingResyncIdr.compareAndSet(true, false)) {
                    val sinceLastIdr = if (lastRefresh == 0L) Long.MAX_VALUE else now - lastRefresh
                    val canRequestIdr = try {
                        RustBridge.nativeIdrCooldownReadyForStream(
                            sinceLastIdr, true, activeStreamWidth, activeStreamHeight, activeStreamBitrateKbps,
                        )
                    } catch (_: UnsatisfiedLinkError) {
                        sinceLastIdr >= 2_500L
                    }
                    videoSink?.flushForKeyframe()
                    if (canRequestIdr) {
                        lastRefresh = now
                        overloadedSince = 0
                        StreamDiagnostics.idrRequests++
                        return MoonBridge.DR_NEED_IDR
                    }
                }
                val survival = survivalModeActive
                val lowBwUnstable = !survival && lowBw1080pUnstable
                val effectiveQueueLimit = when {
                    survival -> 2
                    lowBwUnstable -> try {
                        RustBridge.nativeVideoQueueLimitForStream(
                            decoderFps, activeStreamWidth, activeStreamHeight, activeStreamBitrateKbps, true,
                        )
                    } catch (_: UnsatisfiedLinkError) {
                        queueLimit
                    }
                    else -> queueLimit
                }
                if (!isCodecConfig && !isKey && effectiveQueueLimit > 0) {
                    val pending = MoonBridge.getPendingVideoFrames()
                    if (pending > effectiveQueueLimit) {
                        if (overloadedSince == 0L) overloadedSince = now
                        val sinceRefresh = if (lastRefresh == 0L) Long.MAX_VALUE else now - lastRefresh
                        val recover = try {
                            when {
                                survival -> (now - overloadedSince) >= 150L && sinceRefresh >= 6_000L
                                lowBwUnstable -> RustBridge.nativeVideoQueueRecoveryDueForStream(
                                    decoderFps, pending, now - overloadedSince, sinceRefresh,
                                    activeStreamWidth, activeStreamHeight, activeStreamBitrateKbps, true,
                                )
                                else -> RustBridge.nativeVideoQueueRecoveryDue(
                                    decoderFps, pending, now - overloadedSince, sinceRefresh,
                                )
                            }
                        } catch (_: UnsatisfiedLinkError) {
                            queueLimit = 0
                            false
                        }
                        if (recover) {
                            lastRefresh = now
                            overloadedSince = 0
                            // Purge stale internal decoder buffers before resyncing on the next IDR.
                            videoSink?.flushForKeyframe()
                            StreamDiagnostics.inc(Counter.VIDEO_QUEUE_RECOVERIES)
                            StreamDiagnostics.idrRequests++
                            return MoonBridge.DR_NEED_IDR
                        }
                    } else {
                        overloadedSince = 0
                    }
                } else if (isKey) {
                    overloadedSince = 0
                }
                val t0 = android.os.SystemClock.elapsedRealtimeNanos()
                val ok = videoSink?.submitAccessUnit(decodeUnitData, decodeUnitLength, receiveTimeUs, isKey, isCodecConfig) ?: true
                if (!ok) {
                    val sinceLastIdr = if (lastRefresh == 0L) Long.MAX_VALUE else now - lastRefresh
                    val canRequestIdr = try {
                        when {
                            survival -> sinceLastIdr >= 6_000L
                            lowBwUnstable -> RustBridge.nativeIdrCooldownReadyForStream(
                                sinceLastIdr, true, activeStreamWidth, activeStreamHeight, activeStreamBitrateKbps,
                            )
                            else -> RustBridge.nativeIdrCooldownReady(sinceLastIdr, StreamDiagnostics.connectionPoor)
                        }
                    } catch (_: UnsatisfiedLinkError) {
                        sinceLastIdr >= if (survival) 6_000L else if (lowBwUnstable) 3_000L else if (StreamDiagnostics.connectionPoor) 2_500L else 1_000L
                    }
                    if (canRequestIdr) {
                        lastRefresh = now
                        overloadedSince = 0
                        StreamDiagnostics.idrRequests++
                        return MoonBridge.DR_NEED_IDR
                    }
                    return MoonBridge.DR_OK
                }
                if (!isCodecConfig) {
                    val elapsedMs = (android.os.SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f
                    StreamDiagnostics.recordVideoSubmission(elapsedMs)
                }
                return MoonBridge.DR_OK
            }

            override fun cleanup() {
                videoSink?.stop()
                videoSink = null
            }

            override fun getCapabilities(): Int = 0
            override fun setHdrMode(enabled: Boolean, hdrMetadata: ByteArray?) {
                StreamDiagnostics.hdrActive = enabled
            }
        }
    }

    private fun createAudioRenderer(): AudioRenderer {
        return object : AudioRenderer {
            override fun setup(
                audioConfiguration: MoonBridge.AudioConfiguration,
                sampleRate: Int,
                samplesPerFrame: Int,
            ): Int {
                return try {
                    StreamDiagnostics.inc(Counter.AUDIO_SETUP_CALLS)
                    audioSink = AudioTrackSink(
                        sampleRateHz = sampleRate,
                        channelCount = audioConfiguration.channelCount,
                        samplesPerFrame = samplesPerFrame,
                        context = applicationContext,
                    ).also { it.start() }
                    0
                } catch (e: Exception) {
                    StreamDiagnostics.inc(Counter.AUDIO_SETUP_FAILURES)
                    Log.e(TAG, "AudioTrackSink setup failed (rate=$sampleRate ch=${audioConfiguration.channelCount} spf=$samplesPerFrame)", e)
                    -1
                }
            }

            override fun start() {}

            override fun stop() {
                audioSink?.stop()
                audioSink = null
            }

            override fun playDecodedAudio(audioData: ShortArray) {
                // Degraded/recovery-only guard: drop stale queued audio (>160ms) after a spike/blackout
                // so audio stays synced without drift. Zero overhead on healthy LAN.
                val drainingAfterSpike = audioResyncUntilMs != 0L &&
                    android.os.SystemClock.elapsedRealtime() < audioResyncUntilMs
                if ((StreamDiagnostics.connectionPoor || drainingAfterSpike) &&
                    MoonBridge.getPendingAudioDuration() > 160
                ) {
                    StreamDiagnostics.inc(Counter.AUDIO_SAMPLES_DISCARDED, audioData.size.toLong())
                    return
                }
                audioSink?.writePcm(audioData)
            }

            override fun cleanup() {
                audioSink?.stop()
                audioSink = null
            }
        }
    }

    /** Drops video decode units on the client without allocating MediaCodec (Sunshine Controller-Only). */
    private fun createNoOpVideoRenderer(): VideoDecoderRenderer {
        return object : VideoDecoderRenderer() {
            override fun setup(format: Int, width: Int, height: Int, redrawRate: Int): Int {
                Log.i(TAG, "Controller-Only: video decoder disabled (client drops frames, 0 MediaCodec)")
                return 0
            }
            override fun start() {}
            override fun stop() {}
            override fun submitDecodeUnit(
                decodeUnitData: ByteArray,
                decodeUnitLength: Int,
                decodeUnitType: Int,
                frameNumber: Int,
                frameType: Int,
                frameHostProcessingLatency: Char,
                receiveTimeUs: Long,
                enqueueTimeUs: Long,
            ): Int = MoonBridge.DR_OK
            override fun cleanup() {}
            override fun getCapabilities(): Int = 0
            override fun setHdrMode(enabled: Boolean, hdrMetadata: ByteArray?) {
                StreamDiagnostics.hdrActive = enabled
            }
        }
    }

    /** Drops decoded audio on the client without allocating AudioTrack (audio stays on PC speakers). */
    private fun createNoOpAudioRenderer(): AudioRenderer {
        return object : AudioRenderer {
            override fun setup(
                audioConfiguration: MoonBridge.AudioConfiguration,
                sampleRate: Int,
                samplesPerFrame: Int,
            ): Int {
                StreamDiagnostics.audioTrackInfo = "disabled (controller-only)"
                Log.i(TAG, "Controller-Only: AudioTrack disabled (audio stays on PC)")
                return 0
            }
            override fun start() {}
            override fun stop() {}
            override fun playDecodedAudio(audioData: ShortArray) {}
            override fun cleanup() {}
        }
    }

    private fun createConnectionListener(onConnected: () -> Unit): NvConnectionListener {
        return object : NvConnectionListener {
            override fun stageStarting(stage: String) {
                StreamDiagnostics.transition("STAGE_START", stage)
            }

            override fun stageComplete(stage: String) {
                StreamDiagnostics.transition("STAGE_DONE", stage)
            }

            override fun stageFailed(stage: String, portFlags: Int, errorCode: Int) {
                StreamDiagnostics.transition("STAGE_FAIL", "$stage err=$errorCode")
                Log.e(TAG, "Stage failed: $stage (err=$errorCode)")
                runOnUiThread {
                    Toast.makeText(this@StreamingActivity, "Failed at $stage (code $errorCode)", Toast.LENGTH_LONG).show()
                }
            }

            override fun connectionStarted() {
                if (streamStopped.get()) {
                    Log.w(TAG, "Ignoring late connectionStarted() after stopStream()")
                    return
                }
                connected = true
                synchronized(recoveryLock) {
                    runCatching { RustBridge.nativeRecoveryOnConnected(recoveryState) }
                }
                StreamDiagnostics.recoveringStatus = ""
                videoSink?.networkRecovering = false
                recoveryPowerGuard?.release()
                StreamDiagnostics.transition("CONNECTED", "mode=$operatingMode")
                if (operatingMode != LiveStreamOverlayHost.MODE_REMOTE_DESKTOP) {
                    announceXboxControllerArrival(attempt = 1)
                }
                Log.i(TAG, "StreamingActivity connected ($appName @ $hostAddress)")
                runOnUiThread {
                    if (connected && !streamStopped.get()) onConnected()
                }
            }

            override fun connectionTerminated(errorCode: Int) {
                connected = false
                if (streamStopped.get()) return
                // Release held inputs immediately so no key/button sticks during reconnect.
                inputDispatcher?.releaseAll()
                StreamDiagnostics.transition("TERMINATED", "err=$errorCode")
                if (attemptAutoReconnect(errorCode, "connectionTerminated err=$errorCode")) {
                    return
                }
                StreamDiagnostics.dumpToLogcat("terminated")
                runOnUiThread {
                    if (!streamStopped.get() && !isFinishing) {
                        Toast.makeText(this@StreamingActivity, "Stream ended (code $errorCode)", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
            }

            override fun connectionStatusUpdate(connectionStatus: Int) {
                val poor = connectionStatus == 1 // CONN_STATUS_POOR
                StreamDiagnostics.connectionPoor = poor
                Log.i(TAG, "Connection quality update: ${if (poor) "POOR (high packet loss / unstable bitrate)" else "OKAY"}")
            }
            override fun displayMessage(message: String) {
                runOnUiThread { Toast.makeText(this@StreamingActivity, message, Toast.LENGTH_SHORT).show() }
            }
            override fun displayTransientMessage(message: String) {
                runOnUiThread { Toast.makeText(this@StreamingActivity, message, Toast.LENGTH_SHORT).show() }
            }
            override fun rumble(controllerNumber: Short, lowFreqMotor: Short, highFreqMotor: Short) {}
            override fun rumbleTriggers(controllerNumber: Short, leftTrigger: Short, rightTrigger: Short) {}
            override fun setHdrMode(enabled: Boolean, hdrMetadata: ByteArray?) {
                StreamDiagnostics.hdrActive = enabled
            }
            override fun setMotionEventState(controllerNumber: Short, motionType: Byte, reportRateHz: Short) {}
            override fun setControllerLED(controllerNumber: Short, r: Byte, g: Byte, b: Byte) {}
        }
    }

    private fun startCongestionMonitor(
        settingsRepo: SettingsRepository,
        bandwidthKey: String,
        settings: SettingsRepository.StreamConfig,
        activeKbps: Int,
    ) {
        congestionMonitor?.let { congestionHandler.removeCallbacks(it) }
        val state = IntArray(4)
        val lowBwHint = IntArray(3)
        val survivalPlan = IntArray(6)
        val monitor = object : Runnable {
            override fun run() {
                if (!connected || streamStopped.get()) return
                val packed = try {
                    MoonBridge.getEstimatedRttInfo()
                } catch (_: Exception) {
                    -1L
                } catch (_: UnsatisfiedLinkError) {
                    -1L
                }
                val rtt = if (packed < 0L) -1 else (packed ushr 32).toInt()
                val jitter = if (packed < 0L) -1 else (packed and 0xFFFFFFFFL).toInt()
                val recommendation = try {
                    RustBridge.nativeObserveCongestion(
                        state, activeKbps, settings.bitrateKbps, rtt, StreamDiagnostics.connectionPoor,
                    )
                } catch (_: UnsatisfiedLinkError) {
                    Log.w(TAG, "Rust congestion observer unavailable")
                    return
                }
                // Single-authority bitrate arbitration per tick (prevents ceiling/active/recommended conflicts).
                val exact1080pLowBw = activeStreamWidth == 1920 && activeStreamHeight == 1080 && activeKbps < 10_000
                val exact720pSub5m = activeStreamWidth == 1280 && activeStreamHeight == 720 && activeKbps in 251..4_999
                val exact720pSurvival = activeStreamWidth == 1280 && activeStreamHeight == 720 &&
                    (survivalModeActive || (activeKbps <= 500 && StreamDiagnostics.connectionPoor))

                if (exact720pSurvival) {
                    val hasSurvival = try {
                        RustBridge.nativeEvaluateSurvivalPlan(
                            survivalPlan, activeKbps, rtt, jitter,
                            StreamDiagnostics.connectionPoor, state[1], state[2], settings.survivalMode,
                        )
                    } catch (_: UnsatisfiedLinkError) {
                        false
                    }
                    if (hasSurvival) {
                        val survBitrate = survivalPlan[0]
                        val survRenderMs = survivalPlan[2].toLong()
                        val pauseAudio = survivalPlan[3] != 0
                        if (survBitrate in 80..settings.bitrateKbps) {
                            // Session-scoped only: never overwrite persistent user profile with <500 kbps.
                            sessionEmergencyBitrateKbps = survBitrate
                            StreamDiagnostics.nextBitrateKbps = survBitrate
                        }
                        if (survivalModeActive) {
                            videoSink?.survivalRenderIntervalMs = survRenderMs
                            if (pauseAudio) AudioMuteState.clientAudioMuted = true
                        }
                    }
                } else {
                    var chosenNext = recommendation
                    if (exact1080pLowBw || exact720pSub5m) {
                        val unstableNow = StreamDiagnostics.connectionPoor || jitter >= 25 || rtt >= 100
                        lowBw1080pUnstable = unstableNow
                        videoSink?.lowBw1080pUnstableMode = unstableNow
                        if (exact1080pLowBw) {
                            val hasHint = try {
                                RustBridge.nativeEvaluate1080pLowBwHint(
                                    lowBwHint, activeStreamWidth, activeStreamHeight, settings.fps,
                                    activeKbps, rtt, jitter, StreamDiagnostics.connectionPoor, state[1], state[2],
                                )
                            } catch (_: UnsatisfiedLinkError) {
                                false
                            }
                            if (hasHint) {
                                val burstBitrate = lowBwHint[0]
                                val targetFps = lowBwHint[1]
                                if (burstBitrate >= 500 && (chosenNext == 0 || burstBitrate < chosenNext)) {
                                    chosenNext = burstBitrate
                                }
                                // Session-scoped FPS step-down only; resets cleanly on new sessions.
                                sessionEmergencyFps = if (targetFps in 30 until settings.fps) targetFps else 0
                            }
                        }
                    }
                    if (chosenNext in 500..settings.bitrateKbps) {
                        settingsRepo.saveLearnedBitrate(bandwidthKey, settings, chosenNext)
                        StreamDiagnostics.nextBitrateKbps = chosenNext
                        Log.i(TAG, "Rust congestion policy: next bitrate ${chosenNext}kbps (active=${activeKbps}kbps cap=${settings.bitrateKbps}kbps)")
                    }
                }
                congestionHandler.postDelayed(this, 3000L)
            }
        }
        congestionMonitor = monitor
        congestionHandler.postDelayed(monitor, 3000L)
    }

    private fun startRecoveryMonitor() {
        recoveryMonitor?.let { congestionHandler.removeCallbacks(it) }
        val monitor = object : Runnable {
            override fun run() {
                if (!connected || streamStopped.get() || reconnecting.get()) return
                val packed = try {
                    MoonBridge.getEstimatedRttInfo()
                } catch (_: Throwable) {
                    -1L
                }
                val rtt = if (packed < 0L) -1 else (packed ushr 32).toInt()
                val jitter = if (packed < 0L) -1 else (packed and 0xFFFFFFFFL).toInt()
                val stallMs = StreamDiagnostics.lastFrameAgeMs()
                val action = synchronized(recoveryLock) {
                    try {
                        RustBridge.nativeRecoveryObserve(
                            recoveryState, 1_500L, rtt, jitter, stallMs, StreamDiagnostics.connectionPoor,
                        )
                    } catch (_: UnsatisfiedLinkError) {
                        0
                    }
                }
                when {
                    action == 1 -> {
                        // Hold session alive during transient spike (grace window).
                        videoSink?.networkRecovering = true
                        StreamDiagnostics.recoveringStatus = "RECOVERING"
                        if (recoveryPowerGuard == null) {
                            recoveryPowerGuard = ControllerPowerGuard(this@StreamingActivity)
                        }
                        recoveryPowerGuard?.acquire()
                    }
                    action == 2 -> {
                        // Network stabilized after spike: clean flush + IDR + audio catchup.
                        videoSink?.networkRecovering = false
                        StreamDiagnostics.recoveringStatus = ""
                        recoveryPowerGuard?.release()
                        pendingResyncIdr.set(true)
                        audioResyncUntilMs = android.os.SystemClock.elapsedRealtime() + 600L
                        Log.i(TAG, "Self-healing resync triggered (rtt=${rtt}ms jitter=${jitter}ms)")
                    }
                    action > 100 -> {
                        val attempt = synchronized(recoveryLock) { recoveryState[2] }
                        scheduleReconnectWorker(action.toLong(), attempt, "blackout >12s")
                        return
                    }
                }
                congestionHandler.postDelayed(this, 1_500L)
            }
        }
        recoveryMonitor = monitor
        congestionHandler.postDelayed(monitor, 1_500L)
    }

    private fun attemptAutoReconnect(errorCode: Int, reason: String): Boolean {
        if (streamStopped.get() || activeSurface?.isValid != true) return false
        val delayMs: Int
        val attempt: Int
        synchronized(recoveryLock) {
            delayMs = try {
                RustBridge.nativeRecoveryOnTerminated(recoveryState, errorCode)
            } catch (_: UnsatisfiedLinkError) {
                0
            }
            attempt = recoveryState[2]
        }
        if (delayMs <= 0) return false
        return scheduleReconnectWorker(delayMs.toLong(), attempt, reason)
    }

    private fun scheduleReconnectWorker(delayMs: Long, attempt: Int, reason: String): Boolean {
        if (!reconnecting.compareAndSet(false, true)) return true
        val surface = activeSurface
        if (streamStopped.get() || surface == null || !surface.isValid) {
            reconnecting.set(false)
            return false
        }
        Log.w(TAG, "Self-healing auto-reconnect $attempt/3 in ${delayMs}ms ($reason)")
        StreamDiagnostics.recoveringStatus = "RECONNECTING ($attempt/3)"
        StreamDiagnostics.transition("RECOVERING", "attempt=$attempt/3 delay=${delayMs}ms ($reason)")
        videoSink?.networkRecovering = true
        if (recoveryPowerGuard == null) {
            recoveryPowerGuard = ControllerPowerGuard(this)
        }
        recoveryPowerGuard?.acquire()

        Thread({
            try {
                // Cleanly tear down only the dead native session without blocking UI or destroying inputDispatcher.
                if (nativeOwner === this@StreamingActivity) {
                    runCatching { MoonBridge.interruptConnection() }
                }
                synchronized(nativeLifecycleLock) {
                    if (nativeOwner === this@StreamingActivity) {
                        runCatching { MoonBridge.stopConnection() }
                        runCatching { MoonBridge.cleanupBridge() }
                        nativeOwner = null
                    }
                }
                videoSink?.stop()
                videoSink = null
                audioSink?.stop()
                audioSink = null

                var waited = 0L
                while (waited < delayMs && !streamStopped.get()) {
                    Thread.sleep(100L)
                    waited += 100L
                }
                val currentSurface = activeSurface
                if (!streamStopped.get() && currentSurface != null && currentSurface.isValid) {
                    reconnecting.set(false)
                    startStreamAsync(currentSurface)
                } else {
                    reconnecting.set(false)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Auto-reconnect worker failed: ${t.message}")
                reconnecting.set(false)
            }
        }, "MoonlightAutoReconnect").start()
        return true
    }

    private fun announceXboxControllerArrival(attempt: Int) {
        if (!connected || streamStopped.get()) return
        val rc = try {
            val res = MoonBridge.sendControllerArrivalEvent(
                0.toByte(),
                1.toShort(),
                MoonBridge.LI_CTYPE_XBOX,
                0x3FFFFF,
                MoonBridge.LI_CCAP_ANALOG_TRIGGERS,
            )
            // Send an initial neutral report so Sunshine hot-plugs ViGEm/uinput slot 0 immediately.
            MoonBridge.sendMultiControllerInput(0, 1, 0, 0, 0, 0, 0, 0, 0)
            res
        } catch (t: Throwable) {
            Log.w(TAG, "Xbox controller arrival failed (attempt $attempt): ${t.message}")
            -1
        }
        Log.i(TAG, "Xbox controller arrival sent (attempt=$attempt rc=$rc)")
        if (rc != 0 && attempt < 4) {
            congestionHandler.postDelayed({ announceXboxControllerArrival(attempt + 1) }, 500L)
        }
    }

    private fun startControllerOnlyWatchdog() {
        controllerOnlyWatchdog?.let { congestionHandler.removeCallbacks(it) }
        val watchdog = object : Runnable {
            override fun run() {
                if (!connected || streamStopped.get()) return
                val packed = try {
                    MoonBridge.getEstimatedRttInfo()
                } catch (_: Throwable) {
                    -1L
                }
                val rttMs = if (packed < 0L) -1 else (packed ushr 32).toInt()
                Log.d(TAG, "Controller-Only keepalive check: connected=$connected rtt=${rttMs}ms")
                congestionHandler.postDelayed(this, 15_000L)
            }
        }
        controllerOnlyWatchdog = watchdog
        congestionHandler.postDelayed(watchdog, 15_000L)
    }

    private fun stopStream() {
        if (!streamStopped.compareAndSet(false, true)) return
        congestionMonitor?.let { congestionHandler.removeCallbacks(it) }
        congestionMonitor = null
        controllerOnlyWatchdog?.let { congestionHandler.removeCallbacks(it) }
        controllerOnlyWatchdog = null
        recoveryMonitor?.let { congestionHandler.removeCallbacks(it) }
        recoveryMonitor = null
        reconnecting.set(false)
        recoveryPowerGuard?.release()
        recoveryPowerGuard = null
        StreamDiagnostics.recoveringStatus = ""
        // Release through the still-connected input sink before shutting down.
        inputDispatcher?.releaseAll()
        connected = false
        controllerOnlySink?.close()
        controllerOnlySink = null
        controllerPowerGuard?.release()
        controllerPowerGuard = null
        StreamDiagnostics.transition("STOPPING")
        StreamDiagnostics.dumpToLogcat("stopStream")
        inputDispatcher?.destroy()
        Thread {
            // Interrupt an in-flight native start, then wait for its return
            // before calling stop/cleanup. The UI thread never blocks here.
            if (nativeOwner === this@StreamingActivity) {
                runCatching { MoonBridge.interruptConnection() }
            }
            synchronized(nativeLifecycleLock) {
                if (nativeOwner === this@StreamingActivity) {
                    try {
                        MoonBridge.stopConnection()
                    } catch (e: Exception) {
                        Log.w(TAG, "Native stop failed", e)
                    } finally {
                        runCatching { MoonBridge.cleanupBridge() }
                        nativeOwner = null
                    }
                }
            }
            videoSink?.stop()
            videoSink = null
            audioSink?.stop()
            audioSink = null
        }.start()
    }

    private fun sendCommittedText(text: CharSequence) {
        if (!connected) {
            StreamDiagnostics.inc(Counter.SINK_UNAVAILABLE_DROPS)
            return
        }
        val s = text.toString()
        if (s.all { it.code < 128 }) {
            for (ch in s) {
                val pair = KeyEventTranslator.shiftedBaseKey(ch)
                if (pair == null) {
                    NativeMoonBridgeInputSink.sendUtf8Text(ch.toString())
                    continue
                }
                val (vk, shift) = pair
                val mod = if (shift) InputProtocolConstants.MODIFIER_SHIFT else 0.toByte()
                NativeMoonBridgeInputSink.sendKeyboardInput((0x8000 or vk).toShort(), InputProtocolConstants.KEY_DOWN, mod, 0)
                NativeMoonBridgeInputSink.sendKeyboardInput((0x8000 or vk).toShort(), InputProtocolConstants.KEY_UP, mod, 0)
            }
        } else {
            NativeMoonBridgeInputSink.sendUtf8Text(s)
        }
    }

    private fun toggleSoftwareKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        surfaceView.requestFocus()
        if (!imm.showSoftInput(surfaceView, InputMethodManager.SHOW_IMPLICIT)) {
            @Suppress("DEPRECATION")
            imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
        }
    }

    private fun applyImmersiveFullscreen() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun hasHardwareDecoder(mimeType: String): Boolean {
        return try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                !info.isEncoder &&
                    info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) } &&
                    (android.os.Build.VERSION.SDK_INT < 29 || info.isHardwareAccelerated)
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun isLanAddress(host: String): Boolean {
        val parts = host.trim().split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        // RFC1918 LAN only (excludes Tailscale CGNAT 100.64.0.0/10 which keeps 1024B MTU).
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
    }

    companion object {
        private const val TAG = "MoonlightRust"
        private val nativeLifecycleLock = Any()
        @Volatile private var nativeOwner: StreamingActivity? = null
    }
}
