package io.github.trespssr.vagwine

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class StringResourcesParityTest {
    private val formatSpecRegex = Regex("%(?:\\d+\\$)?[-+# 0,(]*(?:\\d+)?(?:\\.\\d+)?[a-zA-Z%]")

    @Test
    fun `english and russian string resources have identical keys and format placeholders`() {
        val enFile = resolveResourceFile("values/strings.xml")
        val ruFile = resolveResourceFile("values-ru/strings.xml")
        assertTrue("Missing EN strings.xml at ${enFile.absolutePath}", enFile.isFile)
        assertTrue("Missing RU strings.xml at ${ruFile.absolutePath}", ruFile.isFile)

        val enMap = parseStringMap(enFile)
        val ruMap = parseStringMap(ruFile)

        assertTrue("EN strings.xml should define UI strings", enMap.size >= 50)
        assertEquals(
            "Key mismatch between values/strings.xml and values-ru/strings.xml",
            enMap.keys,
            ruMap.keys,
        )

        for ((key, enValue) in enMap) {
            val ruValue = ruMap.getValue(key)
            assertTrue("Empty EN string for $key", enValue.isNotBlank())
            assertTrue("Empty RU string for $key", ruValue.isNotBlank())
            val enPlaceholders = formatSpecRegex.findAll(enValue).map { it.value }.toList()
            val ruPlaceholders = formatSpecRegex.findAll(ruValue).map { it.value }.toList()
            assertEquals(
                "Format placeholder mismatch for key '$key'",
                enPlaceholders,
                ruPlaceholders,
            )
        }
    }

    private fun parseStringMap(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val result = linkedMapOf<String, String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val name = el.getAttribute("name")
            if (name.isNotBlank()) {
                result[name] = el.textContent ?: ""
            }
        }
        return result
    }

    private fun resolveResourceFile(relative: String): File {
        val candidates = listOf(
            File("app/src/main/res/$relative"),
            File("src/main/res/$relative"),
            File("android-app/app/src/main/res/$relative"),
        )
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }
}
