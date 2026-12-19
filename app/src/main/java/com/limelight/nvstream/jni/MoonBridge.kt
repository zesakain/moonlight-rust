package com.limelight.nvstream.jni

import com.limelight.nvstream.NvConnectionListener
import com.limelight.nvstream.av.audio.AudioRenderer
import com.limelight.nvstream.av.video.VideoDecoderRenderer

/**
 * Pure-Kotlin JNI binding for `libmoonlight-core.so` replacing legacy `MoonBridge.java`.
 *
 * Preserves exact JVM class/method/nested-class signatures expected by `callbacks.c` and `simplejni.c`.
 */
object MoonBridge {
    const val VIDEO_FORMAT_H264 = 0x0001
    const val VIDEO_FORMAT_H265 = 0x0100
    const val VIDEO_FORMAT_H265_MAIN10 = 0x0200
    const val VIDEO_FORMAT_AV1_MAIN8 = 0x1000
    const val VIDEO_FORMAT_AV1_MAIN10 = 0x2000

    const val VIDEO_FORMAT_MASK_H264 = 0x000F
    const val VIDEO_FORMAT_MASK_H265 = 0x0F00
    const val VIDEO_FORMAT_MASK_AV1 = 0xF000

    const val DR_OK = 0
    const val DR_NEED_IDR = -1

    const val FRAME_TYPE_PFRAME = 0
    const val FRAME_TYPE_IDR = 1

    const val COLORSPACE_REC_601 = 0
    const val COLORSPACE_REC_709 = 1
    const val COLORSPACE_REC_2020 = 2

    const val COLOR_RANGE_LIMITED = 0
    const val COLOR_RANGE_FULL = 1

    const val LI_CTYPE_UNKNOWN: Byte = 0x00
    const val LI_CTYPE_XBOX: Byte = 0x01
    const val LI_CTYPE_PS: Byte = 0x02
    const val LI_CTYPE_NINTENDO: Byte = 0x03

    const val LI_CCAP_ANALOG_TRIGGERS: Short = 0x01

    const val LI_PS_OK = 0
    const val LI_PS_SEND_REQ = 1
    const val LI_PS_FAILED = -1
    const val LI_PS_INCORRECT_PIN = -2
    const val LI_PS_CRYPTO_ERROR = -3
    const val LI_PS_INVALID_RESP = -4
    const val LI_PS_MISSING_RESP = -5
    const val LI_PS_ALREADY_IN_PROGRESS = -6
    const val LI_PS_SERVER_ERROR = -7

    @JvmField
    val AUDIO_CONFIGURATION_STEREO = AudioConfiguration(2, 0x3)

    class AudioConfiguration {
        @JvmField
        val channelCount: Int
        @JvmField
        val channelMask: Int

        constructor(channelCount: Int, channelMask: Int) {
            this.channelCount = channelCount
            this.channelMask = channelMask
        }

        internal constructor(audioConfiguration: Int) {
            require((audioConfiguration and 0xFF) == 0xCA) {
                "Audio configuration has invalid magic byte!"
            }
            this.channelCount = (audioConfiguration shr 8) and 0xFF
            this.channelMask = (audioConfiguration shr 16) and 0xFFFF
        }

        fun getSurroundAudioInfo(): Int = (channelMask shl 16) or channelCount
        fun toInt(): Int = (channelMask shl 16) or (channelCount shl 8) or 0xCA
    }

    class PairingHttpRequest(
        @JvmField val path: String,
        @JvmField val query: String,
        @JvmField val useHttps: Boolean,
        @JvmField val unverifiedCertPem: String?,
        @JvmField val timeoutMs: Long,
        @JvmField val contentType: String?,
        @JvmField val postBody: ByteArray?,
    )

    class PairingStepResult(
        @JvmField val status: Int,
        @JvmField val nextRequest: PairingHttpRequest?,
    )

    class ClientKeyPair(
        @JvmField val clientCertPem: String,
        @JvmField val clientKeyPem: String,
    )

    @Volatile
    private var audioRenderer: AudioRenderer? = null
    @Volatile
    private var videoRenderer: VideoDecoderRenderer? = null
    @Volatile
    private var connectionListener: NvConnectionListener? = null

    init {
        System.loadLibrary("moonlight-core")
        init()
    }

    @JvmStatic
    fun setupBridge(
        videoRenderer: VideoDecoderRenderer?,
        audioRenderer: AudioRenderer?,
        connectionListener: NvConnectionListener?,
    ) {
        this.videoRenderer = videoRenderer
        this.audioRenderer = audioRenderer
        this.connectionListener = connectionListener
    }

    @JvmStatic
    fun cleanupBridge() {
        this.videoRenderer = null
        this.audioRenderer = null
        this.connectionListener = null
    }

    @JvmStatic
    fun bridgeDrSetup(videoFormat: Int, width: Int, height: Int, redrawRate: Int): Int {
        return videoRenderer?.setup(videoFormat, width, height, redrawRate) ?: -1
    }

    @JvmStatic
    fun bridgeDrStart() {
        videoRenderer?.start()
    }

    @JvmStatic
    fun bridgeDrStop() {
        videoRenderer?.stop()
    }

    @JvmStatic
    fun bridgeDrCleanup() {
        videoRenderer?.cleanup()
    }

    @JvmStatic
    fun bridgeDrSubmitDecodeUnit(
        decodeUnitData: ByteArray,
        decodeUnitLength: Int,
        decodeUnitType: Int,
        frameNumber: Int,
        frameType: Int,
        frameHostProcessingLatency: Char,
        receiveTimeUs: Long,
        enqueueTimeUs: Long,
    ): Int {
        return videoRenderer?.submitDecodeUnit(
            decodeUnitData,
            decodeUnitLength,
            decodeUnitType,
            frameNumber,
            frameType,
            frameHostProcessingLatency,
            receiveTimeUs,
            enqueueTimeUs,
        ) ?: DR_OK
    }

    @JvmStatic
    fun bridgeArInit(audioConfiguration: Int, sampleRate: Int, samplesPerFrame: Int): Int {
        return audioRenderer?.setup(AudioConfiguration(audioConfiguration), sampleRate, samplesPerFrame) ?: -1
    }

    @JvmStatic
    fun bridgeArStart() {
        audioRenderer?.start()
    }

    @JvmStatic
    fun bridgeArStop() {
        audioRenderer?.stop()
    }

    @JvmStatic
    fun bridgeArCleanup() {
        audioRenderer?.cleanup()
    }

    @JvmStatic
    fun bridgeArPlaySample(pcmData: ShortArray) {
        audioRenderer?.playDecodedAudio(pcmData)
    }

    @JvmStatic
    fun bridgeClStageStarting(stage: Int) {
        connectionListener?.stageStarting(getStageName(stage))
    }

    @JvmStatic
    fun bridgeClStageComplete(stage: Int) {
        connectionListener?.stageComplete(getStageName(stage))
    }

    @JvmStatic
    fun bridgeClStageFailed(stage: Int, errorCode: Int) {
        connectionListener?.stageFailed(getStageName(stage), getPortFlagsFromStage(stage), errorCode)
    }

    @JvmStatic
    fun bridgeClConnectionStarted() {
        connectionListener?.connectionStarted()
    }

    @JvmStatic
    fun bridgeClConnectionTerminated(errorCode: Int) {
        connectionListener?.connectionTerminated(errorCode)
    }

    @JvmStatic
    fun bridgeClRumble(controllerNumber: Short, lowFreqMotor: Short, highFreqMotor: Short) {
        connectionListener?.rumble(controllerNumber, lowFreqMotor, highFreqMotor)
    }

    @JvmStatic
    fun bridgeClConnectionStatusUpdate(connectionStatus: Int) {
        connectionListener?.connectionStatusUpdate(connectionStatus)
    }

    @JvmStatic
    fun bridgeClSetHdrMode(enabled: Boolean, hdrMetadata: ByteArray?) {
        connectionListener?.setHdrMode(enabled, hdrMetadata)
    }

    @JvmStatic
    fun bridgeClRumbleTriggers(controllerNumber: Short, leftTrigger: Short, rightTrigger: Short) {
        connectionListener?.rumbleTriggers(controllerNumber, leftTrigger, rightTrigger)
    }

    @JvmStatic
    fun bridgeClSetMotionEventState(controllerNumber: Short, eventType: Byte, sampleRateHz: Short) {
        connectionListener?.setMotionEventState(controllerNumber, eventType, sampleRateHz)
    }

    @JvmStatic
    fun bridgeClSetControllerLED(controllerNumber: Short, r: Byte, g: Byte, b: Byte) {
        connectionListener?.setControllerLED(controllerNumber, r, g, b)
    }

    @JvmStatic
    external fun startConnection(
        address: String,
        appVersion: String,
        gfeVersion: String?,
        rtspSessionUrl: String?,
        serverCodecModeSupport: Int,
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        packetSize: Int,
        streamingRemotely: Int,
        audioConfiguration: Int,
        supportedVideoFormats: Int,
        clientRefreshRateX100: Int,
        riAesKey: ByteArray,
        riAesIv: ByteArray,
        videoCapabilities: Int,
        colorSpace: Int,
        colorRange: Int,
    ): Int

    @JvmStatic
    external fun stopConnection()

    @JvmStatic
    external fun interruptConnection()

    @JvmStatic
    external fun sendMouseMove(deltaX: Short, deltaY: Short)

    @JvmStatic
    external fun sendMousePosition(x: Short, y: Short, referenceWidth: Short, referenceHeight: Short)

    @JvmStatic
    external fun sendMouseMoveAsMousePosition(deltaX: Short, deltaY: Short, referenceWidth: Short, referenceHeight: Short)

    @JvmStatic
    external fun sendMouseButton(buttonEvent: Byte, mouseButton: Byte)

    @JvmStatic
    external fun sendMultiControllerInput(
        controllerNumber: Short,
        activeGamepadMask: Short,
        buttonFlags: Int,
        leftTrigger: Byte,
        rightTrigger: Byte,
        leftStickX: Short,
        leftStickY: Short,
        rightStickX: Short,
        rightStickY: Short,
    )

    @JvmStatic
    external fun sendTouchEvent(
        eventType: Byte,
        pointerId: Int,
        x: Float,
        y: Float,
        pressure: Float,
        contactAreaMajor: Float,
        contactAreaMinor: Float,
        rotation: Short,
    ): Int

    @JvmStatic
    external fun sendPenEvent(
        eventType: Byte,
        toolType: Byte,
        penButtons: Byte,
        x: Float,
        y: Float,
        pressure: Float,
        contactAreaMajor: Float,
        contactAreaMinor: Float,
        rotation: Short,
        tilt: Byte,
    ): Int

    @JvmStatic
    external fun sendControllerArrivalEvent(
        controllerNumber: Byte,
        activeGamepadMask: Short,
        type: Byte,
        supportedButtonFlags: Int,
        capabilities: Short,
    ): Int

    @JvmStatic
    external fun sendControllerTouchEvent(
        controllerNumber: Byte,
        eventType: Byte,
        pointerId: Int,
        x: Float,
        y: Float,
        pressure: Float,
    ): Int

    @JvmStatic
    external fun sendControllerMotionEvent(
        controllerNumber: Byte,
        motionType: Byte,
        x: Float,
        y: Float,
        z: Float,
    ): Int

    @JvmStatic
    external fun sendControllerBatteryEvent(
        controllerNumber: Byte,
        batteryState: Byte,
        batteryPercentage: Byte,
    ): Int

    @JvmStatic
    external fun sendKeyboardInput(keyMap: Short, keyDirection: Byte, modifier: Byte, flags: Byte)

    @JvmStatic
    external fun sendMouseHighResScroll(scrollAmount: Short)

    @JvmStatic
    external fun sendMouseHighResHScroll(scrollAmount: Short)

    @JvmStatic
    external fun sendUtf8Text(text: String)

    @JvmStatic
    external fun getStageName(stage: Int): String

    @JvmStatic
    external fun findExternalAddressIP4(stunHostName: String, stunPort: Int): String?

    @JvmStatic
    external fun getPendingAudioDuration(): Int

    @JvmStatic
    external fun getPendingVideoFrames(): Int

    @JvmStatic
    external fun testClientConnectivity(testServerHostName: String, referencePort: Int, testFlags: Int): Int

    @JvmStatic
    external fun getPortFlagsFromStage(stage: Int): Int

    @JvmStatic
    external fun getPortFlagsFromTerminationErrorCode(errorCode: Int): Int

    @JvmStatic
    external fun stringifyPortFlags(portFlags: Int, separator: String): String

    @JvmStatic
    external fun getEstimatedRttInfo(): Long

    @JvmStatic
    external fun getLaunchUrlQueryParameters(): String?

    @JvmStatic
    external fun guessControllerType(vendorId: Int, productId: Int): Byte

    @JvmStatic
    external fun guessControllerHasPaddles(vendorId: Int, productId: Int): Boolean

    @JvmStatic
    external fun guessControllerHasShareButton(vendorId: Int, productId: Int): Boolean

    @JvmStatic
    external fun allocatePairingContext(
        pin: String,
        clientCertPem: String,
        clientKeyPem: String,
        uniqueId: String,
        clientDeviceName: String,
        appVersion: String,
    ): Long

    @JvmStatic
    external fun freePairingContext(ctx: Long)

    @JvmStatic
    external fun nextPairingStep(ctx: Long, prevBody: ByteArray?): PairingStepResult?

    @JvmStatic
    external fun generatePairingPin(): String

    @JvmStatic
    external fun generateClientKeyPair(
        algorithm: String?,
        parameter: String?,
        commonName: String?,
        validityDays: Int,
    ): ClientKeyPair?

    /** Native counters: input calls/accepted/rejected, audio decoded/failed/PCM callbacks/last frame bytes. */
    @JvmStatic
    external fun getNativeDiagnostics(): LongArray

    @JvmStatic
    external fun init()
}
