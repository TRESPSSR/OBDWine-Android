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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

object UsbPermissionHelper {
    const val ACTION_USB_PERMISSION = "io.github.trespssr.vagwine.USB_PERMISSION"

    suspend fun ensurePermission(context: Context, device: UsbDevice): Boolean {
        val manager = context.getSystemService(UsbManager::class.java) ?: return false
        if (manager.hasPermission(device)) return true

        val deferred = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != ACTION_USB_PERMISSION) return
                val target = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                if (target != null && target.deviceId != device.deviceId) return
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                deferred.complete(granted)
            }
        }

        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val piIntent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val pendingIntent = PendingIntent.getBroadcast(context, device.deviceId, piIntent, flags)

        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(ACTION_USB_PERMISSION),
            ContextCompat.RECEIVER_EXPORTED,
        )
        val pollJob = CoroutineScope(Dispatchers.IO).launch {
            while (isActive && !deferred.isCompleted) {
                if (manager.hasPermission(device)) {
                    deferred.complete(true)
                    break
                }
                delay(300L)
            }
        }
        return try {
            manager.requestPermission(device, pendingIntent)
            withTimeoutOrNull(20_000L) { deferred.await() } ?: manager.hasPermission(device)
        } finally {
            pollJob.cancel()
            runCatching { context.unregisterReceiver(receiver) }
        }
    }
}
