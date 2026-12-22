package com.visionassistant.infrastructure.android.delivery.transport

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import java.io.Closeable

/**
 * Keeps CPU and Wi-Fi radio active across long multi-GB model downloads while the app is active.
 *
 * Android 13+ requires POST_NOTIFICATIONS before displaying a FOREGROUND_SERVICE_DATA_SYNC
 * notification; this app intentionally omits POST_NOTIFICATIONS (enforced by PackageAccessTest)
 * to preserve minimal least-privilege permissions. Holding bounded PARTIAL_WAKE_LOCK + WifiLock
 * (with explicit [DownloadTransferPolicy.wakeLockTimeoutMs] and guaranteed try/finally release)
 * keeps foreground-active transfers resistant to Doze/Wi-Fi sleep on Android 14/15 without
 * requesting notification or storage permissions.
 */
internal class TransferWakeController(
    private val context: Context,
    private val policy: DownloadTransferPolicy = DownloadTransferPolicy(),
) {
    fun acquire(): Closeable {
        val powerLock = runCatching {
            val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.apply {
                setReferenceCounted(false)
                acquire(policy.wakeLockTimeoutMs)
            }
        }.getOrNull()

        val wifiLock = runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wm?.createWifiLock(mode, WIFI_LOCK_TAG)?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        return Closeable {
            runCatching {
                if (wifiLock != null && wifiLock.isHeld) {
                    wifiLock.release()
                }
            }
            runCatching {
                if (powerLock != null && powerLock.isHeld) {
                    powerLock.release()
                }
            }
        }
    }

    private companion object {
        const val WAKE_LOCK_TAG = "visionassistant:ModelTransferWakeLock"
        const val WIFI_LOCK_TAG = "visionassistant:ModelTransferWifiLock"
    }
}
