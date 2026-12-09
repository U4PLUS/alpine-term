package com.u4plus.alpterm

import android.content.Context

/**
 * Builds the PRoot command line and the environment of the local (host) process.
 *
 * Notes:
 *  - targetSdk 28 is required: from Android 10 on, apps with targetSdk >= 29 may not
 *    execve() files living in their data directory, which PRoot depends on.
 *  - --link2symlink is needed by apk-tools 3.x, which uses hardlinks while rewriting
 *    its database; without it apk fails with "failed to write database".
 *  - the guest environment is set inside `env -i`, so nothing from the Android
 *    process (notably LD_PRELOAD) leaks into the container.
 */
object ProotLauncher {

    fun args(context: Context): Array<String> {
        val files = context.filesDir.absolutePath
        return arrayOf(
            "$files/usr/bin/proot",
            "--link2symlink",
            "-0",
            "--kill-on-exit",
            "-r", "$files/rootfs",
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "/sdcard",
            "-b", "/storage/emulated/0",
            "-b", "$files/etc/resolv.conf:/etc/resolv.conf",
            "-w", "/root",
            "/usr/bin/env", "-i",
            "HOME=/root",
            "TERM=xterm-256color",
            "LANG=C.UTF-8",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "/bin/sh", "-l"
        )
    }

    fun env(context: Context): Array<String> {
        val files = context.filesDir.absolutePath
        return arrayOf(
            "PROOT_LOADER=$files/usr/libexec/proot/loader",
            "PROOT_TMP_DIR=$files/tmp",
            "LD_LIBRARY_PATH=$files/usr/lib",
            "PATH=/system/bin:/system/xbin",
            "HOME=/root"
        )
    }
}
