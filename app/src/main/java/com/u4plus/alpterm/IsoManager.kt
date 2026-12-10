package com.u4plus.alpterm

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Resolves and downloads the latest Alpine virt ISO.
 *
 * The ISO is the installation medium only: once the guest has been installed to the
 * virtual disk the app removes it again, so the 70 MB file does not stay on the phone.
 */
object IsoManager {

    private const val TAG = "IsoManager"
    private const val USER_AGENT = "alpine-term"

    private val MIRRORS = listOf(
        "https://mirrors.tuna.tsinghua.edu.cn/alpine/latest-stable/releases/x86_64",
        "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/x86_64"
    )

    data class Release(
        val version: String,
        val size: Long,
        val sha256: String,
        val base: String,
        val file: String
    )

    fun isoFile(context: Context): File = File(context.filesDir, "iso/alpine-virt.iso")

    fun hasIso(context: Context): Boolean =
        isoFile(context).let { it.isFile && it.length() > 1_000_000 }

    fun deleteIso(context: Context) {
        isoFile(context).delete()
        File(context.filesDir, "iso/alpine-virt.iso.part").delete()
    }

    fun kernelFile(context: Context): File = File(context.filesDir, "iso/vmlinuz")

    fun initrdFile(context: Context): File = File(context.filesDir, "iso/initramfs")

    fun hasBootFiles(context: Context): Boolean =
        kernelFile(context).let { it.isFile && it.length() > 1_000_000 } &&
            initrdFile(context).let { it.isFile && it.length() > 1_000_000 }

    /**
     * Pulls /boot/vmlinuz-virt and /boot/initramfs-virt out of the ISO. The ISO's own
     * initramfs is the one that can mount the CD as boot media, and -kernel lets us
     * pass `console=ttyS0` — without it syslinux boots the guest with no serial log.
     */
    fun ensureBootFiles(context: Context) {
        if (hasBootFiles(context)) return
        val iso = isoFile(context)
        if (!iso.isFile) throw IOException("安装镜像不存在")
        Iso9660.extractBootFile(iso, "VMLINUZ", kernelFile(context))
        Iso9660.extractBootFile(iso, "INITRAMFS", initrdFile(context))
        Log.i(
            TAG,
            "extracted kernel=${kernelFile(context).length()} initrd=${initrdFile(context).length()}"
        )
    }

    /** Reads latest-releases.yaml from the first mirror that answers. */
    fun resolve(): Release {
        var last: Throwable? = null
        for (base in MIRRORS) {
            try {
                val yaml = httpText("$base/latest-releases.yaml")
                parseVirt(yaml, base)?.let { return it }
                last = IOException("no alpine-virt entry on $base")
            } catch (t: Throwable) {
                Log.w(TAG, "mirror failed: $base", t)
                last = t
            }
        }
        throw IOException("无法获取 Alpine 版本信息", last)
    }

    fun download(context: Context, release: Release, progress: (Int) -> Unit): File {
        val dir = File(context.filesDir, "iso").apply { mkdirs() }
        val part = File(dir, "alpine-virt.iso.part")
        val target = isoFile(context)
        part.delete()

        val url = "${release.base}/${release.file}"
        Log.i(TAG, "downloading $url")
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 60000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val total = if (release.size > 0) release.size else conn.contentLengthLong
            conn.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(128 * 1024)
                    var done = 0L
                    var lastPercent = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val percent = (done * 100 / total).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                progress(percent)
                            }
                        }
                    }
                }
            }
            if (total > 0 && part.length() != total) {
                throw IOException("下载不完整：${part.length()} / $total")
            }
        } finally {
            conn.disconnect()
        }

        if (!sha256(part).equals(release.sha256, ignoreCase = true)) {
            part.delete()
            throw IOException("SHA256 校验失败，文件可能不完整")
        }
        target.delete()
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        ensureBootFiles(context)
        return target
    }

    private fun httpText(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 20000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * latest-releases.yaml is a list of "flavor" blocks. Only the handful of scalar keys
     * we need are read, so a full YAML parser is not necessary.
     */
    private fun parseVirt(yaml: String, base: String): Release? {
        var fields = HashMap<String, String>()

        fun toRelease(): Release? {
            if (fields["flavor"] != "alpine-virt") return null
            val file = fields["file"] ?: return null
            val sha = fields["sha256"] ?: return null
            val version = fields["version"] ?: return null
            return Release(
                version = version,
                size = fields["size"]?.toLongOrNull() ?: 0L,
                sha256 = sha,
                base = base,
                file = file
            )
        }

        for (raw in yaml.lineSequence()) {
            val line = raw.trim()
            if (line == "-" || line.startsWith("- ")) {
                toRelease()?.let { return it }
                fields = HashMap()
                continue
            }
            val key = when {
                line.startsWith("version:") -> "version"
                line.startsWith("flavor:") -> "flavor"
                line.startsWith("file:") -> "file"
                line.startsWith("sha256:") -> "sha256"
                line.startsWith("size:") -> "size"
                else -> null
            } ?: continue
            fields[key] = line.substringAfter(':').trim().trim('"', '\'')
        }
        return toRelease()
    }
}
