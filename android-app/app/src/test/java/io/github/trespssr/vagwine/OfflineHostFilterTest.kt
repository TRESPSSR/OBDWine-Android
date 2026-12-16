package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.OfflineHostFilter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineHostFilterTest {
    @Test
    fun blocksOfflineFilterDomainsAndSubdomains() {
        assertTrue(OfflineHostFilter.isBlocked("ross-tech.com"))
        assertTrue(OfflineHostFilter.isBlocked("UPDATE.ROSS-TECH.COM."))
        assertTrue(OfflineHostFilter.isBlocked("cdn.download.ross-tech.com"))
        assertTrue(OfflineHostFilter.isBlocked("ross-tech.de"))
    }

    @Test
    fun allowsBypassAndUnrelatedDomains() {
        assertFalse(OfflineHostFilter.isBlocked("update.ross-tech.com", allowNet = true))
        assertFalse(OfflineHostFilter.isBlocked("notross-tech.com"))
        assertFalse(OfflineHostFilter.isBlocked("github.com"))
        assertFalse(OfflineHostFilter.isBlocked("  "))
    }
}
