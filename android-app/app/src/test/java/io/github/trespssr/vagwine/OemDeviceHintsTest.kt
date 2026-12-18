package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.OemDeviceHints
import io.github.trespssr.vagwine.core.OemFamily
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class OemDeviceHintsTest {
    @Test
    fun detectsOnePlusXiaomiHuaweiAndGenericOems() {
        assertEquals(OemFamily.ONEPLUS_OPLUS, OemDeviceHints.detect("OnePlus", "OnePlus"))
        assertEquals(OemFamily.ONEPLUS_OPLUS, OemDeviceHints.detect("OPPO", "OPPO"))
        assertEquals(OemFamily.ONEPLUS_OPLUS, OemDeviceHints.detect("realme", "realme"))
        assertEquals(OemFamily.XIAOMI, OemDeviceHints.detect("Xiaomi", "Redmi"))
        assertEquals(OemFamily.XIAOMI, OemDeviceHints.detect("Xiaomi", "POCO"))
        assertEquals(OemFamily.HUAWEI, OemDeviceHints.detect("HUAWEI", "HUAWEI"))
        assertEquals(OemFamily.HUAWEI, OemDeviceHints.detect("HONOR", "HONOR"))
        assertEquals(OemFamily.GENERIC, OemDeviceHints.detect("Google", "google"))
    }

    @Test
    fun detectsOemsCorrectlyUnderTurkishLocaleCaseFolding() {
        val prev = Locale.getDefault()
        Locale.setDefault(Locale("tr", "TR"))
        try {
            assertEquals(OemFamily.XIAOMI, OemDeviceHints.detect("XIAOMI", "xiaomi"))
            assertEquals(OemFamily.ONEPLUS_OPLUS, OemDeviceHints.detect("ONEPLUS", "oneplus"))
            assertEquals(OemFamily.HUAWEI, OemDeviceHints.detect("HUAWEI", "huawei"))
        } finally {
            Locale.setDefault(prev)
        }
    }
}
