package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.PeHeaderParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PeHeaderParserTest {
    @Test
    fun parsesPe32EntryPageMatchingVcds2331() {
        val header = buildSyntheticPe(
            magic = 0x10B,
            imageBase = 0x00400000L,
            entryRva = 0x0E67CFA8L,
        )
        val parsed = PeHeaderParser.parseEntryPage(header)
        assertNotNull(parsed)
        assertEquals(0x0EA7CFA8L, parsed!!.entryVa)
        assertEquals(0x0EA7C000L, parsed.pageStart)
        assertEquals(0x0EA7D000L, parsed.pageEnd)
        assertEquals("0xea7c000-0xea7d000", parsed.box64NoDynarecArg)
    }

    @Test
    fun parsesPe32Plus64BitEntryPage() {
        val header = buildSyntheticPe(
            magic = 0x20B,
            imageBase = 0x140000000L,
            entryRva = 0x1234L,
        )
        val parsed = PeHeaderParser.parseEntryPage(header)
        assertNotNull(parsed)
        assertEquals(0x140001234L, parsed!!.entryVa)
        assertEquals("0x140001000-0x140002000", parsed.box64NoDynarecArg)
    }

    @Test
    fun rejectsUnsupportedMachineTypesAndDlls() {
        val arm32 = buildSyntheticPe(magic = 0x10B, imageBase = 0x400000L, entryRva = 0x1000L, machine = 0x01C4)
        val arm64 = buildSyntheticPe(magic = 0x20B, imageBase = 0x140000000L, entryRva = 0x1000L, machine = 0xAA64)
        val dll32 = buildSyntheticPe(magic = 0x10B, imageBase = 0x10000000L, entryRva = 0x1000L, machine = 0x014C, characteristics = 0x2000)
        assertNull(PeHeaderParser.parseEntryPage(arm32))
        assertNull(PeHeaderParser.parseEntryPage(arm64))
        assertNull(PeHeaderParser.parseEntryPage(dll32))
    }

    @Test
    fun returnsNullOnInvalidOrTruncatedHeaders() {
        assertNull(PeHeaderParser.parseEntryPage(ByteArray(32)))
        val bad = ByteArray(256)
        assertNull(PeHeaderParser.parseEntryPage(bad))
    }

    private fun buildSyntheticPe(
        magic: Int,
        imageBase: Long,
        entryRva: Long,
        machine: Int = if (magic == 0x20B) 0x8664 else 0x014C,
        characteristics: Int = 0x0002,
    ): ByteArray {
        val buf = ByteArray(512)
        // MZ signature
        buf[0] = 0x4D
        buf[1] = 0x5A
        val peOff = 0x80
        writeU32(buf, 60, peOff.toLong())
        // PE\0\0
        buf[peOff] = 'P'.code.toByte()
        buf[peOff + 1] = 'E'.code.toByte()
        // COFF Machine and Characteristics
        buf[peOff + 4] = (machine and 0xFF).toByte()
        buf[peOff + 5] = ((machine ushr 8) and 0xFF).toByte()
        buf[peOff + 22] = (characteristics and 0xFF).toByte()
        buf[peOff + 23] = ((characteristics ushr 8) and 0xFF).toByte()
        val optOff = peOff + 24
        // OptionalHeader magic
        buf[optOff] = (magic and 0xFF).toByte()
        buf[optOff + 1] = ((magic ushr 8) and 0xFF).toByte()
        writeU32(buf, optOff + 16, entryRva)
        if (magic == 0x10B) {
            writeU32(buf, optOff + 28, imageBase)
        } else {
            writeU64(buf, optOff + 24, imageBase)
        }
        return buf
    }

    private fun writeU32(buf: ByteArray, off: Int, value: Long) {
        buf[off] = (value and 0xFF).toByte()
        buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun writeU64(buf: ByteArray, off: Int, value: Long) {
        writeU32(buf, off, value and 0xFFFFFFFFL)
        writeU32(buf, off + 4, (value ushr 32) and 0xFFFFFFFFL)
    }
}
