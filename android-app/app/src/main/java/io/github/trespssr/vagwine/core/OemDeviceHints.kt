package io.github.trespssr.vagwine.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

enum class OemFamily {
    ONEPLUS_OPLUS,
    XIAOMI,
    HUAWEI,
    GENERIC,
}

object OemDeviceHints {
    fun detect(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
    ): OemFamily {
        val m = manufacturer.trim().lowercase(java.util.Locale.ROOT)
        val b = brand.trim().lowercase(java.util.Locale.ROOT)
        val combined = "$m $b"
        return when {
            combined.contains("oneplus") || combined.contains("oppo") || combined.contains("realme") ->
                OemFamily.ONEPLUS_OPLUS
            combined.contains("xiaomi") || combined.contains("redmi") || combined.contains("poco") ->
                OemFamily.XIAOMI
            combined.contains("huawei") || combined.contains("honor") ->
                OemFamily.HUAWEI
            else -> OemFamily.GENERIC
        }
    }

    fun openOtgOrUsbSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent("android.settings.OTG_SETTINGS"),
            Intent().setComponent(
                ComponentName(
                    "com.oplus.wirelesssettings",
                    "com.oplus.wirelesssettings.OtgSettingsActivity",
                ),
            ),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val launched = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return true
        }
        return false
    }
}
