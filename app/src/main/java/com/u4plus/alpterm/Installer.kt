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
    /** Must be bumped whenever the bundled qemu.bin changes: the extracted copy is
     *  only reused when this matches, otherwise filesDir/qemu is wiped and redone. */
    private const val QEMU_VERSION = "11.1.4-r2"
    /** The aarch64 flavor bundles a different emulator, so it needs its own stamp. */
    private const val QEMU_VERSION_A64 = "11.1.4-r2-a64"
    /** TUNA mirror, much faster than the default CDN from mainland China. */
    private const val TUNA_BASE = "https://mirrors.tuna.tsinghua.edu.cn/alpine"

    fun isInstalled(context: Context): Boolean {
        // The QEMU flavor has no container: it is ready as soon as the app starts.
        if (!BuildConfig.WITH_PROOT) return true
        return File(context.filesDir, MARKER).exists() &&
            File(context.filesDir, "usr/bin/proot").exists()
    }

    /**
     * A previously extracted QEMU is only reused when its stamp matches the build
     * bundled in this APK. Without the stamp check, upgrading from a release that
     * shipped an older binary silently keeps running that old binary: 0.1.5's QEMU
     * had no user-mode networking, so every -netdev user start exited with code 1
     * even though 0.1.7 contained a fixed one.
     */
    private fun qemuStamp(context: Context): File = File(context.filesDir, "qemu/.version")

    private fun qemuWantedVersion(): String =
        if (BuildConfig.ROOTFS_MODE) QEMU_VERSION_A64 else QEMU_VERSION

    private fun qemuStampMatches(context: Context): Boolean {
        val stamp = qemuStamp(context)
        return stamp.isFile && runCatching { stamp.readText().trim() }.getOrNull() == qemuWantedVersion()
    }

    /** Name of the system emulator bundled in this build (x86_64 or aarch64 guest). */
    val qemuSystemName: String =
        if (BuildConfig.ROOTFS_MODE) "qemu-system-aarch64" else "qemu-system-x86_64"

    fun qemuSystemFile(context: Context): File =
        File(context.filesDir, "qemu/bin/$qemuSystemName")

    fun isQemuReady(context: Context): Boolean =
        BuildConfig.WITH_QEMU &&
            qemuSystemFile(context).exists() &&
            qemuStampMatches(context)

    /** Version of the extracted QEMU, for logs; null when nothing usable is there. */
    fun qemuInstalledVersion(context: Context): String? {
        if (!BuildConfig.WITH_QEMU) return null
        if (!qemuSystemFile(context).exists()) return null
        val stamp = qemuStamp(context)
        return runCatching { stamp.readText().trim() }.getOrNull() ?: "(unstamped)"
    }

    fun install(context: Context, progress: (String) -> Unit) {
        val files = context.filesDir
        val usr = File(files, "usr")
        val rootfs = File(files, "rootfs")
        val etc = File(files, "etc")
        val tmp = File(files, "tmp")
        tmp.mkdirs()
        etc.mkdirs()

        if (BuildConfig.WITH_PROOT) {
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
        }

        installQemu(context, progress)

        File(files, MARKER).writeText("ok")
    }

    /** Unpacks the bundled static QEMU (binary + firmware), replacing any older copy. */
    fun installQemu(context: Context, progress: (String) -> Unit) {
        if (!BuildConfig.WITH_QEMU) return
        if (isQemuReady(context)) return
        val dest = File(context.filesDir, "qemu")
        if (dest.exists()) {
            progress("更新 QEMU 运行环境…")
            dest.deleteRecursively()
        } else {
            progress("解压 QEMU 运行环境…")
        }
        dest.mkdirs()
        unpack(context, listOf(QEMU_ASSET, "qemu.tar.gz", "qemu.tar"), dest)
        qemuStamp(context).writeText(qemuWantedVersion() + "\n")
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
