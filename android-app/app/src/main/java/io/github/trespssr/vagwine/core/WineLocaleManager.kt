package io.github.trespssr.vagwine.core

import android.system.Os
import io.github.trespssr.vagwine.model.AppLocaleMode
import java.io.File
import java.util.Locale

data class ResolvedLocale(
    val useCyrillic: Boolean,
    val posixLocale: String,
    val reason: String,
)

object WineLocaleManager {
    private val CYRILLIC_CHAR_REGEX = Regex("[\\u0400-\\u04FF]")
    private val RUS_TOKEN_REGEX = Regex("(?:^|[\\s._-])rus(?:$|[\\s._-])", RegexOption.IGNORE_CASE)
    private val VASYA_TOKEN_REGEX = Regex("(?:^|[\\s._-])vasya(?:$|[\\s._-])", RegexOption.IGNORE_CASE)

    private const val SECTION_CODEPAGE = "System\\\\ControlSet001\\\\Control\\\\Nls\\\\Codepage"
    private const val SECTION_LANGUAGE = "System\\\\ControlSet001\\\\Control\\\\Nls\\\\Language"
    private const val SECTION_LOCALE = "System\\\\ControlSet001\\\\Control\\\\Nls\\\\Locale"
    private const val SECTION_FONT_SUBS = "Software\\\\Microsoft\\\\Windows NT\\\\CurrentVersion\\\\FontSubstitutes"
    private const val SECTION_INTL = "Control Panel\\\\International"

    private val CYRILLIC_FONT_SUBSTITUTES: LinkedHashMap<String, String> = linkedMapOf(
        "MS Sans Serif" to "Tahoma",
        "MS Sans Serif,0" to "Tahoma,204",
        "MS Shell Dlg,0" to "Tahoma,204",
        "MS Shell Dlg 2,0" to "Tahoma,204",
        "Tahoma,0" to "Tahoma,204",
        "Arial,0" to "Arial,204",
        "Courier New,0" to "Courier New,204",
        "Times New Roman,0" to "Times New Roman,204",
    )

    fun detectCyrillicReason(
        appDir: File?,
        targetExe: File? = null,
    ): String? {
        if (targetExe != null && (targetExe.name.equals("vd.exe", ignoreCase = true) ||
                containsCyrillicOrRusMarker(targetExe.name))
        ) {
            return "file:${targetExe.name}"
        }
        if (appDir != null && containsCyrillicOrRusMarker(appDir.name)) {
            return "dir:${appDir.name}"
        }
        if (appDir == null || !appDir.isDirectory) return null

        if (WineRuntimeUtils.findCaseInsensitive(appDir, "Code-RUS.dat")?.isFile == true) {
            return "Code-RUS.dat"
        }

        val labelsDir = appDir.listFiles()?.firstOrNull {
            it.isDirectory && it.name.equals("Labels", ignoreCase = true)
        }
        if (labelsDir?.listFiles()?.any { it.isDirectory && it.name.equals("RUS", ignoreCase = true) } == true) {
            return "Labels/RUS"
        }

        val udsDir = appDir.listFiles()?.firstOrNull {
            it.isDirectory && it.name.equals("UDS_EV", ignoreCase = true)
        }
        if (udsDir?.listFiles()?.any {
                it.isFile && it.name.lowercase(Locale.US).endsWith("-rus.rod")
            } == true
        ) {
            return "UDS_EV/*-RUS.rod"
        }

        val cyrillicEntry = appDir.listFiles()?.firstOrNull { CYRILLIC_CHAR_REGEX.containsMatchIn(it.name) }
        if (cyrillicEntry != null) {
            return "cyrillic:${cyrillicEntry.name}"
        }

        return null
    }

    fun resolveEffectiveLocale(
        mode: AppLocaleMode,
        appDir: File?,
        targetExe: File? = null,
    ): ResolvedLocale = when (mode) {
        AppLocaleMode.LATIN -> ResolvedLocale(
            useCyrillic = false,
            posixLocale = "C.UTF-8",
            reason = "manual Western (CP1252)",
        )
        AppLocaleMode.CYRILLIC -> ResolvedLocale(
            useCyrillic = true,
            posixLocale = "ru_RU.UTF-8",
            reason = "manual Russian (CP1251)",
        )
        AppLocaleMode.AUTO -> {
            val reason = detectCyrillicReason(appDir, targetExe)
            if (reason != null) {
                ResolvedLocale(
                    useCyrillic = true,
                    posixLocale = "ru_RU.UTF-8",
                    reason = "auto ($reason)",
                )
            } else {
                ResolvedLocale(
                    useCyrillic = false,
                    posixLocale = "C.UTF-8",
                    reason = "auto (Western)",
                )
            }
        }
    }

    fun patchSystemRegContent(content: String, cyrillic: Boolean): String {
        val codepageUpdates = if (cyrillic) {
            linkedMapOf("ACP" to "1251", "MACCP" to "10007", "OEMCP" to "866")
        } else {
            linkedMapOf("ACP" to "1252", "MACCP" to "10000", "OEMCP" to "437")
        }
        val languageUpdates = if (cyrillic) {
            linkedMapOf("Default" to "0419", "InstallLanguage" to "0419")
        } else {
            linkedMapOf("Default" to "0409", "InstallLanguage" to "0409")
        }
        val localeUpdates = if (cyrillic) {
            linkedMapOf("@" to "00000419")
        } else {
            linkedMapOf("@" to "00000409")
        }

        var patched = patchSection(content, SECTION_CODEPAGE, codepageUpdates)
        patched = patchSection(patched, SECTION_LANGUAGE, languageUpdates)
        patched = patchSection(patched, SECTION_LOCALE, localeUpdates)
        patched = if (cyrillic) {
            patchSection(patched, SECTION_FONT_SUBS, CYRILLIC_FONT_SUBSTITUTES)
        } else {
            patchSection(patched, SECTION_FONT_SUBS, linkedMapOf(), removeKeys = CYRILLIC_FONT_SUBSTITUTES.keys)
        }
        return patched
    }

    fun patchUserRegContent(content: String, cyrillic: Boolean): String {
        val intlUpdates = if (cyrillic) {
            linkedMapOf("Locale" to "00000419", "LocaleName" to "ru-RU", "sLanguage" to "RUS")
        } else {
            linkedMapOf("Locale" to "00000409", "LocaleName" to "en-US", "sLanguage" to "ENU")
        }
        return patchSection(content, SECTION_INTL, intlUpdates)
    }

    fun syncWinePrefixLocale(
        prefixDir: File,
        resolved: ResolvedLocale,
        onBeforeWrite: (() -> Unit)? = null,
        onLog: (String) -> Unit,
    ): Boolean {
        val systemReg = File(prefixDir, "system.reg")
        val userReg = File(prefixDir, "user.reg")
        if (!systemReg.isFile && !userReg.isFile) {
            onLog("[locale] Wine registry not initialized yet; skipping CP1251/CP1252 sync")
            return false
        }

        val stampFile = File(prefixDir, ".vagwine-locale-stamp")
        val sysMtime = if (systemReg.isFile) systemReg.lastModified() else 0L
        val usrMtime = if (userReg.isFile) userReg.lastModified() else 0L
        val expectedStamp = "${resolved.useCyrillic}|$sysMtime|$usrMtime"
        if (stampFile.isFile && runCatching { stampFile.readText(Charsets.UTF_8).trim() == expectedStamp }.getOrDefault(false)) {
            return false
        }

        val origSystem = if (systemReg.isFile) systemReg.readText(Charsets.UTF_8) else null
        val origUser = if (userReg.isFile) userReg.readText(Charsets.UTF_8) else null
        val initialSysChanged = origSystem != null && patchSystemRegContent(origSystem, resolved.useCyrillic) != origSystem
        val initialUsrChanged = origUser != null && patchUserRegContent(origUser, resolved.useCyrillic) != origUser
        if (!initialSysChanged && !initialUsrChanged) {
            runCatching { stampFile.writeText(expectedStamp, Charsets.UTF_8) }
            return false
        }

        onBeforeWrite?.invoke()

        val freshSystem = if (systemReg.isFile) systemReg.readText(Charsets.UTF_8) else null
        val freshUser = if (userReg.isFile) userReg.readText(Charsets.UTF_8) else null

        val nextSystem = freshSystem?.let { patchSystemRegContent(it, resolved.useCyrillic) }
        val nextUser = freshUser?.let { patchUserRegContent(it, resolved.useCyrillic) }

        val systemChanged = freshSystem != null && nextSystem != null && nextSystem != freshSystem
        val userChanged = freshUser != null && nextUser != null && nextUser != freshUser

        if (!systemChanged && !userChanged) {
            val freshSysMtime = if (systemReg.isFile) systemReg.lastModified() else 0L
            val freshUsrMtime = if (userReg.isFile) userReg.lastModified() else 0L
            runCatching { stampFile.writeText("${resolved.useCyrillic}|$freshSysMtime|$freshUsrMtime", Charsets.UTF_8) }
            return false
        }

        if (systemChanged) {
            writeTextPreservingMode(systemReg, nextSystem!!)
        }
        if (userChanged) {
            writeTextPreservingMode(userReg, nextUser!!)
        }

        val postSysMtime = if (systemReg.isFile) systemReg.lastModified() else 0L
        val postUsrMtime = if (userReg.isFile) userReg.lastModified() else 0L
        runCatching {
            stampFile.writeText("${resolved.useCyrillic}|$postSysMtime|$postUsrMtime", Charsets.UTF_8)
        }

        val cpLabel = if (resolved.useCyrillic) "CP1251/0419" else "CP1252/0409"
        onLog("[locale] Synced Wine registry to $cpLabel (${resolved.posixLocale}, ${resolved.reason})")
        return true
    }

    internal fun writeTextPreservingMode(file: File, text: String) {
        WineRuntimeUtils.writeBytesAtomicallyIfChanged(
            file,
            text.toByteArray(Charsets.UTF_8),
            executable = false,
        )
        runCatching { Os.chmod(file.absolutePath, 0b110_100_100) }
    }

    private fun containsCyrillicOrRusMarker(name: String): Boolean =
        CYRILLIC_CHAR_REGEX.containsMatchIn(name) ||
            RUS_TOKEN_REGEX.containsMatchIn(name) ||
            VASYA_TOKEN_REGEX.containsMatchIn(name)

    private fun extractSectionName(line: String): String? {
        if (!line.startsWith("[")) return null
        val closeIdx = line.indexOf(']')
        if (closeIdx <= 1) return null
        return line.substring(1, closeIdx)
    }

    private fun parseEntryKey(trimmed: String): String? {
        if (trimmed.startsWith("@=")) return "@"
        if (!trimmed.startsWith("\"")) return null
        var i = 1
        while (i < trimmed.length) {
            val ch = trimmed[i]
            if (ch == '\\' && i + 1 < trimmed.length) {
                i += 2
                continue
            }
            if (ch == '"') {
                return if (i + 1 < trimmed.length && trimmed[i + 1] == '=') {
                    trimmed.substring(1, i)
                } else {
                    null
                }
            }
            i++
        }
        return null
    }

    private fun formatEntry(key: String, value: String): String =
        if (key == "@") "@=\"$value\"" else "\"$key\"=\"$value\""

    internal fun patchSection(
        content: String,
        targetSection: String,
        upserts: LinkedHashMap<String, String>,
        removeKeys: Set<String> = emptySet(),
    ): String {
        val hadTrailingNewline = content.endsWith("\n")
        val lines = content.split("\n").let { split ->
            if (hadTrailingNewline && split.isNotEmpty() && split.last().isEmpty()) {
                split.dropLast(1)
            } else {
                split
            }
        }

        val out = ArrayList<String>(lines.size + upserts.size + 4)
        var inTarget = false
        var sawTarget = false
        val seenUpserts = HashSet<String>()
        var sectionLines = ArrayList<String>()

        fun flushPendingSection() {
            while (sectionLines.isNotEmpty() && sectionLines.last().isBlank()) {
                sectionLines.removeAt(sectionLines.lastIndex)
            }
            out.addAll(sectionLines)
            for ((k, v) in upserts) {
                if (k !in seenUpserts) {
                    out += formatEntry(k, v)
                }
            }
            out += ""
            sectionLines = ArrayList()
        }

        for (rawLine in lines) {
            val cleanLine = rawLine.trimEnd('\r')
            val sectionName = extractSectionName(cleanLine)
            if (sectionName != null) {
                if (inTarget) {
                    flushPendingSection()
                    inTarget = false
                }
                if (sectionName.equals(targetSection, ignoreCase = true)) {
                    inTarget = true
                    sawTarget = true
                    seenUpserts.clear()
                    sectionLines = ArrayList()
                    sectionLines += cleanLine
                } else {
                    out += cleanLine
                }
                continue
            }

            if (inTarget) {
                val key = parseEntryKey(cleanLine.trim())
                if (key != null) {
                    val removeMatch = removeKeys.firstOrNull { it.equals(key, ignoreCase = true) }
                    val upsertEntry = upserts.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }
                    when {
                        upsertEntry != null -> {
                            seenUpserts += upsertEntry.key
                            sectionLines += formatEntry(upsertEntry.key, upsertEntry.value)
                        }
                        removeMatch != null -> {
                            // Drop managed override when switching back to Western CP1252.
                        }
                        else -> sectionLines += cleanLine
                    }
                } else {
                    sectionLines += cleanLine
                }
            } else {
                out += cleanLine
            }
        }

        if (inTarget) {
            flushPendingSection()
        } else if (!sawTarget && upserts.isNotEmpty()) {
            if (out.isNotEmpty() && out.last().isNotBlank()) {
                out += ""
            }
            out += "[$targetSection]"
            for ((k, v) in upserts) {
                out += formatEntry(k, v)
            }
        }

        val joined = out.joinToString("\n")
        return if (hadTrailingNewline) {
            joined.trimEnd('\n') + "\n"
        } else {
            joined.trimEnd('\n')
        }
    }
}
