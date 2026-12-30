package io.github.trespssr.vagwine.core

import android.content.Context
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.model.BannerSeverity
import io.github.trespssr.vagwine.model.DiagnosticBanner

object ExitCodeClassifier {
    private val IMPORT_DLL_NOT_FOUND_REGEX =
        Regex("""err:module:import_dll\s+Library\s+([^\s(]+)\s*\([^)]*\)\s+not found""", RegexOption.IGNORE_CASE)
    private val CORE_PREFIX_DLLS = setOf(
        "kernel32.dll",
        "ntdll.dll",
        "kernelbase.dll",
        "user32.dll",
        "gdi32.dll",
        "advapi32.dll",
    )

    private fun str(context: Context?, resId: Int, fallback: String): String =
        context?.getString(resId) ?: fallback

    private fun str(context: Context?, resId: Int, fallback: String, vararg args: Any): String =
        context?.getString(resId, *args) ?: fallback

    internal fun extractMissingDlls(lines: List<String>): List<String> {
        val seen = mutableSetOf<String>()
        val result = mutableListOf<String>()
        for (line in lines) {
            for (match in IMPORT_DLL_NOT_FOUND_REGEX.findAll(line)) {
                val name = match.groupValues[1].trim('"', '\'')
                if (name.isNotEmpty() && seen.add(name.lowercase())) {
                    result += name
                }
            }
        }
        return result
    }

    fun classify(
        exitCode: Int,
        recentLogLines: List<String>,
        context: Context? = null,
        userStopped: Boolean = false,
        primaryExeRequiresDotNet: Boolean = false,
        hasWineMono: Boolean = true,
        hasJetMdac: Boolean = true,
    ): List<DiagnosticBanner> {
        if (exitCode == 0 || userStopped) return emptyList()

        val banners = mutableListOf<DiagnosticBanner>()
        val joined = recentLogLines.joinToString("\n")

        if (exitCode == 126) {
            banners += DiagnosticBanner(
                code = "W_XOR_X_126",
                title = str(context, R.string.banner_exec_blocked_title, "Unable to start Wine runtime"),
                detail = str(
                    context,
                    R.string.banner_exec_blocked_detail,
                    "Android blocked launching the runtime binary. Reinstall the APK or tap Repair Engine in Settings.",
                ),
                severity = BannerSeverity.ERROR,
            )
        }

        if (exitCode == 137 || joined.contains("SIGKILL") || joined.contains("\nKilled")) {
            val cleanServerTeardown = joined.contains("wineserver -w", ignoreCase = true) ||
                joined.contains("wineserver -k", ignoreCase = true)
            val looksLikePhantomOrOom = joined.contains("phantom", ignoreCase = true) ||
                joined.contains("Out of memory", ignoreCase = true) ||
                (!cleanServerTeardown && exitCode == 137)
            banners += DiagnosticBanner(
                code = "SIGKILL_137",
                title = if (looksLikePhantomOrOom) {
                    str(context, R.string.banner_bg_killed_title, "Android stopped the session in the background")
                } else {
                    str(context, R.string.banner_clean_exit_title, "Session closed cleanly")
                },
                detail = if (looksLikePhantomOrOom) {
                    str(
                        context,
                        R.string.banner_bg_killed_detail,
                        "Android stopped background child processes. Open Settings -> Advanced -> Allow Unrestricted Battery.",
                    )
                } else {
                    str(context, R.string.banner_clean_exit_detail, "Session finished normally.")
                },
                severity = if (looksLikePhantomOrOom) BannerSeverity.WARNING else BannerSeverity.INFO,
            )
        }

        if (exitCode == 124 || joined.contains("timed out", ignoreCase = true)) {
            banners += DiagnosticBanner(
                code = "TIMEOUT_124",
                title = str(context, R.string.banner_timeout_title, "Operation timed out"),
                detail = str(
                    context,
                    R.string.banner_timeout_detail,
                    "The Wine or USB check did not respond in time. Try Repair Engine in Settings.",
                ),
                severity = BannerSeverity.ERROR,
            )
        }

        val sessionOnlyLines = recentLogLines.filterNot {
            it.contains("[bootstrap]") || it.contains("[prefix-init]")
        }
        val sessionJoined = sessionOnlyLines.joinToString("\n")
        val missingDlls = extractMissingDlls(sessionOnlyLines)
        val corePrefixMissing = joined.contains("could not load kernel32.dll", ignoreCase = true) ||
            missingDlls.any { it.lowercase() in CORE_PREFIX_DLLS }
        val monoMissing = sessionJoined.contains("Wine Mono is not installed", ignoreCase = true) ||
            sessionJoined.contains("Install Mono for Windows", ignoreCase = true) ||
            (!hasWineMono && sessionJoined.contains("err:mscoree:", ignoreCase = true)) ||
            missingDlls.any { it.equals("mscoree.dll", ignoreCase = true) } ||
            (primaryExeRequiresDotNet && !hasWineMono && exitCode !in setOf(124, 126, 137))
        val appMissingDlls = missingDlls.filterNot {
            it.lowercase() in CORE_PREFIX_DLLS || it.equals("mscoree.dll", ignoreCase = true)
        }
        val isDllLoadFailure = exitCode == 53 ||
            corePrefixMissing ||
            monoMissing ||
            sessionJoined.contains("status c0000135", ignoreCase = true)
        if (isDllLoadFailure) {
            when {
                corePrefixMissing -> {
                    banners += DiagnosticBanner(
                        code = "WINE_PREFIX_53",
                        title = str(context, R.string.banner_prefix_incomplete_title, "Wine prefix is incomplete"),
                        detail = str(
                            context,
                            R.string.banner_prefix_incomplete_detail,
                            "Core Windows system files (kernel32.dll) are missing from the prefix. Open Settings and tap Repair Engine to reinitialize without deleting your diagnostic files.",
                        ),
                        severity = BannerSeverity.ERROR,
                    )
                }

                monoMissing -> {
                    banners += DiagnosticBanner(
                        code = "WINE_MONO_MISSING",
                        title = str(context, R.string.banner_mono_missing_title, ".NET Runtime (Wine Mono) required"),
                        detail = str(
                            context,
                            R.string.banner_mono_missing_detail,
                            "This app requires .NET to start. Open Settings → Advanced → .NET Runtime (Wine Mono), tap Install, then launch again.",
                        ),
                        severity = BannerSeverity.ERROR,
                    )
                }

                appMissingDlls.isNotEmpty() -> {
                    val dllSummary = if (appMissingDlls.size <= 3) {
                        appMissingDlls.joinToString(", ")
                    } else {
                        "${appMissingDlls.take(3).joinToString(", ")} (+${appMissingDlls.size - 3})"
                    }
                    banners += DiagnosticBanner(
                        code = "MISSING_APP_DLL_53",
                        title = str(context, R.string.banner_missing_app_dll_title, "Missing program files (DLL)"),
                        detail = str(
                            context,
                            R.string.banner_missing_app_dll_detail,
                            "The app could not load required library files ($dllSummary). Import the full portable .zip / .7z archive or run the installer instead of selecting only a standalone .exe file.",
                            dllSummary,
                        ),
                        severity = BannerSeverity.ERROR,
                    )
                }

                else -> {
                    banners += DiagnosticBanner(
                        code = "DLL_NOT_FOUND_53",
                        title = str(
                            context,
                            R.string.banner_dll_not_found_title,
                            "Missing library or system file (code 53)",
                        ),
                        detail = str(
                            context,
                            R.string.banner_dll_not_found_detail,
                            "The app exited because a required DLL could not be loaded. Check Logs for the missing DLL name: import the full .zip / .7z archive or installer instead of a single .exe, or tap Repair Wine in Settings if core Windows files are missing.",
                        ),
                        severity = BannerSeverity.ERROR,
                    )
                }
            }
        }

        val jetOleDbMissing = !hasJetMdac &&
            sessionJoined.contains("Microsoft.JET.OLEDB", ignoreCase = true) &&
            sessionJoined.contains("not registered", ignoreCase = true)
        if (jetOleDbMissing) {
            banners += DiagnosticBanner(
                code = "JET_OLEDB_MISSING",
                title = str(
                    context,
                    R.string.banner_jet_mdac_missing_title,
                    "Database runtime (Jet 4.0 / MDAC 2.8) required",
                ),
                detail = str(
                    context,
                    R.string.banner_jet_mdac_missing_detail,
                    "This app requires Microsoft Jet 4.0 / MDAC 2.8 (e.g. Toyota Techstream). Open Settings, install Jet 4.0 / MDAC 2.8, then launch again.",
                ),
                severity = BannerSeverity.ERROR,
            )
        }

        val hasTeardownMarker = joined.contains("Session stopped", ignoreCase = true) ||
            joined.contains("Stopped Wine processes", ignoreCase = true)
        val x11Joined = recentLogLines
            .filterNot { line ->
                line.contains("[bootstrap]") ||
                    line.contains("[prefix-init]") ||
                    line.contains("[x11]") ||
                    line.contains("winemenubuilder", ignoreCase = true) ||
                    line.contains("services.exe", ignoreCase = true) ||
                    line.contains("winedevice", ignoreCase = true) ||
                    line.contains("plugplay", ignoreCase = true)
            }
            .joinToString("\n")
        if (exitCode != 137 &&
            !hasTeardownMarker &&
            (
                x11Joined.contains("XOpenDisplay", ignoreCase = true) ||
                    x11Joined.contains("Cannot open display", ignoreCase = true) ||
                    x11Joined.contains("Make sure that your X server is running", ignoreCase = true) ||
                    x11Joined.contains("no driver could be loaded", ignoreCase = true)
                )
        ) {
            banners += DiagnosticBanner(
                code = "X11_DISPLAY",
                title = str(context, R.string.banner_x11_failed_title, "Could not connect to display"),
                detail = str(
                    context,
                    R.string.banner_x11_failed_detail,
                    "Restart the built-in display session from Home and try launching again.",
                ),
                severity = BannerSeverity.ERROR,
            )
        }

        return banners
    }
}
