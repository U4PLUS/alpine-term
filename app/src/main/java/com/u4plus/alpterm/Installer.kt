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

    fun isInstalled(context: Context): Boolean =
        File(context.filesDir, MARKER).exists() && File(context.filesDir, "usr/bin/proot").exists()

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
            unpack(context, "bootstrap", usr)
        }

        if (!File(rootfs, "etc/alpine-release").exists()) {
            progress("解压 Alpine rootfs…")
            rootfs.mkdirs()
            unpack(context, "alpine", rootfs)
        }

        progress("配置 DNS…")
        writeResolvConf(context)

        File(files, MARKER).writeText("ok")
    }

    /** Removes the extracted environment (the APK assets stay untouched). */
    fun reset(context: Context) {
        val files = context.filesDir
        File(files, MARKER).delete()
        File(files, "rootfs").deleteRecursively()
        File(files, "usr").deleteRecursively()
        File(files, "tmp").deleteRecursively()
    }

    private fun unpack(context: Context, base: String, dest: File) {
        openTar(context, base).use { input ->
            TarGzExtractor.extract(input, dest)
        }
    }

    /**
     * Packs an asset into the APK as either .tar.gz or .tar: aapt2 decompresses .gz
     * assets and drops the suffix, so the name in the APK is not predictable. The gzip
     * magic bytes tell us whether to inflate.
     */
    private fun openTar(context: Context, base: String): InputStream {
        val assets = context.assets
        val available = assets.list("")?.toSet() ?: emptySet()
        val name = listOf("$base.tar.gz", "$base.tar").firstOrNull { it in available }
            ?: throw IllegalStateException("missing asset: $base.tar(.gz)")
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
