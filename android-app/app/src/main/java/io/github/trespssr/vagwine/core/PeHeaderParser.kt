package io.github.trespssr.vagwine.core

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

data class PeEntryPage(
    val entryVa: Long,
    val pageStart: Long,
    val pageEnd: Long,
    val is64Bit: Boolean = false,
    val isDotNet: Boolean = false,
) {
    val box64NoDynarecArg: String
        get() = "0x%x-0x%x".format(Locale.US, pageStart, pageEnd)
}

data class FtdiD2xxDllInspection(
    val is64Bit: Boolean,
    val isPureFtdiD2xx: Boolean,
    val exportCount: Int,
    val hasCoreFtdiExports: Boolean,
    val nonFtdiSample: List<String> = emptyList(),
)

private data class PeSectionRange(
    val virtualAddress: Long,
    val virtualSize: Long,
    val sizeOfRawData: Long,
    val pointerToRawData: Long,
)

object PeHeaderParser {
    private const val DOS_MAGIC = 0x5A4D
    private const val PE_SIGNATURE = 0x00004550L
    private const val PE32_MAGIC = 0x10B
    private const val PE32_PLUS_MAGIC = 0x20B
    private const val PAGE_MASK = 0xFFFL
    private const val IMAGE_FILE_DLL = 0x2000
    private const val MAX_DLL_INSPECT_BYTES = 4L * 1024L * 1024L
    private val CORE_FTDI_EXPORTS = setOf(
        "FT_Open",
        "FT_Close",
        "FT_Read",
        "FT_Write",
        "FT_ListDevices",
    )
    private val WINLICENSE_SECTION_MARKERS = listOf("winlic", "themida", "oreans")

    fun hasWinLicensePacker(file: File): Boolean {
        if (!file.isFile) return false
        val head = ByteArray(4096)
        val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (n < 64) return false
        return hasWinLicensePacker(head.copyOf(n))
    }

    internal fun hasWinLicensePacker(headerBytes: ByteArray): Boolean {
        if (headerBytes.size < 64 || readU16(headerBytes, 0) != DOS_MAGIC) return false
        val peOffLong = readU32(headerBytes, 60)
        if (peOffLong !in 64L..(headerBytes.size.toLong() - 24L)) return false
        val peOff = peOffLong.toInt()
        if (readU32(headerBytes, peOff) != PE_SIGNATURE) return false
        val numberOfSections = readU16(headerBytes, peOff + 6)
        if (numberOfSections !in 1..96) return false
        val sizeOfOptionalHeader = readU16(headerBytes, peOff + 20)
        val secTableOff = peOff + 24 + sizeOfOptionalHeader
        for (i in 0 until numberOfSections) {
            val off = secTableOff + i * 40
            if (off < 0 || off + 8 > headerBytes.size) break
            var end = off
            while (end < off + 8 && headerBytes[end] != 0.toByte()) {
                end++
            }
            if (end == off) continue
            val name = String(headerBytes, off, end - off, Charsets.ISO_8859_1).lowercase(Locale.US)
            if (WINLICENSE_SECTION_MARKERS.any { name.contains(it) }) return true
        }
        return false
    }

    private fun isFtdiExportName(name: String): Boolean =
        name.startsWith("FT_") || name.startsWith("_FT_")

    fun isPe64Bit(file: File): Boolean? {
        val head = ByteArray(4096)
        val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (n < 64) return null
        return isPe64Bit(head.copyOf(n))
    }

    fun isPe64Bit(headerBytes: ByteArray): Boolean? {
        if (headerBytes.size < 64) return null
        if (readU16(headerBytes, 0) != DOS_MAGIC) return null

        val peOffLong = readU32(headerBytes, 60)
        if (peOffLong <= 0L || peOffLong > headerBytes.size.toLong() - 26L) return null
        val peOff = peOffLong.toInt()
        if (readU32(headerBytes, peOff) != PE_SIGNATURE) return null

        val machine = readU16(headerBytes, peOff + 4)
        val optOff = peOff + 24
        val magic = readU16(headerBytes, optOff)
        return when (magic) {
            PE32_MAGIC -> if (machine == 0x014C) false else null
            PE32_PLUS_MAGIC -> if (machine == 0x8664) true else null
            else -> null
        }
    }

    fun inspectFtdiD2xxDll(file: File): FtdiD2xxDllInspection? {
        if (!file.isFile) return null
        val length = file.length()
        if (length < 128L || length > MAX_DLL_INSPECT_BYTES) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                inspectFtdiD2xxDllFromRaf(raf, length)
            }
        }.getOrNull()
    }

    private fun readRange(raf: RandomAccessFile, fileLen: Long, offset: Long, len: Int): ByteArray? {
        if (len < 0 || offset < 0L || offset + len.toLong() > fileLen) return null
        val buf = ByteArray(len)
        if (len == 0) return buf
        raf.seek(offset)
        raf.readFully(buf)
        return buf
    }

    private fun inspectFtdiD2xxDllFromRaf(raf: RandomAccessFile, fileLen: Long): FtdiD2xxDllInspection? {
        val headLen = minOf(4096L, fileLen).toInt()
        val head = readRange(raf, fileLen, 0L, headLen) ?: return null
        if (head.size < 128 || readU16(head, 0) != DOS_MAGIC) return null

        val peOffLong = readU32(head, 60)
        if (peOffLong !in 64L..(fileLen - 24L)) return null
        val peBuf: ByteArray
        val peOff: Int
        if (peOffLong + 24L + 120L <= head.size.toLong()) {
            peBuf = head
            peOff = peOffLong.toInt()
        } else {
            val need = minOf(256L, fileLen - peOffLong).toInt()
            peBuf = readRange(raf, fileLen, peOffLong, need) ?: return null
            peOff = 0
        }
        if (peOff + 24 > peBuf.size || readU32(peBuf, peOff) != PE_SIGNATURE) return null

        val machine = readU16(peBuf, peOff + 4)
        val numberOfSections = readU16(peBuf, peOff + 6)
        val sizeOfOptionalHeader = readU16(peBuf, peOff + 20)
        val characteristics = readU16(peBuf, peOff + 22)
        if ((characteristics and IMAGE_FILE_DLL) == 0) return null
        if (numberOfSections !in 1..96) return null

        val optOff = peOff + 24
        val optFileOff = peOffLong + 24L
        if (optFileOff + sizeOfOptionalHeader.toLong() > fileLen || sizeOfOptionalHeader < 2) return null
        val optBuf: ByteArray
        val optLocalOff: Int
        if (optOff + sizeOfOptionalHeader <= peBuf.size) {
            optBuf = peBuf
            optLocalOff = optOff
        } else {
            optBuf = readRange(raf, fileLen, optFileOff, sizeOfOptionalHeader) ?: return null
            optLocalOff = 0
        }

        val magic = readU16(optBuf, optLocalOff)
        val is64Bit: Boolean
        val numRvaOff: Int
        val expEntryOff: Int
        when (magic) {
            PE32_MAGIC -> {
                if (machine != 0x014C || sizeOfOptionalHeader < 104) return null
                is64Bit = false
                numRvaOff = optLocalOff + 92
                expEntryOff = optLocalOff + 96
            }
            PE32_PLUS_MAGIC -> {
                if (machine != 0x8664 || sizeOfOptionalHeader < 120) return null
                is64Bit = true
                numRvaOff = optLocalOff + 108
                expEntryOff = optLocalOff + 112
            }
            else -> return null
        }

        val numRvaAndSizes = readU32(optBuf, numRvaOff)
        val exportRva = readU32(optBuf, expEntryOff)
        val exportSize = readU32(optBuf, expEntryOff + 4)
        if (numRvaAndSizes < 1L || exportRva <= 0L || exportSize < 40L) return null

        val secTableFileOff = optFileOff + sizeOfOptionalHeader.toLong()
        val secTableBytes = numberOfSections * 40
        if (secTableFileOff + secTableBytes.toLong() > fileLen) return null
        val secBuf: ByteArray
        val secLocalOff: Int
        if (secTableFileOff + secTableBytes.toLong() <= head.size.toLong()) {
            secBuf = head
            secLocalOff = secTableFileOff.toInt()
        } else {
            secBuf = readRange(raf, fileLen, secTableFileOff, secTableBytes) ?: return null
            secLocalOff = 0
        }

        val sections = ArrayList<PeSectionRange>(numberOfSections)
        for (i in 0 until numberOfSections) {
            val sOff = secLocalOff + i * 40
            sections += PeSectionRange(
                virtualAddress = readU32(secBuf, sOff + 12),
                virtualSize = readU32(secBuf, sOff + 8),
                sizeOfRawData = readU32(secBuf, sOff + 16),
                pointerToRawData = readU32(secBuf, sOff + 20),
            )
        }

        fun findSection(rva: Long): PeSectionRange? {
            if (rva < 0L) return null
            for (sec in sections) {
                val span = maxOf(sec.virtualSize, sec.sizeOfRawData)
                if (span <= 0L) continue
                if (rva >= sec.virtualAddress && rva < sec.virtualAddress + span) {
                    val delta = rva - sec.virtualAddress
                    if (delta < sec.sizeOfRawData) {
                        val raw = sec.pointerToRawData + delta
                        if (raw in 0L until fileLen) {
                            return sec
                        }
                    }
                    return null
                }
            }
            return null
        }

        fun rvaToFileOffset(rva: Long): Long? {
            val sec = findSection(rva) ?: return null
            return sec.pointerToRawData + (rva - sec.virtualAddress)
        }

        // Cache the export section bytes if reasonably small (<= 128 KiB) to avoid per-name seeks.
        val expSec = findSection(exportRva) ?: return null
        val expSecLen = minOf(expSec.sizeOfRawData, fileLen - expSec.pointerToRawData)
        val cachedSecBytes = if (expSecLen in 40L..(128L * 1024L)) {
            readRange(raf, fileLen, expSec.pointerToRawData, expSecLen.toInt())
        } else {
            null
        }

        fun readExportBytes(fileOff: Long, len: Int): ByteArray? {
            if (cachedSecBytes != null &&
                fileOff >= expSec.pointerToRawData &&
                fileOff + len.toLong() <= expSec.pointerToRawData + cachedSecBytes.size.toLong()
            ) {
                val rel = (fileOff - expSec.pointerToRawData).toInt()
                return cachedSecBytes.copyOfRange(rel, rel + len)
            }
            return readRange(raf, fileLen, fileOff, len)
        }

        val expFileOff = rvaToFileOffset(exportRva) ?: return null
        val expDir = readExportBytes(expFileOff, 40) ?: return null

        val numberOfFunctions = readU32(expDir, 20)
        val numberOfNames = readU32(expDir, 24)
        val addressOfNamesRva = readU32(expDir, 32)
        if (numberOfNames !in 5L..256L || numberOfFunctions !in 5L..512L) return null

        val namesTableFileOff = rvaToFileOffset(addressOfNamesRva) ?: return null
        val namesTable = readExportBytes(namesTableFileOff, numberOfNames.toInt() * 4) ?: return null

        val exportNames = ArrayList<String>(numberOfNames.toInt())
        for (i in 0 until numberOfNames.toInt()) {
            val nameRva = readU32(namesTable, i * 4)
            val strFileOff = rvaToFileOffset(nameRva) ?: return null
            val maxLen = minOf(128L, fileLen - strFileOff).toInt()
            if (maxLen <= 0) return null
            val strBuf = readExportBytes(strFileOff, maxLen) ?: return null
            var end = -1
            for (p in 0 until strBuf.size) {
                val c = strBuf[p].toInt() and 0xFF
                if (c == 0) {
                    end = p
                    break
                }
                if (c < 0x20 || c > 0x7E) return null
            }
            if (end <= 0) return null
            exportNames += String(strBuf, 0, end, Charsets.US_ASCII)
        }

        return buildFtdiInspection(is64Bit, exportNames)
    }

    private fun buildFtdiInspection(is64Bit: Boolean, exportNames: List<String>): FtdiD2xxDllInspection {
        val nameSet = exportNames.toHashSet()
        val hasCore = CORE_FTDI_EXPORTS.all { it in nameSet }
        val nonFtdi = exportNames.filter { !isFtdiExportName(it) }
        val isPure = hasCore && nonFtdi.isEmpty()
        return FtdiD2xxDllInspection(
            is64Bit = is64Bit,
            isPureFtdiD2xx = isPure,
            exportCount = exportNames.size,
            hasCoreFtdiExports = hasCore,
            nonFtdiSample = nonFtdi.take(5),
        )
    }

    fun inspectFtdiD2xxDll(bytes: ByteArray): FtdiD2xxDllInspection? {
        if (bytes.size < 128) return null
        if (readU16(bytes, 0) != DOS_MAGIC) return null

        val peOffLong = readU32(bytes, 60)
        if (peOffLong !in 64L..(bytes.size.toLong() - 24L)) return null
        val peOff = peOffLong.toInt()
        if (readU32(bytes, peOff) != PE_SIGNATURE) return null

        val machine = readU16(bytes, peOff + 4)
        val numberOfSections = readU16(bytes, peOff + 6)
        val sizeOfOptionalHeader = readU16(bytes, peOff + 20)
        val characteristics = readU16(bytes, peOff + 22)
        if ((characteristics and IMAGE_FILE_DLL) == 0) return null
        if (numberOfSections !in 1..96) return null

        val optOff = peOff + 24
        if (optOff.toLong() + sizeOfOptionalHeader.toLong() > bytes.size.toLong()) return null
        if (sizeOfOptionalHeader < 2) return null

        val magic = readU16(bytes, optOff)
        val is64Bit: Boolean
        val numRvaOff: Int
        val expEntryOff: Int
        when (magic) {
            PE32_MAGIC -> {
                if (machine != 0x014C || sizeOfOptionalHeader < 104) return null
                is64Bit = false
                numRvaOff = optOff + 92
                expEntryOff = optOff + 96
            }
            PE32_PLUS_MAGIC -> {
                if (machine != 0x8664 || sizeOfOptionalHeader < 120) return null
                is64Bit = true
                numRvaOff = optOff + 108
                expEntryOff = optOff + 112
            }
            else -> return null
        }

        val numRvaAndSizes = readU32(bytes, numRvaOff)
        val exportRva = readU32(bytes, expEntryOff)
        val exportSize = readU32(bytes, expEntryOff + 4)
        if (numRvaAndSizes < 1L || exportRva <= 0L || exportSize < 40L) return null

        val secTableOff = optOff + sizeOfOptionalHeader
        if (secTableOff.toLong() + numberOfSections * 40L > bytes.size.toLong()) return null
        val sections = ArrayList<PeSectionRange>(numberOfSections)
        for (i in 0 until numberOfSections) {
            val sOff = secTableOff + i * 40
            sections += PeSectionRange(
                virtualAddress = readU32(bytes, sOff + 12),
                virtualSize = readU32(bytes, sOff + 8),
                sizeOfRawData = readU32(bytes, sOff + 16),
                pointerToRawData = readU32(bytes, sOff + 20),
            )
        }

        fun rvaToOffset(rva: Long): Int? {
            if (rva < 0L) return null
            for (sec in sections) {
                val span = maxOf(sec.virtualSize, sec.sizeOfRawData)
                if (span <= 0L) continue
                if (rva >= sec.virtualAddress && rva < sec.virtualAddress + span) {
                    val delta = rva - sec.virtualAddress
                    if (delta < sec.sizeOfRawData) {
                        val raw = sec.pointerToRawData + delta
                        if (raw in 0L until bytes.size.toLong()) {
                            return raw.toInt()
                        }
                    }
                    return null
                }
            }
            return null
        }

        val expOff = rvaToOffset(exportRva) ?: return null
        if (expOff.toLong() + 40L > bytes.size.toLong()) return null

        val numberOfFunctions = readU32(bytes, expOff + 20)
        val numberOfNames = readU32(bytes, expOff + 24)
        val addressOfNamesRva = readU32(bytes, expOff + 32)
        if (numberOfNames !in 5L..256L || numberOfFunctions !in 5L..512L) return null

        val namesTableOff = rvaToOffset(addressOfNamesRva) ?: return null
        if (namesTableOff.toLong() + numberOfNames * 4L > bytes.size.toLong()) return null

        val exportNames = ArrayList<String>(numberOfNames.toInt())
        for (i in 0 until numberOfNames.toInt()) {
            val nameRva = readU32(bytes, namesTableOff + i * 4)
            val strOff = rvaToOffset(nameRva) ?: return null
            val maxEnd = minOf(bytes.size, strOff + 128)
            var end = -1
            for (p in strOff until maxEnd) {
                val c = bytes[p].toInt() and 0xFF
                if (c == 0) {
                    end = p
                    break
                }
                if (c < 0x20 || c > 0x7E) return null
            }
            if (end <= strOff) return null
            exportNames += String(bytes, strOff, end - strOff, Charsets.US_ASCII)
        }

        return buildFtdiInspection(is64Bit, exportNames)
    }

    fun parseEntryPage(file: File): PeEntryPage? {
        val head = ByteArray(4096)
        val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (n < 64) return null
        return parseEntryPage(head.copyOf(n))
    }

    fun parseEntryPage(headerBytes: ByteArray): PeEntryPage? {
        if (headerBytes.size < 64) return null
        if (readU16(headerBytes, 0) != DOS_MAGIC) return null

        val peOffLong = readU32(headerBytes, 60)
        if (peOffLong <= 0L || peOffLong > headerBytes.size - 28L) return null
        val peOff = peOffLong.toInt()
        if (readU32(headerBytes, peOff) != PE_SIGNATURE) return null

        val optOff = peOff + 24
        if (optOff + 32 > headerBytes.size) return null

        val machine = readU16(headerBytes, peOff + 4)
        val characteristics = readU16(headerBytes, peOff + 22)
        if ((characteristics and 0x2000) != 0) return null

        val magic = readU16(headerBytes, optOff)
        when (magic) {
            PE32_MAGIC -> if (machine != 0x014C) return null
            PE32_PLUS_MAGIC -> if (machine != 0x8664) return null
            else -> return null
        }

        val entryRva = readU32(headerBytes, optOff + 16)
        if (entryRva == 0L) return null

        val imageBase = when (magic) {
            PE32_MAGIC -> readU32(headerBytes, optOff + 28)
            PE32_PLUS_MAGIC -> readU64(headerBytes, optOff + 24)
            else -> return null
        }

        val sizeOfOptionalHeader = readU16(headerBytes, peOff + 20)
        val isDotNet = when (magic) {
            PE32_MAGIC -> {
                val numRvaOff = optOff + 92
                val clrOff = optOff + 208
                sizeOfOptionalHeader >= 216 &&
                    clrOff + 8 <= headerBytes.size &&
                    readU32(headerBytes, numRvaOff) > 14L &&
                    readU32(headerBytes, clrOff) != 0L &&
                    readU32(headerBytes, clrOff + 4) != 0L
            }
            PE32_PLUS_MAGIC -> {
                val numRvaOff = optOff + 108
                val clrOff = optOff + 224
                sizeOfOptionalHeader >= 232 &&
                    clrOff + 8 <= headerBytes.size &&
                    readU32(headerBytes, numRvaOff) > 14L &&
                    readU32(headerBytes, clrOff) != 0L &&
                    readU32(headerBytes, clrOff + 4) != 0L
            }
            else -> false
        }

        val entryVa = imageBase + entryRva
        val pageStart = entryVa and PAGE_MASK.inv()
        return PeEntryPage(
            entryVa = entryVa,
            pageStart = pageStart,
            pageEnd = pageStart + 4096L,
            is64Bit = (magic == PE32_PLUS_MAGIC),
            isDotNet = isDotNet,
        )
    }

    private fun readU16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun readU32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24)

    private fun readU64(b: ByteArray, off: Int): Long =
        readU32(b, off) or (readU32(b, off + 4) shl 32)
}
