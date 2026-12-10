package com.u4plus.alpterm

import android.content.Context
import java.io.File

/**
 * Runs the bundled static qemu-system-x86_64 (TCG) with its console on the pty that
 * TerminalSession gives us. No display, no VNC: the terminal *is* the serial console.
 */
object QemuLauncher {

    enum class BootSource { CDROM, HARD_DISK }

    /**
     * Verified on-device command line: the ISO's own initramfs mounts the CD as boot
     * media (`alpine_dev=cdrom`) and `console=ttyS0` is what makes the terminal usable.
     */
    private const val INSTALL_CMDLINE =
        "console=ttyS0,115200 modules=loop,squashfs,sr_mod,sd-mod,usb-storage alpine_dev=cdrom"

    /**
     * Booting the installed system with the ISO's kernel instead of letting extlinux do
     * it, for the same reason: setup-disk writes no `console=ttyS0`, so a plain
     * `-boot c` shows nothing at all until getty starts. setup-alpine "sys" always
     * creates vda1=/boot, vda2=swap, vda3=root.
     */
    private const val HDD_CMDLINE =
        "console=ttyS0,115200 root=/dev/vda3 rw modules=loop,squashfs,sd-mod,usb-storage"

    fun diskFile(context: Context): File = File(context.filesDir, "vm/disk.qcow2")

    fun installedMarker(context: Context): File = File(context.filesDir, "vm/installed")

    fun isInstalled(context: Context): Boolean = installedMarker(context).isFile

    /** Creates the sparse qcow2 disk on first use, using the configured size. */
    fun ensureDisk(context: Context) {
        val disk = diskFile(context)
        if (disk.isFile && disk.length() > 0) return
        disk.parentFile?.mkdirs()
        val img = File(context.filesDir, "qemu/bin/qemu-img")
        if (!img.isFile) throw IllegalStateException("qemu-img 缺失，QEMU 未正确解压")
        val sizeGb = QemuSettings.diskGb(context)
        val proc = ProcessBuilder(
            img.absolutePath, "create", "-f", "qcow2", disk.absolutePath, "${sizeGb}G"
        ).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        val code = proc.waitFor()
        if (code != 0 || !disk.isFile) {
            throw IllegalStateException("创建虚拟磁盘失败：$output")
        }
    }

    private fun kernelFile(context: Context): File = File(context.filesDir, "iso/vmlinuz")

    private fun initrdFile(context: Context): File = File(context.filesDir, "iso/initramfs")

    fun args(context: Context, source: BootSource): Array<String> {
        val files = context.filesDir.absolutePath
        val netdev = mutableListOf("user,id=n0")
        netdev += QemuSettings.hostFwdOptions(context)
        val args = mutableListOf(
            "$files/qemu/bin/qemu-system-x86_64",
            "-L", "$files/qemu/share/qemu",
            "-M", "pc",
            // The default qemu64 model lacks ssse3/sse4.2/popcnt/cx16, which the
            // Alpine 3.25 kernel expects. With qemu64 the guest triple-faults right
            // after syslinux hands over and the serial console stays silent while
            // both vCPUs spin at 100%.
            "-cpu", "max",
            "-m", QemuSettings.memMb(context).toString(),
            "-smp", QemuSettings.cpus(context).toString(),
            "-accel", "tcg,thread=multi",
            "-display", "none",
            "-serial", "mon:stdio",
            "-netdev", netdev.joinToString(","),
            "-device", "virtio-net-pci,netdev=n0",
            "-drive", "file=$files/vm/disk.qcow2,if=virtio,format=qcow2"
        )
        val haveKernel = kernelFile(context).isFile && initrdFile(context).isFile
        when {
            source == BootSource.CDROM -> {
                // Boot the ISO's own kernel/initramfs instead of letting syslinux do it:
                // the ISO's cmdline has no `console=ttyS0`, so a plain `-boot d` leaves
                // our serial terminal at the "boot:" prompt with no kernel output at all.
                args += listOf(
                    "-cdrom", "$files/iso/alpine-virt.iso",
                    "-kernel", "$files/iso/vmlinuz",
                    "-initrd", "$files/iso/initramfs",
                    "-append", INSTALL_CMDLINE
                )
            }
            haveKernel -> {
                args += listOf(
                    "-kernel", "$files/iso/vmlinuz",
                    "-initrd", "$files/iso/initramfs",
                    "-append", HDD_CMDLINE
                )
            }
            else -> args += listOf("-boot", "c")
        }
        return args.toTypedArray()
    }

    fun env(context: Context): Array<String> {
        val files = context.filesDir.absolutePath
        File(files, "tmp").mkdirs()
        return arrayOf(
            "PATH=/system/bin:/system/xbin",
            "HOME=$files",
            "TMPDIR=$files/tmp"
        )
    }
}
