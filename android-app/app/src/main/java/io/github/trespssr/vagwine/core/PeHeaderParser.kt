package io.github.trespssr.vagwine.core

import java.io.File
import java.util.Locale

data class PeEntryPage(
    val entryVa: Long,
    val pageStart: Long,
    val pageEnd: Long,
    val is64Bit: Boolean = false,
) {
    val box64NoDynarecArg: String
        get() = "0x%x-0x%x".format(Locale.US, pageStart, pageEnd)
}

object PeHeaderParser {
    private const val DOS_MAGIC = 0x5A4D
    private const val PE_SIGNATURE = 0x00004550L
    private const val PE32_MAGIC = 0x10B
    private const val PE32_PLUS_MAGIC = 0x20B
    private const val PAGE_MASK = 0xFFFL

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

        val entryVa = imageBase + entryRva
        val pageStart = entryVa and PAGE_MASK.inv()
        return PeEntryPage(
            entryVa = entryVa,
            pageStart = pageStart,
            pageEnd = pageStart + 4096L,
            is64Bit = (magic == PE32_PLUS_MAGIC),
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
