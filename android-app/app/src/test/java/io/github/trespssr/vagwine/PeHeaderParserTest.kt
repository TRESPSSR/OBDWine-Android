package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.PeHeaderParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        assertFalse(parsed.isDotNet)
    }

    @Test
    fun detectsClrDotNetHeaderForPe32AndPe32Plus() {
        val pe32Clr = buildSyntheticPe(
            magic = 0x10B,
            imageBase = 0x00400000L,
            entryRva = 0x2000L,
            clrRva = 0x2008L,
            clrSize = 72L,
        )
        val pe64Clr = buildSyntheticPe(
            magic = 0x20B,
            imageBase = 0x140000000L,
            entryRva = 0x2000L,
            clrRva = 0x2008L,
            clrSize = 72L,
        )
        val pe32Native = buildSyntheticPe(magic = 0x10B, imageBase = 0x00400000L, entryRva = 0x1000L)
        val pe32ZeroClrSize = buildSyntheticPe(
            magic = 0x10B,
            imageBase = 0x00400000L,
            entryRva = 0x2000L,
            clrRva = 0x2008L,
            clrSize = 0L,
        )

        assertTrue(PeHeaderParser.parseEntryPage(pe32Clr)!!.isDotNet)
        assertTrue(PeHeaderParser.parseEntryPage(pe64Clr)!!.isDotNet)
        assertFalse(PeHeaderParser.parseEntryPage(pe32Native)!!.isDotNet)
        assertFalse(PeHeaderParser.parseEntryPage(pe32ZeroClrSize)!!.isDotNet)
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

    @Test
    fun detectsPeBitnessForBothExesAndDlls() {
        assertEquals(false, PeHeaderParser.isPe64Bit(buildSyntheticPe(0x10B, 0x10000000L, 0x1000L, characteristics = 0x2002)))
        assertEquals(true, PeHeaderParser.isPe64Bit(buildSyntheticPe(0x20B, 0x180000000L, 0x1000L, characteristics = 0x2002)))
        assertEquals(false, PeHeaderParser.isPe64Bit(buildSyntheticPe(0x10B, 0x400000L, 0x1000L, characteristics = 0x0002)))
        assertEquals(true, PeHeaderParser.isPe64Bit(buildSyntheticPe(0x20B, 0x140000000L, 0x1000L, characteristics = 0x0002)))
        assertNull(PeHeaderParser.isPe64Bit(buildSyntheticPe(0x10B, 0x400000L, 0x1000L, machine = 0x01C4, characteristics = 0x2002)))
        assertNull(PeHeaderParser.isPe64Bit(ByteArray(32)))
    }

    @Test
    fun detectsPureFtdiD2xxDllExportsFor32And64Bit() {
        val pureExports = listOf("FT_Open", "FT_Close", "FT_Read", "FT_Write", "FT_ListDevices", "FT_GetLibraryVersion")
        val dll32 = buildSyntheticPeDllWithExports(0x10B, pureExports)
        val res32 = PeHeaderParser.inspectFtdiD2xxDll(dll32)
        assertNotNull(res32)
        assertFalse(res32!!.is64Bit)
        assertTrue(res32.isPureFtdiD2xx)
        assertTrue(res32.hasCoreFtdiExports)
        assertEquals(6, res32.exportCount)
        assertTrue(res32.nonFtdiSample.isEmpty())

        val dll64 = buildSyntheticPeDllWithExports(0x20B, pureExports)
        val res64 = PeHeaderParser.inspectFtdiD2xxDll(dll64)
        assertNotNull(res64)
        assertTrue(res64!!.is64Bit)
        assertTrue(res64.isPureFtdiD2xx)
    }

    @Test
    fun acceptsStdcallDecoratedFtdiInitExportsLikeVdusb030216() {
        val exports = listOf(
            "FT_Open",
            "FT_Close",
            "FT_Read",
            "FT_Write",
            "FT_ListDevices",
            "_FT_Initialise@0",
            "_FT_Finalise@0",
        )
        val res = PeHeaderParser.inspectFtdiD2xxDll(buildSyntheticPeDllWithExports(0x10B, exports))
        assertNotNull(res)
        assertFalse(res!!.is64Bit)
        assertTrue(res.isPureFtdiD2xx)
        assertTrue(res.hasCoreFtdiExports)
        assertEquals(7, res.exportCount)
        assertTrue(res.nonFtdiSample.isEmpty())
    }

    @Test
    fun rejectsHybridNonFtdiAndExeOrTruncatedImages() {
        val hybridExports = listOf("FT_Open", "FT_Close", "FT_Read", "FT_Write", "FT_ListDevices", "Car2Diag_Init")
        val hybrid = PeHeaderParser.inspectFtdiD2xxDll(buildSyntheticPeDllWithExports(0x10B, hybridExports))
        assertNotNull(hybrid)
        assertFalse(hybrid!!.isPureFtdiD2xx)
        assertTrue(hybrid.hasCoreFtdiExports)
        assertEquals(listOf("Car2Diag_Init"), hybrid.nonFtdiSample)

        val stdcallHybridExports = listOf("FT_Open", "FT_Close", "FT_Read", "FT_Write", "FT_ListDevices", "_OtherFunc@0")
        val stdcallHybrid = PeHeaderParser.inspectFtdiD2xxDll(buildSyntheticPeDllWithExports(0x10B, stdcallHybridExports))
        assertNotNull(stdcallHybrid)
        assertFalse(stdcallHybrid!!.isPureFtdiD2xx)
        assertTrue(stdcallHybrid.hasCoreFtdiExports)
        assertEquals(listOf("_OtherFunc@0"), stdcallHybrid.nonFtdiSample)

        val unrelatedExports = listOf("Alpha", "Beta", "Gamma", "Delta", "Epsilon")
        val unrelated = PeHeaderParser.inspectFtdiD2xxDll(buildSyntheticPeDllWithExports(0x10B, unrelatedExports))
        assertNotNull(unrelated)
        assertFalse(unrelated!!.isPureFtdiD2xx)
        assertFalse(unrelated.hasCoreFtdiExports)

        val exeExports = listOf("FT_Open", "FT_Close", "FT_Read", "FT_Write", "FT_ListDevices")
        assertNull(PeHeaderParser.inspectFtdiD2xxDll(buildSyntheticPeDllWithExports(0x10B, exeExports, characteristics = 0x0002)))
        assertNull(PeHeaderParser.inspectFtdiD2xxDll(ByteArray(64)))
        assertNull(PeHeaderParser.inspectFtdiD2xxDll(ByteArray(512)))
    }

    @Test
    fun detectsWinLicenseThemidaAndOreansSectionMarkers() {
        assertTrue(PeHeaderParser.hasWinLicensePacker(buildSyntheticPeWithSections(listOf(".text", ".winlice"))))
        assertTrue(PeHeaderParser.hasWinLicensePacker(buildSyntheticPeWithSections(listOf(".text", ".Themida"))))
        assertTrue(PeHeaderParser.hasWinLicensePacker(buildSyntheticPeWithSections(listOf(".text", ".oreans"))))
        assertFalse(PeHeaderParser.hasWinLicensePacker(buildSyntheticPeWithSections(listOf(".text", ".rdata", ".data", ".reloc"))))
        assertFalse(PeHeaderParser.hasWinLicensePacker(ByteArray(32)))
    }

    private fun buildSyntheticPeWithSections(sectionNames: List<String>): ByteArray {
        val buf = ByteArray(1024)
        val peOff = 0x80
        val sizeOfOpt = 224
        val optOff = peOff + 24
        val secOff = optOff + sizeOfOpt
        buf[0] = 0x4D
        buf[1] = 0x5A
        writeU32(buf, 60, peOff.toLong())
        buf[peOff] = 'P'.code.toByte()
        buf[peOff + 1] = 'E'.code.toByte()
        writeU16(buf, peOff + 4, 0x014C)
        writeU16(buf, peOff + 6, sectionNames.size)
        writeU16(buf, peOff + 20, sizeOfOpt)
        writeU16(buf, peOff + 22, 0x2002)
        writeU16(buf, optOff, 0x10B)
        for ((idx, rawName) in sectionNames.withIndex()) {
            val bytes = rawName.toByteArray(Charsets.US_ASCII)
            bytes.copyInto(buf, secOff + idx * 40, endIndex = minOf(8, bytes.size))
        }
        return buf
    }

    private fun buildSyntheticPeDllWithExports(
        magic: Int,
        exports: List<String>,
        characteristics: Int = 0x2002,
    ): ByteArray {
        val buf = ByteArray(2048)
        val is64 = magic == 0x20B
        val machine = if (is64) 0x8664 else 0x014C
        val sizeOfOpt = if (is64) 240 else 224
        val peOff = 0x80
        val optOff = peOff + 24
        val secOff = optOff + sizeOfOpt
        val edataRva = 0x2000L
        val edataRaw = 0x400
        val edataSize = 0x400L

        buf[0] = 0x4D
        buf[1] = 0x5A
        writeU32(buf, 60, peOff.toLong())
        buf[peOff] = 'P'.code.toByte()
        buf[peOff + 1] = 'E'.code.toByte()
        writeU16(buf, peOff + 4, machine)
        writeU16(buf, peOff + 6, 1) // NumberOfSections
        writeU16(buf, peOff + 20, sizeOfOpt)
        writeU16(buf, peOff + 22, characteristics)

        writeU16(buf, optOff, magic)
        writeU32(buf, optOff + 16, 0x1000L)
        if (is64) {
            writeU64(buf, optOff + 24, 0x180000000L)
            writeU32(buf, optOff + 108, 16L)
            writeU32(buf, optOff + 112, edataRva)
            writeU32(buf, optOff + 116, edataSize)
        } else {
            writeU32(buf, optOff + 28, 0x10000000L)
            writeU32(buf, optOff + 92, 16L)
            writeU32(buf, optOff + 96, edataRva)
            writeU32(buf, optOff + 100, edataSize)
        }

        // Section header: .edata
        ".edata".toByteArray(Charsets.US_ASCII).copyInto(buf, secOff)
        writeU32(buf, secOff + 8, edataSize)
        writeU32(buf, secOff + 12, edataRva)
        writeU32(buf, secOff + 16, edataSize)
        writeU32(buf, secOff + 20, edataRaw.toLong())

        // IMAGE_EXPORT_DIRECTORY at edataRaw
        val namesTableRaw = edataRaw + 0x40
        val namesTableRva = edataRva + 0x40L
        writeU32(buf, edataRaw + 20, exports.size.toLong())
        writeU32(buf, edataRaw + 24, exports.size.toLong())
        writeU32(buf, edataRaw + 32, namesTableRva)

        var strRaw = namesTableRaw + exports.size * 4
        for ((idx, name) in exports.withIndex()) {
            val strRva = edataRva + (strRaw - edataRaw).toLong()
            writeU32(buf, namesTableRaw + idx * 4, strRva)
            val ascii = name.toByteArray(Charsets.US_ASCII)
            ascii.copyInto(buf, strRaw)
            buf[strRaw + ascii.size] = 0
            strRaw += ascii.size + 1
        }
        return buf
    }

    private fun writeU16(buf: ByteArray, off: Int, value: Int) {
        buf[off] = (value and 0xFF).toByte()
        buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun buildSyntheticPe(
        magic: Int,
        imageBase: Long,
        entryRva: Long,
        machine: Int = if (magic == 0x20B) 0x8664 else 0x014C,
        characteristics: Int = 0x0002,
        clrRva: Long = 0L,
        clrSize: Long = 0L,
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
        if (clrRva != 0L || clrSize != 0L) {
            val sizeOfOpt = if (magic == 0x10B) 224 else 240
            val numRvaOff = if (magic == 0x10B) optOff + 92 else optOff + 108
            val clrOff = if (magic == 0x10B) optOff + 208 else optOff + 224
            writeU16(buf, peOff + 20, sizeOfOpt)
            writeU32(buf, numRvaOff, 16L)
            writeU32(buf, clrOff, clrRva)
            writeU32(buf, clrOff + 4, clrSize)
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
