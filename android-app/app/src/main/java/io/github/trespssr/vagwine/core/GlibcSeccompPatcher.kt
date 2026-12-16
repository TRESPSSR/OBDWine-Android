package io.github.trespssr.vagwine.core

import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Patches direct AArch64 `svc #0` traps in Debian Bookworm glibc/ld.so that Android's
 * `arm64_app_filter` seccomp policy kills with `SIGSYS` inside unprivileged app UIDs,
 * and redirects `libc.so.6`'s `accept()` (`__NR_accept = 202`) prologue to `accept4()`
 * (`__NR_accept4 = 242`, allowed by Android seccomp) with `flags = 0`.
 */
object GlibcSeccompPatcher {
    const val SVC_ZERO_INSN: Int = 0xd4000001.toInt()
    const val MOV_X0_NEG_ENOSYS: Int = 0x928004a0.toInt()
    const val MOV_X3_XZR: Int = 0xaa1f03e3.toInt()
    const val RET_INSN: Int = 0xd65f03c0.toInt()

    private val BLOCKED_DIRECT_SYSCALLS = setOf(
        99,  // set_robust_list
        194, // shmget
        195, // shmctl
        196, // shmat
        197, // shmdt
        288, // pkey_mprotect
        289, // pkey_alloc
        290, // pkey_free
        293, // rseq
    )

    private const val STAMP_REL_PATH = "opt/vagwine-shims/.glibc-seccomp-v1.stamp"

    data class PatchReport(
        val ldPatchedSites: Int,
        val libcPatchedSites: Int,
        val acceptRedirected: Boolean,
        val skippedByStamp: Boolean,
    )

    fun ensureRootfsPatched(
        rootfs: File,
        onLog: ((String) -> Unit)? = null,
    ): PatchReport {
        val ldFile = resolveRootfsTarget(
            rootfs,
            listOf(
                "lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
                "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
            ),
        )
        val libcFile = resolveRootfsTarget(
            rootfs,
            listOf(
                "lib/aarch64-linux-gnu/libc.so.6",
                "usr/lib/aarch64-linux-gnu/libc.so.6",
            ),
        )
        if (ldFile == null || libcFile == null) {
            return PatchReport(0, 0, acceptRedirected = false, skippedByStamp = false)
        }

        val stampFile = File(rootfs, STAMP_REL_PATH)
        val currentStamp = buildStamp(ldFile, libcFile)
        if (stampFile.isFile && runCatching { stampFile.readText(Charsets.UTF_8) }.getOrNull() == currentStamp) {
            return PatchReport(0, 0, acceptRedirected = false, skippedByStamp = true)
        }

        val ldBytes = ldFile.readBytes()
        val ldCount = patchBlockedSyscallsInPlace(ldBytes)
        if (ldCount > 0) {
            writeExecutableAtomically(ldFile, ldBytes)
        }

        val libcBytes = libcFile.readBytes()
        val libcCount = patchBlockedSyscallsInPlace(libcBytes)
        val acceptChanged = patchAcceptToAccept4InPlace(libcBytes)
        if (libcCount > 0 || acceptChanged) {
            writeExecutableAtomically(libcFile, libcBytes)
        }

        stampFile.parentFile?.mkdirs()
        stampFile.writeText(buildStamp(ldFile, libcFile), Charsets.UTF_8)

        onLog?.invoke(
            "[glibc] Patched Android seccomp traps: ld=$ldCount, libc=$libcCount, accept->accept4=$acceptChanged",
        )
        return PatchReport(
            ldPatchedSites = ldCount,
            libcPatchedSites = libcCount,
            acceptRedirected = acceptChanged,
            skippedByStamp = false,
        )
    }

    fun patchBlockedSyscallsInPlace(elf: ByteArray): Int {
        if (!isElf64Aarch64(elf)) return 0
        val ePhoff = readU64(elf, 32)
        val ePhentsize = readU16(elf, 54)
        val ePhnum = readU16(elf, 56)
        if (ePhentsize < 56 || ePhoff < 64L || ePhoff + ePhnum.toLong() * ePhentsize > elf.size) {
            return 0
        }

        var patched = 0
        for (i in 0 until ePhnum) {
            val ph = (ePhoff + i.toLong() * ePhentsize).toInt()
            val pType = readI32(elf, ph)
            val pFlags = readI32(elf, ph + 4)
            if (pType != 1 || (pFlags and 1) == 0) continue

            val pOffset = readU64(elf, ph + 8)
            val pFilesz = readU64(elf, ph + 32)
            if (pOffset < 0L || pFilesz < 4L || pOffset >= elf.size) continue

            val segStart = pOffset.toInt()
            val segEnd = minOf(elf.size.toLong(), pOffset + pFilesz).toInt()
            var pos = segStart
            while (pos + 4 <= segEnd) {
                if (readI32(elf, pos) == SVC_ZERO_INSN) {
                    var matchedBlocked = false
                    for (back in 1..12) {
                        val prevPos = pos - back * 4
                        if (prevPos < segStart) break
                        val prev = readI32(elf, prevPos)
                        if (prev == SVC_ZERO_INSN || prev == RET_INSN || prev == MOV_X0_NEG_ENOSYS) break
                        val masked = prev and 0xffe0001fL.toInt()
                        if (masked == 0xd2800008L.toInt() || masked == 0x52800008L.toInt()) {
                            val nr = (prev ushr 5) and 0xffff
                            if (nr in BLOCKED_DIRECT_SYSCALLS) {
                                matchedBlocked = true
                            }
                            break
                        }
                    }
                    if (matchedBlocked) {
                        writeI32(elf, pos, MOV_X0_NEG_ENOSYS)
                        patched++
                    }
                }
                pos += 4
            }
        }
        return patched
    }

    fun patchAcceptToAccept4InPlace(elf: ByteArray): Boolean {
        if (!isElf64Aarch64(elf)) return false
        val eShoff = readU64(elf, 40)
        val eShentsize = readU16(elf, 58)
        val eShnum = readU16(elf, 60)
        if (eShentsize < 64 || eShoff < 64L || eShoff + eShnum.toLong() * eShentsize > elf.size) {
            return false
        }

        var acceptAddr = -1L
        var accept4Addr = -1L
        for (i in 0 until eShnum) {
            val sh = (eShoff + i.toLong() * eShentsize).toInt()
            val shType = readI32(elf, sh + 4)
            if (shType != 11) continue // SHT_DYNSYM

            val symOff = readU64(elf, sh + 24)
            val symSize = readU64(elf, sh + 32)
            val symLink = readI32(elf, sh + 40)
            val symEntsize = readU64(elf, sh + 56)
            if (symEntsize < 24L || symOff < 0L || symOff + symSize > elf.size) continue
            if (symLink < 0 || symLink >= eShnum) continue

            val strSh = (eShoff + symLink.toLong() * eShentsize).toInt()
            val strOff = readU64(elf, strSh + 24)
            val strSize = readU64(elf, strSh + 32)
            if (strOff < 0L || strOff + strSize > elf.size) continue

            val count = (symSize / symEntsize).toInt()
            for (s in 0 until count) {
                val ent = (symOff + s.toLong() * symEntsize).toInt()
                val stName = readI32(elf, ent).toLong() and 0xffffffffL
                val stInfo = elf[ent + 4].toInt() and 0x0f
                val stShndx = readU16(elf, ent + 6)
                val stValue = readU64(elf, ent + 8)
                if (stShndx == 0 || stValue <= 0L || (stInfo != 2 && stInfo != 10)) continue
                if (stName >= strSize) continue
                val name = readCString(elf, (strOff + stName).toInt(), (strOff + strSize).toInt())
                when (name) {
                    "accept" -> acceptAddr = stValue
                    "accept4" -> accept4Addr = stValue
                }
            }
            if (acceptAddr >= 0L && accept4Addr >= 0L) break
        }

        if (acceptAddr < 0L || accept4Addr < 0L) return false
        val acceptFileOff = vaddrToFileOffset(elf, acceptAddr) ?: return false
        if (acceptFileOff < 0 || acceptFileOff + 8 > elf.size) return false

        val deltaBytes = accept4Addr - (acceptAddr + 4L)
        if ((deltaBytes and 3L) != 0L) return false
        val deltaWords = deltaBytes shr 2
        if (deltaWords < -(1L shl 25) || deltaWords >= (1L shl 25)) return false

        val branchInsn = 0x14000000 or (deltaWords.toInt() and 0x03ffffff)
        if (readI32(elf, acceptFileOff) == MOV_X3_XZR &&
            readI32(elf, acceptFileOff + 4) == branchInsn
        ) {
            return false
        }

        writeI32(elf, acceptFileOff, MOV_X3_XZR)
        writeI32(elf, acceptFileOff + 4, branchInsn)
        return true
    }

    private fun resolveRootfsTarget(rootfs: File, candidates: List<String>): File? {
        for (rel in candidates) {
            val f = File(rootfs, rel)
            if (!f.exists() && !Files.isSymbolicLink(f.toPath())) continue
            val resolved = followRootfsSymlink(rootfs, f.toPath())
            if (resolved != null && resolved.isFile) return resolved
        }
        return null
    }

    private fun followRootfsSymlink(rootfs: File, start: Path): File? {
        var cur = start.toAbsolutePath().normalize()
        val rootPath = rootfs.toPath().toAbsolutePath().normalize()
        repeat(8) {
            if (!Files.isSymbolicLink(cur)) {
                return cur.toFile()
            }
            val linkTarget = Files.readSymbolicLink(cur)
            cur = if (linkTarget.isAbsolute) {
                rootPath.resolve(linkTarget.toString().trimStart('/')).normalize()
            } else {
                cur.parent.resolve(linkTarget).normalize()
            }
        }
        return null
    }

    private fun writeExecutableAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: error("Missing parent for ${target.absolutePath}")
        val tmp = File(parent, "${target.name}.vcds-tmp")
        tmp.writeBytes(bytes)
        tmp.setReadable(true, false)
        tmp.setWritable(true, true)
        tmp.setExecutable(true, false)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            target.setReadable(true, false)
            target.setWritable(true, true)
            target.setExecutable(true, false)
            tmp.delete()
        }
    }

    private fun buildStamp(ldFile: File, libcFile: File): String =
        "v1:${ldFile.length()}:${ldFile.lastModified()}:${libcFile.length()}:${libcFile.lastModified()}"

    private fun isElf64Aarch64(elf: ByteArray): Boolean {
        if (elf.size < 64) return false
        if (elf[0] != 0x7f.toByte() ||
            elf[1] != 'E'.code.toByte() ||
            elf[2] != 'L'.code.toByte() ||
            elf[3] != 'F'.code.toByte()
        ) {
            return false
        }
        if (elf[4].toInt() != 2 || elf[5].toInt() != 1) return false // ELF64, little-endian
        return readU16(elf, 18) == 183 // EM_AARCH64
    }

    private fun vaddrToFileOffset(elf: ByteArray, vaddr: Long): Int? {
        val ePhoff = readU64(elf, 32)
        val ePhentsize = readU16(elf, 54)
        val ePhnum = readU16(elf, 56)
        if (ePhentsize < 56 || ePhoff < 64L || ePhoff + ePhnum.toLong() * ePhentsize > elf.size) {
            return null
        }
        for (i in 0 until ePhnum) {
            val ph = (ePhoff + i.toLong() * ePhentsize).toInt()
            if (readI32(elf, ph) != 1) continue
            val pOffset = readU64(elf, ph + 8)
            val pVaddr = readU64(elf, ph + 16)
            val pFilesz = readU64(elf, ph + 32)
            if (vaddr >= pVaddr && vaddr < pVaddr + pFilesz) {
                val off = pOffset + (vaddr - pVaddr)
                if (off >= 0L && off < elf.size) return off.toInt()
            }
        }
        return null
    }

    private fun readCString(buf: ByteArray, start: Int, limit: Int): String {
        var end = start
        while (end < limit && buf[end] != 0.toByte()) end++
        return String(buf, start, end - start, Charsets.UTF_8)
    }

    private fun readU16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

    private fun readI32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or
            ((b[off + 1].toInt() and 0xff) shl 8) or
            ((b[off + 2].toInt() and 0xff) shl 16) or
            ((b[off + 3].toInt() and 0xff) shl 24)

    private fun readU64(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = v or ((b[off + i].toLong() and 0xffL) shl (i * 8))
        }
        return v
    }

    private fun writeI32(b: ByteArray, off: Int, value: Int) {
        b[off] = (value and 0xff).toByte()
        b[off + 1] = ((value ushr 8) and 0xff).toByte()
        b[off + 2] = ((value ushr 16) and 0xff).toByte()
        b[off + 3] = ((value ushr 24) and 0xff).toByte()
    }
}
