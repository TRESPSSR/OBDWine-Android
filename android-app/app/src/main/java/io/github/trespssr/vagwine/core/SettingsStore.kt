package io.github.trespssr.vagwine.core

import android.content.Context
import io.github.trespssr.vagwine.model.AppLocaleMode
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.CpuTranslator
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.ExecutionBackend
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.X11Preference

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): AppSettings = AppSettings(
        launchMode = LaunchMode.fromId(prefs.getString(KEY_LAUNCH_MODE, LaunchMode.AUTO.id)),
        geometryPreset = prefs.getString(KEY_GEOMETRY, "1024x768") ?: "1024x768",
        safeDynarec = prefs.getBoolean(KEY_SAFE_DYNAREC, false),
        interpreter = prefs.getBoolean(KEY_INTERPRETER, false),
        allowNet = prefs.getBoolean(KEY_ALLOW_NET, false),
        x11Preference = X11Preference.fromId(prefs.getString(KEY_X11_PREF, X11Preference.AUTO.id)),
        executionBackend = ExecutionBackend.fromId(
            prefs.getString(KEY_EXEC_BACKEND, ExecutionBackend.BIONIC_ARM64EC.id),
        ),
        cpuTranslator = CpuTranslator.fromId(
            prefs.getString(KEY_CPU_TRANSLATOR, CpuTranslator.FEXCORE.id),
        ),
        diagnosticPreset = DiagnosticPreset.fromId(
            prefs.getString(KEY_DIAG_PRESET, DiagnosticPreset.NORMAL.id),
        ),
        localeMode = AppLocaleMode.fromId(
            prefs.getString(KEY_LOCALE_MODE, AppLocaleMode.AUTO.id),
        ),
    )

    fun save(settings: AppSettings) {
        prefs.edit()
            .putString(KEY_LAUNCH_MODE, settings.launchMode.id)
            .putString(KEY_GEOMETRY, settings.geometryPreset)
            .putBoolean(KEY_SAFE_DYNAREC, settings.safeDynarec)
            .putBoolean(KEY_INTERPRETER, settings.interpreter)
            .putBoolean(KEY_ALLOW_NET, settings.allowNet)
            .putString(KEY_X11_PREF, settings.x11Preference.id)
            .putString(KEY_EXEC_BACKEND, settings.executionBackend.id)
            .putString(KEY_CPU_TRANSLATOR, settings.cpuTranslator.id)
            .putString(KEY_DIAG_PRESET, settings.diagnosticPreset.id)
            .putString(KEY_LOCALE_MODE, settings.localeMode.id)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "vagwine_android_prefs"
        const val KEY_LAUNCH_MODE = "launch_mode"
        const val KEY_GEOMETRY = "geometry_preset"
        const val KEY_SAFE_DYNAREC = "safe_dynarec"
        const val KEY_INTERPRETER = "interpreter"
        const val KEY_ALLOW_NET = "allow_net"
        const val KEY_X11_PREF = "x11_preference"
        const val KEY_EXEC_BACKEND = "execution_backend"
        const val KEY_CPU_TRANSLATOR = "cpu_translator"
        const val KEY_DIAG_PRESET = "diagnostic_preset"
        const val KEY_LOCALE_MODE = "locale_mode"
    }
}
