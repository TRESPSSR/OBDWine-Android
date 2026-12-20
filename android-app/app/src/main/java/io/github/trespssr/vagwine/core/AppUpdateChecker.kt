package io.github.trespssr.vagwine.core

import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class AppUpdateInfo(
    val latestVersion: String,
    val tagName: String,
    val releaseTitle: String,
    val releasePageUrl: String,
    val apkDownloadUrl: String?,
    val apkAssetName: String?,
    val isPrerelease: Boolean,
)

sealed interface UpdateCheckState {
    data object Idle : UpdateCheckState
    data object Checking : UpdateCheckState
    data class UpdateAvailable(val info: AppUpdateInfo) : UpdateCheckState
    data class UpToDate(val currentVersion: String) : UpdateCheckState
    data class Failed(val message: String) : UpdateCheckState
}

internal data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: List<String> = emptyList(),
) : Comparable<SemVer> {
    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        if (preRelease.isEmpty() && other.preRelease.isEmpty()) return 0
        if (preRelease.isEmpty()) return 1
        if (other.preRelease.isEmpty()) return -1
        val maxLen = maxOf(preRelease.size, other.preRelease.size)
        for (i in 0 until maxLen) {
            if (i >= preRelease.size) return -1
            if (i >= other.preRelease.size) return 1
            val a = preRelease[i]
            val b = other.preRelease[i]
            val aNum = a.toIntOrNull()
            val bNum = b.toIntOrNull()
            val cmp = when {
                aNum != null && bNum != null -> aNum.compareTo(bNum)
                aNum != null -> -1
                bNum != null -> 1
                else -> a.compareTo(b)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }
}

object AppUpdateChecker {
    const val RELEASES_API_URL =
        "https://api.github.com/repos/TRESPSSR/OBDWine-Android/releases?per_page=15"
    const val AUTO_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val FAILURE_BACKOFF_MS = 15L * 60L * 1000L
    private const val MAX_RESPONSE_BYTES = 512 * 1024

    @Volatile
    private var lastAttemptMs: Long = 0L
    @Volatile
    private var lastFailureMs: Long = 0L
    @Volatile
    private var cachedState: UpdateCheckState? = null

    private val SEMVER_REGEX =
        Regex("""^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$""")

    internal fun parseSemVer(raw: String): SemVer? {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
        val match = SEMVER_REGEX.matchEntire(cleaned) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        val patch = match.groupValues[3].toIntOrNull() ?: return null
        val pre = match.groupValues[4]
            .takeIf { it.isNotEmpty() }
            ?.split('.')
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
        return SemVer(major = major, minor = minor, patch = patch, preRelease = pre)
    }

    internal fun compareVersions(a: String, b: String): Int {
        val va = parseSemVer(a)
        val vb = parseSemVer(b)
        if (va == null && vb == null) return a.compareTo(b)
        if (va == null) return -1
        if (vb == null) return 1
        return va.compareTo(vb)
    }

    internal fun findNewerRelease(
        releasesJson: String,
        currentVersion: String,
        bundledRuntime: Boolean,
        includePrereleases: Boolean = parseSemVer(currentVersion)?.preRelease?.isNotEmpty() == true,
    ): AppUpdateInfo? {
        val currentSemVer = parseSemVer(currentVersion) ?: return null
        val root = MiniJsonParser(releasesJson).parseValue() as? List<*> ?: return null

        var bestVersion: SemVer? = null
        var bestInfo: AppUpdateInfo? = null

        for (item in root) {
            val obj = item as? Map<*, *> ?: continue
            if (obj["draft"] == true) continue
            val isPrerelease = obj["prerelease"] == true
            if (isPrerelease && !includePrereleases) continue
            val tagName = (obj["tag_name"] as? String)?.trim().orEmpty()
            if (tagName.startsWith("runtime-", ignoreCase = true)) continue
            val candidateVersion = parseSemVer(tagName) ?: continue
            if (candidateVersion <= currentSemVer) continue

            val releasePageUrl = (obj["html_url"] as? String)?.trim().orEmpty()
            if (!releasePageUrl.startsWith("https://github.com/")) continue

            val releaseTitle = (obj["name"] as? String)?.trim().orEmpty().ifEmpty { tagName }
            val selectedAsset = selectApkAsset(obj["assets"] as? List<*>, bundledRuntime)

            if (bestVersion == null || candidateVersion > bestVersion) {
                bestVersion = candidateVersion
                bestInfo = AppUpdateInfo(
                    latestVersion = tagName.removePrefix("v").removePrefix("V"),
                    tagName = tagName,
                    releaseTitle = releaseTitle,
                    releasePageUrl = releasePageUrl,
                    apkDownloadUrl = selectedAsset?.second,
                    apkAssetName = selectedAsset?.first,
                    isPrerelease = isPrerelease,
                )
            }
        }
        return bestInfo
    }

    private fun selectApkAsset(
        assets: List<*>?,
        bundledRuntime: Boolean,
    ): Pair<String, String>? {
        if (assets.isNullOrEmpty()) return null
        val apkAssets = assets.mapNotNull { entry ->
            val map = entry as? Map<*, *> ?: return@mapNotNull null
            val name = (map["name"] as? String)?.trim().orEmpty()
            val url = (map["browser_download_url"] as? String)?.trim().orEmpty()
            if (name.endsWith(".apk", ignoreCase = true) && url.startsWith("https://github.com/")) {
                name to url
            } else {
                null
            }
        }
        if (apkAssets.isEmpty()) return null
        return if (bundledRuntime) {
            val full = apkAssets.filter { it.first.contains("-full", ignoreCase = true) || it.first.contains("full-", ignoreCase = true) }
            full.firstOrNull { it.first.endsWith("-release.apk", ignoreCase = true) } ?: full.firstOrNull()
        } else {
            val lean = apkAssets.filter { it.first.contains("-lean", ignoreCase = true) || it.first.contains("lean-", ignoreCase = true) }
                .ifEmpty { apkAssets.filter { !it.first.contains("full", ignoreCase = true) } }
            lean.firstOrNull { it.first.endsWith("-release.apk", ignoreCase = true) } ?: lean.firstOrNull()
        }
    }

    suspend fun checkForUpdates(
        currentVersion: String,
        bundledRuntime: Boolean,
        force: Boolean = false,
    ): UpdateCheckState = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val prev = cachedState
        if (!force && prev != null) {
            if (prev is UpdateCheckState.Failed && (now - lastFailureMs) < FAILURE_BACKOFF_MS) {
                return@withContext prev
            }
            if (prev !is UpdateCheckState.Failed && (now - lastAttemptMs) < AUTO_CHECK_INTERVAL_MS) {
                return@withContext prev
            }
        }
        lastAttemptMs = now
        val conn = (URL(RELEASES_API_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "OBDWine-Android/$currentVersion")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                lastFailureMs = now
                return@withContext UpdateCheckState.Failed("HTTP $code").also { cachedState = it }
            }
            val body = readCappedUtf8(conn)
            val newer = findNewerRelease(body, currentVersion, bundledRuntime)
            val state = if (newer != null) {
                UpdateCheckState.UpdateAvailable(newer)
            } else {
                UpdateCheckState.UpToDate(currentVersion)
            }
            cachedState = state
            state
        } catch (t: Throwable) {
            lastFailureMs = now
            UpdateCheckState.Failed(t.message?.takeIf { it.isNotBlank() } ?: "Network error")
                .also { cachedState = it }
        } finally {
            conn.disconnect()
        }
    }

    private fun readCappedUtf8(conn: HttpURLConnection): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        conn.inputStream.use { input ->
            var total = 0
            while (total < MAX_RESPONSE_BYTES) {
                val n = input.read(buf, 0, minOf(buf.size, MAX_RESPONSE_BYTES - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }
}

private class MiniJsonParser(private val src: String) {
    private var idx = 0

    fun parseValue(): Any? {
        skipWs()
        if (idx >= src.length) return null
        return when (val ch = src[idx]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> parseString()
            't' -> if (src.startsWith("true", idx)) { idx += 4; true } else null
            'f' -> if (src.startsWith("false", idx)) { idx += 5; false } else null
            'n' -> if (src.startsWith("null", idx)) { idx += 4; null } else null
            '-', in '0'..'9' -> parseNumber()
            else -> error("Unexpected char '$ch' at $idx")
        }
    }

    private fun parseObject(): Map<String, Any?> {
        idx++
        val map = LinkedHashMap<String, Any?>()
        skipWs()
        if (idx < src.length && src[idx] == '}') {
            idx++
            return map
        }
        while (idx < src.length) {
            skipWs()
            val key = parseString()
            skipWs()
            require(idx < src.length && src[idx] == ':')
            idx++
            map[key] = parseValue()
            skipWs()
            if (idx < src.length && src[idx] == ',') {
                idx++
            } else {
                if (idx < src.length && src[idx] == '}') idx++
                break
            }
        }
        return map
    }

    private fun parseArray(): List<Any?> {
        idx++
        val list = ArrayList<Any?>()
        skipWs()
        if (idx < src.length && src[idx] == ']') {
            idx++
            return list
        }
        while (idx < src.length) {
            list.add(parseValue())
            skipWs()
            if (idx < src.length && src[idx] == ',') {
                idx++
            } else {
                if (idx < src.length && src[idx] == ']') idx++
                break
            }
        }
        return list
    }

    private fun parseString(): String {
        require(idx < src.length && src[idx] == '"')
        idx++
        val sb = StringBuilder()
        while (idx < src.length) {
            val c = src[idx++]
            when (c) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (idx >= src.length) break
                    when (val esc = src[idx++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> if (idx + 4 <= src.length) {
                            sb.append(src.substring(idx, idx + 4).toInt(16).toChar())
                            idx += 4
                        }
                        else -> sb.append(esc)
                    }
                }
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun parseNumber(): Number {
        val start = idx
        if (src[idx] == '-') idx++
        while (idx < src.length && src[idx] in "0123456789.eE+-") idx++
        val token = src.substring(start, idx)
        return token.toLongOrNull() ?: token.toDoubleOrNull() ?: 0L
    }

    private fun skipWs() {
        while (idx < src.length && src[idx].isWhitespace()) idx++
    }
}
