package io.github.trespssr.vagwine.core

import java.util.Locale

object OfflineHostFilter {
    val BLOCKED_DOMAINS: List<String> = listOf(
        "ross-tech.com",
        "www.ross-tech.com",
        "update.ross-tech.com",
        "updates.ross-tech.com",
        "update-server.ross-tech.com",
        "download.ross-tech.com",
        "vcds.ross-tech.com",
        "ross-tech.de",
        "www.ross-tech.de",
    )

    fun normalizeHost(host: String): String =
        host.trim().trimEnd('.').lowercase(Locale.US)

    fun isBlocked(host: String, allowNet: Boolean = false): Boolean {
        if (allowNet) return false
        val clean = normalizeHost(host)
        if (clean.isEmpty()) return false
        return BLOCKED_DOMAINS.any { domain ->
            clean == domain || clean.endsWith(".$domain")
        }
    }
}
