package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.WineLocaleManager
import io.github.trespssr.vagwine.model.AppLocaleMode
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WineLocaleManagerTest {
    @Test
    fun autoDetectsCyrillicBuildsFromMarkersAndRespectsManualOverrides() {
        val dir = Files.createTempDirectory("vagwine-locale-detect").toFile()
        try {
            val enDir = File(dir, "VCDS").apply { mkdirs() }
            File(enDir, "VCDS.exe").writeText("en")

            assertFalse(WineLocaleManager.resolveEffectiveLocale(AppLocaleMode.AUTO, enDir, File(enDir, "VCDS.exe")).useCyrillic)
            assertTrue(WineLocaleManager.resolveEffectiveLocale(AppLocaleMode.CYRILLIC, enDir, File(enDir, "VCDS.exe")).useCyrillic)

            // Code-RUS.dat marker
            File(enDir, "Code-RUS.dat").writeText("rus")
            val byCodeDat = WineLocaleManager.resolveEffectiveLocale(AppLocaleMode.AUTO, enDir, File(enDir, "VCDS.exe"))
            assertTrue(byCodeDat.useCyrillic)
            assertEquals("ru_RU.UTF-8", byCodeDat.posixLocale)
            assertFalse(WineLocaleManager.resolveEffectiveLocale(AppLocaleMode.LATIN, enDir, File(enDir, "VCDS.exe")).useCyrillic)
            File(enDir, "Code-RUS.dat").delete()

            // Labels/RUS marker
            File(enDir, "Labels/RUS").mkdirs()
            assertTrue(WineLocaleManager.resolveEffectiveLocale(AppLocaleMode.AUTO, enDir).useCyrillic)
            File(enDir, "Labels").deleteRecursively()

            // UDS_EV/*-RUS.rod marker
            File(enDir, "UDS_EV").apply {
                mkdirs()
                File(this, "TTText-RUS.rod").writeText("rod")
            }
            assertTrue(WineLocaleManager.resolveEffectiveLocale(AppLocaleMode.AUTO, enDir).useCyrillic)
            File(enDir, "UDS_EV").deleteRecursively()

            // Cyrillic filename marker
            File(enDir, "Инструкции.pdf").writeText("pdf")
            assertTrue(WineLocaleManager.resolveEffectiveLocale(AppLocaleMode.AUTO, enDir).useCyrillic)
            File(enDir, "Инструкции.pdf").delete()

            // Installer or directory naming
            val rusDir = File(dir, "VCDS-RUS").apply { mkdirs() }
            assertTrue(WineLocaleManager.resolveEffectiveLocale(AppLocaleMode.AUTO, rusDir).useCyrillic)
            assertTrue(
                WineLocaleManager.resolveEffectiveLocale(
                    AppLocaleMode.AUTO,
                    enDir,
                    File(dir, "VCDS-RUS-22031-Installer.exe"),
                ).useCyrillic,
            )

            // Vasya Diagnost Latin & Cyrillic naming
            val vasyaDir = File(dir, "Vasya-Diagnost").apply { mkdirs() }
            assertTrue(WineLocaleManager.resolveEffectiveLocale(AppLocaleMode.AUTO, vasyaDir).useCyrillic)
            assertTrue(
                WineLocaleManager.resolveEffectiveLocale(
                    AppLocaleMode.AUTO,
                    enDir,
                    File(dir, "Вася Диагност.exe"),
                ).useCyrillic,
            )
            assertTrue(
                WineLocaleManager.resolveEffectiveLocale(
                    AppLocaleMode.AUTO,
                    enDir,
                    File(dir, "VD.exe"),
                ).useCyrillic,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun patchesSystemRegCyrillicAndRevertsToLatinWithoutTouchingLanguageGroups() {
        val initialSystemReg = """
            WINE REGISTRY Version 2
            ;; All keys relative to \\Machine

            [Software\\Microsoft\\Windows NT\\CurrentVersion\\FontSubstitutes] 1797417544
            #time=1dd8d49abbef3fa
            "Arial CYR,204"="Arial,204"
            "Helv"="MS Sans Serif"
            "MS Shell Dlg"="Tahoma"

            [System\\ControlSet001\\Control\\Nls\\Codepage] 1797417534
            "866"="c_866.nls"
            "ACP"="1252"
            "MACCP"="10000"
            "OEMCP"="437"

            [System\\ControlSet001\\Control\\Nls\\Language] 1797417544
            #time=1dd8d49abcb634c
            "Default"="0409"
            "InstallLanguage"="0409"

            [System\\ControlSet001\\Control\\Nls\\Language Groups] 1797417534
            #time=1dd8d49a5b13126
            "1"="1"
            "Default"="keep-me-out-of-language-groups"

            [System\\ControlSet001\\Control\\Nls\\Locale] 1797417534
            @="00000409"
            "00000419"="5"

            [System\\ControlSet001\\Control\\Nls\\Locale\\Alternate Sorts] 1797417534
            "00010407"="1"
        """.trimIndent() + "\n"

        val cyrillic = WineLocaleManager.patchSystemRegContent(initialSystemReg, cyrillic = true)
        assertTrue(cyrillic.contains("\"ACP\"=\"1251\""))
        assertTrue(cyrillic.contains("\"MACCP\"=\"10007\""))
        assertTrue(cyrillic.contains("\"OEMCP\"=\"866\""))
        assertTrue(cyrillic.contains("\"Default\"=\"0419\""))
        assertTrue(cyrillic.contains("\"InstallLanguage\"=\"0419\""))
        assertTrue(cyrillic.contains("@=\"00000419\""))
        assertTrue(cyrillic.contains("\"MS Sans Serif,0\"=\"Tahoma,204\""))
        assertTrue(cyrillic.contains("\"Arial,0\"=\"Arial,204\""))
        assertTrue(cyrillic.contains("\"Courier New,0\"=\"Courier New,204\""))
        assertTrue(cyrillic.contains("\"Times New Roman,0\"=\"Times New Roman,204\""))
        assertTrue(cyrillic.contains("\"Default\"=\"keep-me-out-of-language-groups\""))
        assertTrue(cyrillic.contains("\"00010407\"=\"1\""))

        // Idempotent second Cyrillic pass
        assertEquals(cyrillic, WineLocaleManager.patchSystemRegContent(cyrillic, cyrillic = true))

        // Clean revert back to Western CP1252
        val latin = WineLocaleManager.patchSystemRegContent(cyrillic, cyrillic = false)
        assertTrue(latin.contains("\"ACP\"=\"1252\""))
        assertTrue(latin.contains("\"MACCP\"=\"10000\""))
        assertTrue(latin.contains("\"OEMCP\"=\"437\""))
        assertTrue(latin.contains("\"Default\"=\"0409\""))
        assertTrue(latin.contains("\"InstallLanguage\"=\"0409\""))
        assertTrue(latin.contains("@=\"00000409\""))
        assertFalse(latin.contains("\"MS Sans Serif,0\"="))
        assertFalse(latin.contains("\"Arial,0\"="))
        assertTrue(latin.contains("\"MS Shell Dlg\"=\"Tahoma\""))
        assertTrue(latin.contains("\"Helv\"=\"MS Sans Serif\""))
        assertTrue(latin.contains("\"Arial CYR,204\"=\"Arial,204\""))
    }

    @Test
    fun patchesUserRegInternationalAndSyncsPrefix() {
        val dir = Files.createTempDirectory("vagwine-reg-sync").toFile()
        try {
            val sysFile = File(dir, "system.reg")
            val usrFile = File(dir, "user.reg")
            sysFile.writeText(
                """
                [System\\ControlSet001\\Control\\Nls\\Codepage] 1797417534
                "ACP"="1252"
                "MACCP"="10000"
                "OEMCP"="437"

                [System\\ControlSet001\\Control\\Nls\\Language] 1797417544
                "Default"="0409"
                "InstallLanguage"="0409"

                [System\\ControlSet001\\Control\\Nls\\Locale] 1797417534
                @="00000409"

                [Software\\Microsoft\\Windows NT\\CurrentVersion\\FontSubstitutes] 1797417544
                "MS Shell Dlg"="Tahoma"
                """.trimIndent() + "\n",
            )
            usrFile.writeText(
                """
                [Control Panel\\International] 1797417508
                "Locale"="00000409"
                "LocaleName"="en-US"
                "sLanguage"="ENU"
                """.trimIndent() + "\n",
            )

            var beforeWriteCount = 0
            val logs = mutableListOf<String>()
            val rus = WineLocaleManager.resolveEffectiveLocale(AppLocaleMode.CYRILLIC, null)

            assertTrue(WineLocaleManager.syncWinePrefixLocale(dir, rus, { beforeWriteCount++ }, { logs += it }))
            assertEquals(1, beforeWriteCount)
            assertTrue(usrFile.readText().contains("\"Locale\"=\"00000419\""))
            assertTrue(usrFile.readText().contains("\"LocaleName\"=\"ru-RU\""))
            assertTrue(usrFile.readText().contains("\"sLanguage\"=\"RUS\""))

            // Already synced -> no rewrite or wineserver kill callback
            assertFalse(WineLocaleManager.syncWinePrefixLocale(dir, rus, { beforeWriteCount++ }, { logs += it }))
            assertEquals(1, beforeWriteCount)

            // Revert to Western
            val en = WineLocaleManager.resolveEffectiveLocale(AppLocaleMode.LATIN, null)
            assertTrue(WineLocaleManager.syncWinePrefixLocale(dir, en, { beforeWriteCount++ }, { logs += it }))
            assertEquals(2, beforeWriteCount)
            assertTrue(usrFile.readText().contains("\"Locale\"=\"00000409\""))
            assertTrue(usrFile.readText().contains("\"LocaleName\"=\"en-US\""))
            assertTrue(usrFile.readText().contains("\"sLanguage\"=\"ENU\""))

            // Re-reads file modified by onBeforeWrite instead of overwriting with stale content.
            val changed = WineLocaleManager.syncWinePrefixLocale(
                dir,
                rus,
                onBeforeWrite = {
                    usrFile.writeText(
                        usrFile.readText() + "\n[Software\\\\FreshKey]\n\"Keep\"=\"yes\"\n",
                    )
                },
                onLog = { logs += it },
            )
            assertTrue(changed)
            assertTrue(usrFile.readText().contains("\"Keep\"=\"yes\""))
            assertTrue(usrFile.readText().contains("\"Locale\"=\"00000419\""))
        } finally {
            dir.deleteRecursively()
        }
    }
}
