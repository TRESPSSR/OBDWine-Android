package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.ExitCodeClassifier
import io.github.trespssr.vagwine.model.BannerSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitCodeClassifierTest {
    @Test
    fun classifiesWxorXAndX11AndNoDynarec() {
        val banners = ExitCodeClassifier.classify(
            exitCode = 126,
            recentLogLines = listOf("sh: wine: Permission denied", "XOpenDisplay failed"),
            appliedNoDynarec = "0xea7c000-0xea7d000",
        )
        val codes = banners.map { it.code }.toSet()
        assertTrue(codes.contains("NODYNAREC"))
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
}
