package io.github.trespssr.vagwine.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GlibcSeccompPatcherTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun patchesBlockedSyscallsInLdAndLibcIdempotently() {
        val nop = 0xd503201fL.toInt()
        val ldInsns = listOf(
            movX8Imm(99), nop, nop, nop, nop, nop, nop, GlibcSeccompPatcher.SVC_ZERO_INSN, // set_robust_list (back=7)
            movX8Imm(293), nop, nop, GlibcSeccompPatcher.SVC_ZERO_INSN, // rseq (back=3)
            movX8Imm(222), GlibcSeccompPatcher.SVC_ZERO_INSN, // mmap (allowed)
        )
        val ldElf = buildMinimalAarch64Elf(codeOffset = 0x1000, codeVaddr = 0x1000L, codeInsns = ldInsns)

        assertEquals(2, GlibcSeccompPatcher.patchBlockedSyscallsInPlace(ldElf))
        assertEquals(GlibcSeccompPatcher.MOV_X0_NEG_ENOSYS, readI32(ldElf, 0x1000 + 7 * 4))
        assertEquals(GlibcSeccompPatcher.MOV_X0_NEG_ENOSYS, readI32(ldElf, 0x1000 + 11 * 4))
        assertEquals(GlibcSeccompPatcher.SVC_ZERO_INSN, readI32(ldElf, 0x1000 + 13 * 4))

        val ldSnapshot = ldElf.copyOf()
        assertEquals(0, GlibcSeccompPatcher.patchBlockedSyscallsInPlace(ldElf))
        assertArrayEquals(ldSnapshot, ldElf)

        val blockedLibcNrs = listOf(99, 194, 195, 196, 197, 288, 289, 290, 293)
        val libcInsns = mutableListOf<Int>()
        for ((idx, nr) in blockedLibcNrs.withIndex()) {
            libcInsns += if (idx % 2 == 0) movX8Imm(nr) else movW8Imm(nr)
            libcInsns += nop
            libcInsns += GlibcSeccompPatcher.SVC_ZERO_INSN
        }
        libcInsns += movX8Imm(242) // accept4 (allowed)
        libcInsns += GlibcSeccompPatcher.SVC_ZERO_INSN
        val libcElf = buildMinimalAarch64Elf(codeOffset = 0x1000, codeVaddr = 0x1000L, codeInsns = libcInsns)

        assertEquals(blockedLibcNrs.size, GlibcSeccompPatcher.patchBlockedSyscallsInPlace(libcElf))
        for (idx in blockedLibcNrs.indices) {
            assertEquals(GlibcSeccompPatcher.MOV_X0_NEG_ENOSYS, readI32(libcElf, 0x1000 + idx * 12 + 8))
        }
        assertEquals(
            GlibcSeccompPatcher.SVC_ZERO_INSN,
            readI32(libcElf, 0x1000 + (libcInsns.size - 1) * 4),
        )
        assertEquals(0, GlibcSeccompPatcher.patchBlockedSyscallsInPlace(libcElf))
    }

    @Test
    fun redirectsAcceptToAccept4AtRealBookwormDistance() {
        val codeOffset = 0x1000
        val codeVaddr = 0xed000L
        val acceptVaddr = 0xedf30L
        val accept4Vaddr = 0xee9d0L
        val insnCount = 0x3000 / 4
        val nop = 0xd503201fL.toInt()
        val insns = MutableList(insnCount) { nop }
        // Place accept's original SVC #202 prologue at 0xedf30 + 4 just to confirm rewrite at 0xedf30
        val acceptIndex = ((acceptVaddr - codeVaddr) / 4L).toInt()
        insns[acceptIndex] = movX8Imm(202)
        insns[acceptIndex + 1] = GlibcSeccompPatcher.SVC_ZERO_INSN

        val elf = buildMinimalAarch64Elf(
            codeOffset = codeOffset,
            codeVaddr = codeVaddr,
            codeInsns = insns,
            symbols = listOf("accept" to acceptVaddr, "accept4" to accept4Vaddr),
        )

        assertTrue(GlibcSeccompPatcher.patchAcceptToAccept4InPlace(elf))
        val acceptFileOff = codeOffset + (acceptVaddr - codeVaddr).toInt()
        assertEquals(GlibcSeccompPatcher.MOV_X3_XZR, readI32(elf, acceptFileOff))
        assertEquals(0x140002a7, readI32(elf, acceptFileOff + 4))

        val snapshot = elf.copyOf()
        assertFalse(GlibcSeccompPatcher.patchAcceptToAccept4InPlace(elf))
        assertArrayEquals(snapshot, elf)
    }

    @Test
    fun ensureRootfsPatchedWritesStampAndSkipsSecondPass() {
        val rootfs = tempFolder.newFolder("rootfs")
        val libDir = File(rootfs, "lib/aarch64-linux-gnu").apply { mkdirs() }

        val nop = 0xd503201fL.toInt()
        val ldElf = buildMinimalAarch64Elf(
            codeOffset = 0x1000,
            codeVaddr = 0x1000L,
            codeInsns = listOf(
                movX8Imm(99), nop, GlibcSeccompPatcher.SVC_ZERO_INSN,
                movX8Imm(293), GlibcSeccompPatcher.SVC_ZERO_INSN,
            ),
        )
        val libcInsns = MutableList(0x400) { nop }
        libcInsns[0x40] = movX8Imm(293)
        libcInsns[0x41] = GlibcSeccompPatcher.SVC_ZERO_INSN
        val libcElf = buildMinimalAarch64Elf(
            codeOffset = 0x1000,
            codeVaddr = 0x1000L,
            codeInsns = libcInsns,
            symbols = listOf("accept" to 0x1200L, "accept4" to 0x1400L),
        )

        val ldFile = File(libDir, "ld-linux-aarch64.so.1").apply { writeBytes(ldElf) }
        val libcFile = File(libDir, "libc.so.6").apply { writeBytes(libcElf) }

        val logs = mutableListOf<String>()
        val first = GlibcSeccompPatcher.ensureRootfsPatched(rootfs) { logs += it }
        assertFalse(first.skippedByStamp)
        assertEquals(2, first.ldPatchedSites)
        assertEquals(1, first.libcPatchedSites)
        assertTrue(first.acceptRedirected)
        assertTrue(ldFile.canExecute())
        assertTrue(libcFile.canExecute())
        assertTrue(File(rootfs, "opt/vagwine-shims/.glibc-seccomp-v1.stamp").isFile)
        assertEquals(1, logs.size)

        val second = GlibcSeccompPatcher.ensureRootfsPatched(rootfs) { logs += it }
        assertTrue(second.skippedByStamp)
        assertEquals(0, second.ldPatchedSites)
        assertEquals(0, second.libcPatchedSites)
        assertFalse(second.acceptRedirected)
        assertEquals(1, logs.size)
    }

    private fun movX8Imm(nr: Int): Int = (0xd2800008L.toInt()) or ((nr and 0xffff) shl 5)

    private fun movW8Imm(nr: Int): Int = (0x52800008L.toInt()) or ((nr and 0xffff) shl 5)

    private fun readI32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or
            ((b[off + 1].toInt() and 0xff) shl 8) or
            ((b[off + 2].toInt() and 0xff) shl 16) or
            ((b[off + 3].toInt() and 0xff) shl 24)

    private fun buildMinimalAarch64Elf(
        codeOffset: Int,
        codeVaddr: Long,
        codeInsns: List<Int>,
        symbols: List<Pair<String, Long>> = emptyList(),
    ): ByteArray {
        val codeSize = codeInsns.size * 4
        val strBytes = mutableListOf<Byte>(0)
        val symRecords = mutableListOf<ByteArray>()
        // Null symbol entry (index 0)
        symRecords += ByteArray(24)
        for ((name, vaddr) in symbols) {
            val nameOff = strBytes.size
            strBytes.addAll(name.toByteArray(Charsets.UTF_8).toList())
            strBytes.add(0)
            val ent = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            ent.putInt(nameOff)
            ent.put(0x12.toByte()) // STB_GLOBAL | STT_FUNC
            ent.put(0.toByte())
            ent.putShort(1.toShort()) // non-zero shndx
            ent.putLong(vaddr)
            ent.putLong(16L)
            symRecords += ent.array()
        }

        val strOff = codeOffset + codeSize
        val strAligned = (strOff + strBytes.size + 7) and -8
        val symSize = symRecords.size * 24
        val shOff = (strAligned + symSize + 7) and -8
        val hasSymbols = symbols.isNotEmpty()
        val shNum = if (hasSymbols) 3 else 0
        val totalSize = maxOf(codeOffset + codeSize, shOff + shNum * 64)

        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        // ELF64 header
        buf.put(0, 0x7f.toByte())
        buf.put(1, 'E'.code.toByte())
        buf.put(2, 'L'.code.toByte())
        buf.put(3, 'F'.code.toByte())
        buf.put(4, 2.toByte()) // ELFCLASS64
        buf.put(5, 1.toByte()) // ELFDATA2LSB
        buf.put(6, 1.toByte())
        buf.putShort(16, 3.toShort()) // ET_DYN
        buf.putShort(18, 183.toShort()) // EM_AARCH64
        buf.putInt(20, 1)
        buf.putLong(32, 64L) // e_phoff
        buf.putLong(40, if (hasSymbols) shOff.toLong() else 0L) // e_shoff
        buf.putShort(52, 64.toShort()) // e_ehsize
        buf.putShort(54, 56.toShort()) // e_phentsize
        buf.putShort(56, 1.toShort()) // e_phnum
        buf.putShort(58, 64.toShort()) // e_shentsize
        buf.putShort(60, shNum.toShort()) // e_shnum

        // 1 PT_LOAD (PF_R | PF_X)
        buf.position(64)
        buf.putInt(1) // PT_LOAD
        buf.putInt(5) // PF_R | PF_X
        buf.putLong(codeOffset.toLong())
        buf.putLong(codeVaddr)
        buf.putLong(codeVaddr)
        buf.putLong(codeSize.toLong())
        buf.putLong(codeSize.toLong())
        buf.putLong(0x4000L)

        // Code section
        buf.position(codeOffset)
        for (insn in codeInsns) {
            buf.putInt(insn)
        }

        if (hasSymbols) {
            buf.position(strOff)
            buf.put(strBytes.toByteArray())

            buf.position(strAligned)
            for (rec in symRecords) {
                buf.put(rec)
            }

            // Section 0: SHT_NULL
            buf.position(shOff)
            buf.put(ByteArray(64))

            // Section 1: SHT_STRTAB (type=3)
            buf.position(shOff + 64)
            buf.putInt(0)
            buf.putInt(3)
            buf.putLong(0L)
            buf.putLong(0L)
            buf.putLong(strOff.toLong())
            buf.putLong(strBytes.size.toLong())
            buf.putInt(0)
            buf.putInt(0)
            buf.putLong(1L)
            buf.putLong(0L)

            // Section 2: SHT_DYNSYM (type=11), sh_link = 1
            buf.position(shOff + 128)
            buf.putInt(0)
            buf.putInt(11)
            buf.putLong(0L)
            buf.putLong(0L)
            buf.putLong(strAligned.toLong())
            buf.putLong(symSize.toLong())
            buf.putInt(1) // sh_link -> strtab
            buf.putInt(1)
            buf.putLong(8L)
            buf.putLong(24L)
        }

        return buf.array()
    }
}
