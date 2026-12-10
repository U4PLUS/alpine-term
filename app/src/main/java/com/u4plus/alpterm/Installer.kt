package com.u4plus.alpterm

import android.content.Context
import android.content.res.AssetManager
import android.net.ConnectivityManager
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * First-run setup: unpack the PRoot bootstrap and the Alpine rootfs, then write a
 * resolv.conf that is bind-mounted into the guest.
 */
object Installer {

    private const val MARKER = ".installed-v1"
    private const val QEMU_ASSET = "qemu.bin"
    /** TUNA mirror, much faster than the default CDN from mainland China. */
    private const val TUNA_BASE = "https://mirrors.tuna.tsinghua.edu.cn/alpine"

    fun isInstalled(context: Context): Boolean =
        File(context.filesDir, MARKER).exists() && File(context.filesDir, "usr/bin/proot").exists()

    fun isQemuReady(context: Context): Boolean =
        File(context.filesDir, "qemu/bin/qemu-system-x86_64").exists()

    fun install(context: Context, progress: (String) -> Unit) {
        val files = context.filesDir
        val usr = File(files, "usr")
        val rootfs = File(files, "rootfs")
        val etc = File(files, "etc")
        val tmp = File(files, "tmp")
        tmp.mkdirs()
        etc.mkdirs()

        if (!File(usr, "bin/proot").exists()) {
            progress("解压 PRoot 运行环境…")
            usr.mkdirs()
            unpack(context, listOf("bootstrap.tar.gz", "bootstrap.tar"), usr)
        }

        if (!File(rootfs, "etc/alpine-release").exists()) {
            progress("解压 Alpine rootfs…")
            rootfs.mkdirs()
            unpack(context, listOf("alpine.tar.gz", "alpine.tar"), rootfs)
        }

        progress("配置 DNS…")
        writeResolvConf(context)

        ensureConfigured(context)

        installQemu(context, progress)

        File(files, MARKER).writeText("ok")
    }

    /** Unpacks the bundled static QEMU (binary + firmware) on first use. */
    fun installQemu(context: Context, progress: (String) -> Unit) {
        if (isQemuReady(context)) return
        progress("解压 QEMU 运行环境…")
        val dest = File(context.filesDir, "qemu")
        dest.mkdirs()
        unpack(context, listOf(QEMU_ASSET, "qemu.tar.gz", "qemu.tar"), dest)
    }

    /**
     * Applies settings that must also reach already-installed environments:
     * the TUNA apk mirror and the bind-mount target directories for /sdcard.
     */
    fun ensureConfigured(context: Context) {
        val rootfs = File(context.filesDir, "rootfs")
        if (!rootfs.isDirectory) return

        File(rootfs, "sdcard").mkdirs()
        File(rootfs, "storage/emulated/0").mkdirs()

        val release = File(rootfs, "etc/alpine-release")
        if (!release.exists()) return
        val version = release.readText().trim()
            .split('.').take(2).joinToString(".")
            .ifEmpty { return }

        val repositories = File(rootfs, "etc/apk/repositories")
        val wanted = buildString {
            append("$TUNA_BASE/v$version/main\n")
            append("$TUNA_BASE/v$version/community\n")
        }
        val current = if (repositories.exists()) repositories.readText() else ""
        if (current != wanted) repositories.writeText(wanted)
    }

    /** Removes the extracted environment (the APK assets stay untouched). */
    fun reset(context: Context) {
        val files = context.filesDir
        File(files, MARKER).delete()
        File(files, "rootfs").deleteRecursively()
        File(files, "usr").deleteRecursively()
        File(files, "tmp").deleteRecursively()
    }

    private fun unpack(context: Context, names: List<String>, dest: File) {
        openAny(context, names).use { input ->
            TarGzExtractor.extract(input, dest)
        }
    }

    /**
     * Packs an asset into the APK as either .tar.gz or .tar: aapt2 decompresses .gz
     * assets and drops the suffix, so the name in the APK is not predictable. The gzip
     * magic bytes tell us whether to inflate. QEMU is stored as qemu.bin so aapt2 keeps
     * it compressed (77 MB of binaries become ~7 MB in the APK).
     */
    private fun openAny(context: Context, names: List<String>): InputStream {
        val assets = context.assets
        val available = assets.list("")?.toSet() ?: emptySet()
        val name = names.firstOrNull { it in available }
            ?: throw IllegalStateException("missing asset: ${names.joinToString()}")
        val buffered = BufferedInputStream(assets.open(name, AssetManager.ACCESS_STREAMING), 64 * 1024)
        buffered.mark(2)
        val b0 = buffered.read()
        val b1 = buffered.read()
        buffered.reset()
        return if (b0 == 0x1f && b1 == 0x8b) GZIPInputStream(buffered, 64 * 1024) else buffered
    }

    private fun writeResolvConf(context: Context) {
        val servers = LinkedHashSet<String>()
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val props = cm.getLinkProperties(cm.activeNetwork)
            props?.dnsServers?.forEach { addr ->
                val ip = addr.hostAddress ?: return@forEach
                if (!ip.contains(':')) servers.add(ip)
            }
        } catch (_: Exception) {
        }
        if (servers.isEmpty()) {
            servers.add("1.1.1.1")
            servers.add("8.8.8.8")
        }
        val text = servers.joinToString("\n") { "nameserver $it" } + "\n"
        File(context.filesDir, "etc/resolv.conf").writeText(text)
    }
}
