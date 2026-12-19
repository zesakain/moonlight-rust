package com.limelight.platform

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log

/**
 * Keeps CPU and Wi-Fi radio awake in low-latency mode during long Controller-Only sessions.
 *
 * Without MediaCodec/AudioTrack activity, Android Doze and Wi-Fi power-save can throttle
 * background sockets/threads after a few minutes, causing apparent input freezes.
 * Strictly isolated to Controller-Only Mode; video streaming is untouched.
 */
class ControllerPowerGuard(context: Context) {
    private val appContext = context.applicationContext
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var acquired = false

    @Synchronized
    fun acquire() {
        if (acquired) return
        acquired = true

        try {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null) {
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                    setReferenceCounted(false)
                    acquire(MAX_SESSION_HOLD_MS)
                }
                wakeLock = wl
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ControllerPowerGuard: failed to acquire WakeLock: ${t.message}")
        }

        try {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                val wl = wm.createWifiLock(mode, WIFI_LOCK_TAG).apply {
                    setReferenceCounted(false)
                    acquire()
                }
                wifiLock = wl
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ControllerPowerGuard: failed to acquire WifiLock: ${t.message}")
        }

        Log.i(TAG, "ControllerPowerGuard acquired (wakeLock=${wakeLock?.isHeld == true}, wifiLock=${wifiLock?.isHeld == true})")
    }

    @Synchronized
    fun release() {
        if (!acquired) return
        acquired = false

        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (t: Throwable) {
            Log.w(TAG, "ControllerPowerGuard: WakeLock release warning: ${t.message}")
        } finally {
            wakeLock = null
        }

        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (t: Throwable) {
            Log.w(TAG, "ControllerPowerGuard: WifiLock release warning: ${t.message}")
        } finally {
            wifiLock = null
        }

        Log.i(TAG, "ControllerPowerGuard released")
    }

    private companion object {
        const val TAG = "MoonlightRust"
        const val WAKE_LOCK_TAG = "MoonlightRust:ControllerOnlyWake"
        const val WIFI_LOCK_TAG = "MoonlightRust:ControllerOnlyWifi"
        // 8-hour safety cap so a process crash can never hold a permanent lock.
        const val MAX_SESSION_HOLD_MS = 8L * 60L * 60L * 1000L
    }
}
