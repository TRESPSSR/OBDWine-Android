package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.ExitCodeClassifier
import io.github.trespssr.vagwine.model.BannerSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitCodeClassifierTest {
    @Test
    fun classifiesWxorXAndX11() {
        val banners = ExitCodeClassifier.classify(
            exitCode = 126,
            recentLogLines = listOf("sh: wine: Permission denied", "XOpenDisplay failed"),
        )
        val codes = banners.map { it.code }.toSet()
        assertTrue(codes.contains("W_XOR_X_126"))
        assertTrue(codes.contains("X11_DISPLAY"))
        assertEquals(BannerSeverity.ERROR, banners.first { it.code == "W_XOR_X_126" }.severity)
        assertFalse(banners.first { it.code == "X11_DISPLAY" }.detail.contains("Termux:X11"))
    }

    @Test
    fun ignoresBenignWinemenubuilderPermissionDeniedOnCleanExit() {
        val banners = ExitCodeClassifier.classify(
            exitCode = 0,
            recentLogLines = listOf("0024:err:environ:run_wineboot failed to start winemenubuilder.exe: Permission denied"),
        )
        assertTrue(banners.none { it.code == "W_XOR_X_126" })
    }

    @Test
    fun distinguishesPhantomSigkillFromWineserverTeardown() {
        val killed = ExitCodeClassifier.classify(
            exitCode = 137,
            recentLogLines = listOf("Process exited unexpectedly"),
        )
        assertEquals(BannerSeverity.WARNING, killed.single { it.code == "SIGKILL_137" }.severity)

        val cleanTeardown = ExitCodeClassifier.classify(
            exitCode = 137,
            recentLogLines = listOf("[wine] waiting for wineserver -w"),
        )
        assertEquals(BannerSeverity.INFO, cleanTeardown.single { it.code == "SIGKILL_137" }.severity)

        val errWineserverNoise = ExitCodeClassifier.classify(
            exitCode = 137,
            recentLogLines = listOf("0024:err:wineserver: unexpected disconnect"),
        )
        assertEquals(BannerSeverity.WARNING, errWineserverNoise.single { it.code == "SIGKILL_137" }.severity)
    }

    @Test
    fun classifiesIncompleteWinePrefixExit53() {
        val byExitCode = ExitCodeClassifier.classify(
            exitCode = 53,
            recentLogLines = listOf("Session ended"),
        )
        val exitBanner = byExitCode.single { it.code == "WINE_PREFIX_53" }
        assertEquals(BannerSeverity.ERROR, exitBanner.severity)

        val byLogLine = ExitCodeClassifier.classify(
            exitCode = 1,
            recentLogLines = listOf("wine: could not load kernel32.dll, status c0000135"),
        )
        val logBanner = byLogLine.single { it.code == "WINE_PREFIX_53" }
        assertEquals(BannerSeverity.ERROR, logBanner.severity)
    }

    @Test
    fun ignoresStaleErrorsOnCleanExit() {
        val banners = ExitCodeClassifier.classify(
            exitCode = 0,
            recentLogLines = listOf(
                "[bootstrap] 0054:err:winediag:nodrv_CreateWindow Application tried to create a window, but no driver could be loaded.",
                "Make sure that your X server is running and that \$DISPLAY is set correctly.",
                "Cannot open display :0",
                "wine: could not load kernel32.dll, status c0000135",
                "Process received SIGKILL",
            ),
        )
        assertTrue(banners.none { it.severity != BannerSeverity.INFO })
        assertTrue(banners.none { it.code == "X11_DISPLAY" || it.code == "WINE_PREFIX_53" || it.code == "SIGKILL_137" })
    }

    @Test
    fun ignoresBootstrapHeadlessDisplayErrorButFlagsRealSessionX11Failure() {
        val fromBootstrapOnly = ExitCodeClassifier.classify(
            exitCode = 1,
            recentLogLines = listOf(
                "[bootstrap] 0054:err:winediag:nodrv_CreateWindow Application tried to create a window, but no driver could be loaded.",
                "[prefix-init] Make sure that your X server is running and that \$DISPLAY is set correctly.",
            ),
        )
        assertTrue(fromBootstrapOnly.none { it.code == "X11_DISPLAY" })

        val fromRealSession = ExitCodeClassifier.classify(
            exitCode = 1,
            recentLogLines = listOf(
                "0024:err:winediag:nodrv_CreateWindow Application tried to create a window, but no driver could be loaded.",
            ),
        )
        assertEquals(BannerSeverity.ERROR, fromRealSession.single { it.code == "X11_DISPLAY" }.severity)
    }

    @Test
    fun suppressesBannersWhenUserStoppedSession() {
        val banners = ExitCodeClassifier.classify(
            exitCode = 137,
            recentLogLines = listOf("Process received SIGKILL", "XOpenDisplay failed"),
            userStopped = true,
        )
        assertTrue(banners.isEmpty())
    }

    @Test
    fun classifiesTimeoutExit124AsError() {
        val banners = ExitCodeClassifier.classify(
            exitCode = 124,
            recentLogLines = listOf("probe step exited"),
        )
        val banner = banners.single { it.code == "TIMEOUT_124" }
        assertEquals(BannerSeverity.ERROR, banner.severity)
    }

    @Test
    fun ignoresBenignServiceDisplayFailures() {
        val banners = ExitCodeClassifier.classify(
            exitCode = 1,
            recentLogLines = listOf(
                "003c:err:winediag:nodrv_CreateWindow services.exe: Cannot open display :0",
                "0044:err:winediag:nodrv_CreateWindow winedevice.exe: Cannot open display :0",
            ),
        )
        assertTrue(banners.none { it.code == "X11_DISPLAY" })
    }

    @Test
    fun emitsWxorXBannerOnlyForExitCode126() {
        val rc1 = ExitCodeClassifier.classify(
            exitCode = 1,
            recentLogLines = listOf("Permission denied opening /dev/bus/usb/001/002"),
        )
        assertTrue(rc1.none { it.code == "W_XOR_X_126" })

        val rc126 = ExitCodeClassifier.classify(
            exitCode = 126,
            recentLogLines = listOf("sh: wine: Permission denied"),
        )
        assertEquals(BannerSeverity.ERROR, rc126.single { it.code == "W_XOR_X_126" }.severity)
    }
}
