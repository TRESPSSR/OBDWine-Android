package io.github.trespssr.vagwine.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

object UsbPermissionHelper {
    const val ACTION_USB_PERMISSION = "io.github.trespssr.vagwine.USB_PERMISSION"
    private val inFlight = ConcurrentHashMap<Int, CompletableDeferred<Boolean>>()

    suspend fun ensurePermission(context: Context, device: UsbDevice): Boolean {
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(UsbManager::class.java) ?: return false
        if (manager.hasPermission(device)) return true

        val deferred = CompletableDeferred<Boolean>()
        val existing = inFlight.putIfAbsent(device.deviceId, deferred)
        if (existing != null) {
            return withTimeoutOrNull(20_000L) { existing.await() } ?: manager.hasPermission(device)
        }

        var receiverRegistered = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != ACTION_USB_PERMISSION) return
                val target = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                if (target == null || target.deviceId != device.deviceId) return
                val extraGranted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                val granted = extraGranted && manager.hasPermission(device)
                deferred.complete(granted)
            }
        }

        return try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val piIntent = Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName)
            val pendingIntent = PendingIntent.getBroadcast(appContext, device.deviceId, piIntent, flags)

            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(ACTION_USB_PERMISSION),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
            coroutineScope {
                val pollJob = launch(Dispatchers.IO) {
                    while (isActive && !deferred.isCompleted) {
                        if (manager.hasPermission(device)) {
                            deferred.complete(true)
                            break
                        }
                        if (manager.deviceList.values.none { it.deviceId == device.deviceId }) {
                            deferred.complete(false)
                            break
                        }
                        delay(300L)
                    }
                }
                try {
                    manager.requestPermission(device, pendingIntent)
                    withTimeoutOrNull(20_000L) { deferred.await() } ?: manager.hasPermission(device)
                } finally {
                    pollJob.cancel()
                }
            }
        } finally {
            if (receiverRegistered) {
                runCatching { appContext.unregisterReceiver(receiver) }
            }
            inFlight.remove(device.deviceId, deferred)
            if (!deferred.isCompleted) {
                deferred.complete(manager.hasPermission(device))
            }
        }
    }
}
