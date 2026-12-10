package com.u4plus.alpterm

import android.content.Context

/**
 * User-tunable machine parameters, stored in SharedPreferences so they survive app
 * restarts. Everything here only affects the QEMU flavor.
 */
object QemuSettings {

    private const val PREFS = "qemu-settings"
    private const val KEY_MEM = "mem_mb"
    private const val KEY_CPUS = "cpus"
    private const val KEY_DISK = "disk_gb"
    private const val KEY_FWD = "port_forwards"
    private const val KEY_BOOT = "boot_source"

    const val DEFAULT_MEM_MB = 1024
    const val DEFAULT_CPUS = 2
    const val DEFAULT_DISK_GB = 8

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun memMb(context: Context): Int =
        prefs(context).getInt(KEY_MEM, DEFAULT_MEM_MB).coerceIn(256, 4096)

    fun setMemMb(context: Context, value: Int) =
        prefs(context).edit().putInt(KEY_MEM, value.coerceIn(256, 4096)).apply()

    fun cpus(context: Context): Int =
        prefs(context).getInt(KEY_CPUS, DEFAULT_CPUS).coerceIn(1, 4)

    fun setCpus(context: Context, value: Int) =
        prefs(context).edit().putInt(KEY_CPUS, value.coerceIn(1, 4)).apply()

    fun diskGb(context: Context): Int =
        prefs(context).getInt(KEY_DISK, DEFAULT_DISK_GB).coerceIn(2, 64)

    fun setDiskGb(context: Context, value: Int) =
        prefs(context).edit().putInt(KEY_DISK, value.coerceIn(2, 64)).apply()

    /** Raw multi-line mapping list, e.g. "8080:80" and "2222:22". */
    fun portForwards(context: Context): String =
        prefs(context).getString(KEY_FWD, "") ?: ""

    fun setPortForwards(context: Context, value: String) =
        prefs(context).edit().putString(KEY_FWD, value).apply()

    /**
     * Parses "8080:80" / "8080:80/udp" (one per line, '#' starts a comment) into
     * QEMU hostfwd options. A plain slirp network is NAT-only, so this is the only way
     * a LAN device can reach a server running inside the guest.
     */
    fun hostFwdOptions(context: Context): List<String> {
        val out = ArrayList<String>()
        for (rawLine in portForwards(context).lineSequence()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val udp = line.endsWith("/udp", ignoreCase = true)
            val body = if (udp) line.dropLast(4).trim() else line
            val parts = body.split(':')
            if (parts.size != 2) continue
            val host = parts[0].trim().toIntOrNull() ?: continue
            val guest = parts[1].trim().toIntOrNull() ?: continue
            if (host !in 1..65535 || guest !in 1..65535) continue
            out += if (udp) "hostfwd=udp::$host-:$guest" else "hostfwd=tcp::$host-:$guest"
        }
        return out
    }

    fun lastBootSource(context: Context): QemuLauncher.BootSource? = when (
        prefs(context).getString(KEY_BOOT, null)
    ) {
        "cdrom" -> QemuLauncher.BootSource.CDROM
        "disk" -> QemuLauncher.BootSource.HARD_DISK
        else -> null
    }

    fun setLastBootSource(context: Context, source: QemuLauncher.BootSource) =
        prefs(context).edit()
            .putString(KEY_BOOT, if (source == QemuLauncher.BootSource.CDROM) "cdrom" else "disk")
            .apply()
}
