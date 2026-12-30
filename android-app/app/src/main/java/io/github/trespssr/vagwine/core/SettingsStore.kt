package io.github.trespssr.vagwine.core

import android.content.Context
import io.github.trespssr.vagwine.model.AppLocaleMode
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.FtdiBridgeMode
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.WallpaperMode

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): AppSettings {
        val schema = prefs.getInt(KEY_SCHEMA_VERSION, 1)
        var geometry = prefs.getString(KEY_GEOMETRY, "") ?: ""
        if (schema < CURRENT_SCHEMA_VERSION) {
            if (geometry == "1024x768") {
                geometry = ""
            }
            prefs.edit()
                .putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
                .putString(KEY_GEOMETRY, geometry)
                .apply()
        }
        return AppSettings(
            launchMode = LaunchMode.fromId(prefs.getString(KEY_LAUNCH_MODE, LaunchMode.AUTO.id)),
            geometryPreset = geometry,
            wallpaperMode = WallpaperMode.fromId(
                prefs.getString(KEY_WALLPAPER_MODE, WallpaperMode.DEFAULT.id),
            ),
            allowNet = prefs.getBoolean(KEY_ALLOW_NET, false),
            diagnosticPreset = DiagnosticPreset.fromId(
                prefs.getString(KEY_DIAG_PRESET, DiagnosticPreset.NORMAL.id),
            ),
            localeMode = AppLocaleMode.fromId(
                prefs.getString(KEY_LOCALE_MODE, AppLocaleMode.AUTO.id),
            ),
            useBuiltInFilePicker = prefs.getBoolean(KEY_USE_BUILTIN_PICKER, false),
            checkUpdatesOnStartup = prefs.getBoolean(KEY_CHECK_UPDATES, true),
            customTargetExePath = prefs.getString(KEY_CUSTOM_TARGET_EXE, "") ?: "",
            customLaunchArgs = prefs.getString(KEY_CUSTOM_LAUNCH_ARGS, "") ?: "",
            ftdiBridgeMode = FtdiBridgeMode.fromId(
                prefs.getString(KEY_FTDI_BRIDGE_MODE, FtdiBridgeMode.AUTO.id),
            ),
        )
    }

    fun save(settings: AppSettings) {
        prefs.edit()
            .putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
            .putString(KEY_LAUNCH_MODE, settings.launchMode.id)
            .putString(KEY_GEOMETRY, settings.geometryPreset)
            .putString(KEY_WALLPAPER_MODE, settings.wallpaperMode.id)
            .putBoolean(KEY_ALLOW_NET, settings.allowNet)
            .putString(KEY_DIAG_PRESET, settings.diagnosticPreset.id)
            .putString(KEY_LOCALE_MODE, settings.localeMode.id)
            .putBoolean(KEY_USE_BUILTIN_PICKER, settings.useBuiltInFilePicker)
            .putBoolean(KEY_CHECK_UPDATES, settings.checkUpdatesOnStartup)
            .putString(KEY_CUSTOM_TARGET_EXE, settings.customTargetExePath)
            .putString(KEY_CUSTOM_LAUNCH_ARGS, settings.customLaunchArgs)
            .putString(KEY_FTDI_BRIDGE_MODE, settings.ftdiBridgeMode.id)
            .apply()
    }

    fun getLastUpdateCheckMs(): Long = prefs.getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)

    fun setLastUpdateCheckMs(ms: Long) {
        prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_MS, ms).apply()
    }

    fun getDismissedUpdateTag(): String = prefs.getString(KEY_DISMISSED_UPDATE_TAG, "") ?: ""

    fun setDismissedUpdateTag(tag: String) {
        prefs.edit().putString(KEY_DISMISSED_UPDATE_TAG, tag).apply()
    }

    private companion object {
        const val PREFS_NAME = "vagwine_android_prefs"
        const val CURRENT_SCHEMA_VERSION = 2
        const val KEY_SCHEMA_VERSION = "prefs_schema_v"
        const val KEY_LAUNCH_MODE = "launch_mode"
        const val KEY_GEOMETRY = "geometry_preset"
        const val KEY_WALLPAPER_MODE = "wallpaper_mode"
        const val KEY_ALLOW_NET = "allow_net"
        const val KEY_DIAG_PRESET = "diagnostic_preset"
        const val KEY_LOCALE_MODE = "locale_mode"
        const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
        const val KEY_DISMISSED_UPDATE_TAG = "dismissed_update_tag"
        const val KEY_USE_BUILTIN_PICKER = "use_builtin_file_picker"
        const val KEY_CHECK_UPDATES = "check_updates_on_startup"
        const val KEY_CUSTOM_TARGET_EXE = "custom_target_exe"
        const val KEY_CUSTOM_LAUNCH_ARGS = "custom_launch_args"
        const val KEY_FTDI_BRIDGE_MODE = "ftdi_bridge_mode"
    }
}
