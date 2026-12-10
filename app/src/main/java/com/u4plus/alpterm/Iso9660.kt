package com.u4plus.alpterm

import java.io.File
import java.io.RandomAccessFile

/**
 * Minimal ISO9660 reader.
 *
 * We need two files out of the Alpine ISO: /boot/vmlinuz-virt and
 * /boot/initramfs-virt. The ISO's own initramfs knows how to mount the CD as boot
 * media (the netboot initramfs does not), but syslinux boots the kernel without
 * `console=ttyS0`, so nothing reaches our serial terminal. Booting with
 * -kernel/-initrd and our own cmdline is the only way to get a usable console.
 */
object Iso9660 {

    private const val SECTOR = 2048

    private class Entry(val name: String, val lba: Long, val size: Long, val dir: Boolean)

    private fun readSectors(f: RandomAccessFile, lba: Long, bytes: Long): ByteArray {
        val count = ((bytes + SECTOR - 1) / SECTOR).toInt().coerceAtLeast(1)
        val buf = ByteArray(count * SECTOR)
        f.seek(lba * SECTOR)
        f.readFully(buf)
        return buf
    }

    private fun u32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xff) or
            ((b[off + 1].toLong() and 0xff) shl 8) or
            ((b[off + 2].toLong() and 0xff) shl 16) or
            ((b[off + 3].toLong() and 0xff) shl 24)

    private fun parseDir(data: ByteArray): List<Entry> {
        val out = ArrayList<Entry>()
        var i = 0
        while (i + 33 <= data.size) {
            val len = data[i].toInt() and 0xff
            if (len == 0) {
                // Rest of the sector is padding; continue at the next sector.
                i = ((i / SECTOR) + 1) * SECTOR
                continue
            }
            if (len < 34 || i + len > data.size) {
                i += len
                continue
            }
            val lba = u32(data, i + 2)
            val size = u32(data, i + 10)
            val dir = (data[i + 25].toInt() and 0x02) != 0
            val nameLen = data[i + 32].toInt() and 0xff
            if (nameLen > 0 && i + 33 + nameLen <= data.size) {
                val raw = String(data, i + 33, nameLen, Charsets.ISO_8859_1)
                if (raw != "\u0000" && raw != "\u0001") {
                    out += Entry(raw.substringBefore(';').uppercase(), lba, size, dir)
                }
            }
            i += len
        }
        return out
    }

    private fun rootDir(f: RandomAccessFile): LongArray {
        val pvd = readSectors(f, 16, SECTOR.toLong())
        if (pvd[1] != 'C'.code.toByte() || pvd[2] != 'D'.code.toByte()) {
            throw IllegalStateException("不是 ISO9660 镜像")
        }
        return longArrayOf(u32(pvd, 156 + 2), u32(pvd, 156 + 10))
    }

    private fun entriesOf(f: RandomAccessFile, lba: Long, size: Long): List<Entry> =
        parseDir(readSectors(f, lba, size))

    /** Extracts /BOOT/<prefix>* (e.g. VMLINUZ) to [out]. */
    fun extractBootFile(iso: File, prefix: String, out: File) {
        RandomAccessFile(iso, "r").use { f ->
            val root = rootDir(f)
            // BOOT is bigger than one sector: read the whole directory.
            val boot = entriesOf(f, root[0], root[1]).firstOrNull { it.dir && it.name == "BOOT" }
                ?: throw IllegalStateException("ISO 里找不到 /BOOT")
            val all = entriesOf(f, boot.lba, boot.size)
            val file = all.firstOrNull { !it.dir && it.name.startsWith(prefix) }
                ?: throw IllegalStateException(
                    "ISO 里找不到 /BOOT/$prefix*（实际：${all.map { it.name }}）"
                )

            val tmp = File(out.path + ".part")
            out.parentFile?.mkdirs()
            tmp.outputStream().use { os ->
                f.seek(file.lba * SECTOR)
                var remaining = file.size
                val buf = ByteArray(1 shl 20)
                while (remaining > 0) {
                    val want = minOf(buf.size.toLong(), remaining).toInt()
                    val n = f.read(buf, 0, want)
                    if (n <= 0) break
                    os.write(buf, 0, n)
                    remaining -= n
                }
            }
            if (out.exists()) out.delete()
            if (!tmp.renameTo(out)) throw IllegalStateException("无法写入 ${out.name}")
        }
    }
}
