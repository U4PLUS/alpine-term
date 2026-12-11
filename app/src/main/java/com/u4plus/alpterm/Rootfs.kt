package com.u4plus.alpterm

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream

/**
 * The aarch64 flavor boots a prebuilt ext4 image instead of running the Alpine
 * installer: the root filesystem is baked in the APK, so the guest is usable the
 * moment the image is unpacked.
 *
 * The image ships gzipped (rootfs.bin). Writing 8 GB of zeros to the phone's flash
 * would take a minute and waste the space, so zero chunks are skipped and the file
 * stays sparse; qemu-img convert then only materialises the used blocks.
 */
object Rootfs {

    private const val STAMP = "1"
    /** Size of the ext4 image baked into the APK; matches QemuSettings.DEFAULT_DISK_GB. */
    private const val IMAGE_GB = 8

    fun bootDir(context: Context): File = File(context.filesDir, "boot")

    fun kernelFile(context: Context): File = File(bootDir(context), "vmlinuz")

    fun initrdFile(context: Context): File = File(bootDir(context), "initramfs")

    private fun stampFile(context: Context): File = File(bootDir(context), ".version")

    private fun stampMatches(context: Context): Boolean {
        val stamp = stampFile(context)
        return stamp.isFile && runCatching { stamp.readText().trim() }.getOrNull() == STAMP
    }

    private fun copyAsset(context: Context, asset: String, dest: File) {
        dest.parentFile?.mkdirs()
        context.assets.open(asset).use { input ->
            dest.outputStream().use { out -> input.copyTo(out, 1 shl 16) }
        }
    }

    /** Copies the kernel/initramfs out of the APK once per asset version. */
    fun ensureBootFiles(context: Context) {
        if (stampMatches(context) && kernelFile(context).length() > 1_000_000) return
        copyAsset(context, "vmlinuz.bin", kernelFile(context))
        copyAsset(context, "initramfs.bin", initrdFile(context))
        stampFile(context).writeText("$STAMP\n")
        Logs.i(
            context,
            "rootfs",
            "boot files kernel=${kernelFile(context).length()} initrd=${initrdFile(context).length()}"
        )
    }

    /**
     * Makes sure the qcow2 disk exists, unpacking the bundled image the first time.
     * An existing disk is only ever grown, never recreated: it holds the user's data.
     */
    fun prepare(context: Context, progress: (String) -> Unit) {
        ensureBootFiles(context)
        val disk = QemuLauncher.diskFile(context)
        if (disk.isFile && disk.length() > 0) {
            grow(context)
            return
        }
        disk.parentFile?.mkdirs()
        val raw = File(context.filesDir, "vm/rootfs.raw")
        progress("正在展开根文件系统（首次启动约一分钟）…")
        writeSparse(context, raw)
        progress("正在转换磁盘镜像…")
        val img = File(context.filesDir, "qemu/bin/qemu-img")
        if (!img.isFile) throw IllegalStateException("qemu-img 缺失，QEMU 未正确解压")
        val (code, output) = runTool(
            img.absolutePath, "convert", "-O", "qcow2", raw.absolutePath, disk.absolutePath
        )
        raw.delete()
        if (code != 0 || !disk.isFile) throw IllegalStateException("生成磁盘失败：$output")
        Logs.i(context, "rootfs", "disk ready ${disk.length()} bytes")
        grow(context)
    }

    /** Applies a larger disk size from the settings page (ext4 needs resize2fs in the guest). */
    private fun grow(context: Context) {
        val want = QemuSettings.diskGb(context)
        if (want <= IMAGE_GB) return
        val disk = QemuLauncher.diskFile(context)
        val img = File(context.filesDir, "qemu/bin/qemu-img")
        val (code, output) = runTool(
            img.absolutePath, "resize", disk.absolutePath, "${want}G"
        )
        if (code == 0) {
            Logs.i(context, "rootfs", "disk resized to ${want}GB")
        } else {
            Logs.w(context, "rootfs", "resize failed: $output")
        }
    }

    private fun writeSparse(context: Context, raw: File) {
        val buf = ByteArray(1 shl 20)
        raw.delete()
        GZIPInputStream(
            BufferedInputStream(context.assets.open("rootfs.bin"), 1 shl 16), 1 shl 16
        ).use { gz ->
            RandomAccessFile(raw, "rw").use { out ->
                var pos = 0L
                while (true) {
                    var filled = 0
                    while (filled < buf.size) {
                        val n = gz.read(buf, filled, buf.size - filled)
                        if (n < 0) break
                        filled += n
                    }
                    if (filled <= 0) break
                    if (isZero(buf, filled)) {
                        // Leave a hole: the file stays sparse on ext4/f2fs.
                        pos += filled
                        out.seek(pos)
                    } else {
                        out.seek(pos)
                        out.write(buf, 0, filled)
                        pos += filled
                    }
                }
                out.setLength(pos)
            }
        }
    }

    private fun isZero(buf: ByteArray, len: Int): Boolean {
        var i = 0
        while (i + 8 <= len) {
            if (buf[i] != 0.toByte() || buf[i + 1] != 0.toByte() ||
                buf[i + 2] != 0.toByte() || buf[i + 3] != 0.toByte() ||
                buf[i + 4] != 0.toByte() || buf[i + 5] != 0.toByte() ||
                buf[i + 6] != 0.toByte() || buf[i + 7] != 0.toByte()
            ) return false
            i += 8
        }
        while (i < len) {
            if (buf[i] != 0.toByte()) return false
            i++
        }
        return true
    }

    private fun runTool(vararg cmd: String): Pair<Int, String> {
        val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        return proc.waitFor() to output
    }
}
