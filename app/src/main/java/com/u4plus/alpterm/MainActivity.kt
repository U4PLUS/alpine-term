package com.u4plus.alpterm

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import java.io.File

class MainActivity : Activity(), TerminalViewClient, TerminalSessionClient, ExtraKeysBar.Listener {

    companion object {
        private const val MIN_FONT_PX = 8
        private const val MAX_FONT_PX = 80
        private const val REQ_STORAGE = 1001
    }

    private enum class Mode { PROOT, QEMU }

    private lateinit var root: FrameLayout
    private lateinit var column: LinearLayout
    private lateinit var tabProot: TextView
    private lateinit var tabQemu: TextView
    private lateinit var content: FrameLayout
    private lateinit var extraKeys: ExtraKeysBar
    private var statusText: TextView? = null
    private var logOverlay: View? = null
    private var sheetOverlay: View? = null
    private var terminalView: TerminalView? = null
    private var session: TerminalSession? = null
    private var mode = if (BuildConfig.WITH_PROOT) Mode.PROOT else Mode.QEMU
    private var bootSource: QemuLauncher.BootSource? = null
    private var fontSizePx = 0
    private var ctrlDown = false
    private var altDown = false
    private var shiftDown = false
    private var imeVisible = false
    private val visibleFrame = Rect()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val density = resources.displayMetrics.scaledDensity
        fontSizePx = (13 * density).toInt().coerceIn(MIN_FONT_PX, MAX_FONT_PX)

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        val barHeight = (44 * resources.displayMetrics.density).toInt()
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#111111"))
        }
        tabProot = makeTab("PRoot 容器") { switchMode(Mode.PROOT) }
        tabQemu = makeTab("QEMU 虚拟机") { switchMode(Mode.QEMU) }
        if (BuildConfig.WITH_PROOT) {
            topBar.addView(tabProot, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        }
        if (BuildConfig.WITH_QEMU) {
            topBar.addView(tabQemu, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        }
        // Short press opens a small sheet (log / settings); long press jumps straight
        // into the QEMU settings page.
        val moreButton = TextView(this).apply {
            text = "更多"
            textSize = 12f
            setTextColor(Color.parseColor("#80DEEA"))
            gravity = Gravity.CENTER
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
            setOnClickListener { showMenu() }
            setOnLongClickListener {
                showSettings()
                true
            }
        }
        topBar.addView(
            moreButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT)
        )

        content = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        extraKeys = ExtraKeysBar(this).apply {
            listener = this@MainActivity
            visibility = LinearLayout.GONE
        }

        column.addView(topBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, barHeight))
        column.addView(content, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        column.addView(
            extraKeys,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        root.addView(
            column,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        setContentView(root)
        updateTabs()

        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Throwable) {
            "?"
        }
        Logs.i(
            this, "app",
            "start $version, sdk ${Build.VERSION.SDK_INT}, installed=${Installer.isInstalled(this)}, " +
                "qemu=${Installer.qemuInstalledVersion(this) ?: "missing"}"
        )

        ensureStoragePermission()

        // Track IME visibility so a tap can bring the keyboard back after the user
        // dismissed it, without toggling it away when it is already open.
        root.viewTreeObserver.addOnGlobalLayoutListener {
            root.getWindowVisibleDisplayFrame(visibleFrame)
            val screenHeight = resources.displayMetrics.heightPixels
            imeVisible = screenHeight - visibleFrame.bottom > screenHeight * 0.15
        }

        if (Installer.isInstalled(this)) {
            prepareEnvironment()
        } else {
            installEverything()
        }
    }

    private fun makeTab(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = 13f
        setOnClickListener { onClick() }
    }

    private fun updateTabs() {
        val active = Color.parseColor("#7EE787")
        val idle = Color.parseColor("#808080")
        tabProot.setTextColor(if (mode == Mode.PROOT) active else idle)
        tabQemu.setTextColor(if (mode == Mode.QEMU) active else idle)
    }

    // ------------------------------------------------------------------ setup

    private fun installEverything() {
        val tv = showStatus("正在安装 Alpine…\n首次启动需要几秒钟")
        Logs.i(this, "install", "start")
        Thread {
            try {
                Installer.install(this) { message -> runOnUiThread { tv.text = message } }
                Logs.i(this, "install", "done")
                runOnUiThread {
                    if (!isFinishing) {
                        showStatus("准备就绪…")
                        prepareEnvironment()
                    }
                }
            } catch (t: Throwable) {
                Logs.e(this, "install", "failed", t)
                runOnUiThread {
                    showStatus(
                        "安装失败：${t.message}\n\n点击「日志」查看详情。",
                        listOf("查看日志" to { showLog() })
                    )
                }
            }
        }.start()
    }

    /** QEMU was added after 0.1.4, so existing installs get it extracted here. */
    private fun prepareEnvironment() {
        if (!BuildConfig.WITH_QEMU || Installer.isQemuReady(this)) {
            prepareMode()
            return
        }
        val tv = showStatus("正在解压 QEMU 运行环境…")
        Logs.i(this, "qemu", "extract start")
        Thread {
            try {
                Installer.installQemu(this) { message -> runOnUiThread { tv.text = message } }
                Logs.i(this, "qemu", "extract done")
                runOnUiThread { if (!isFinishing) prepareMode() }
            } catch (t: Throwable) {
                Logs.e(this, "qemu", "extract failed", t)
                runOnUiThread {
                    showStatus("QEMU 解压失败：${t.message}", listOf("查看日志" to { showLog() }))
                }
            }
        }.start()
    }

    private fun prepareMode() {
        if (mode == Mode.PROOT) startProot() else startQemu()
    }

    private fun switchMode(next: Mode) {
        if (mode == next) return
        if (next == Mode.PROOT && !BuildConfig.WITH_PROOT) return
        if (next == Mode.QEMU && !BuildConfig.WITH_QEMU) return
        stopSession()
        mode = next
        updateTabs()
        prepareMode()
    }

    // ------------------------------------------------------------------ proot mode

    private fun startProot() {
        Installer.ensureConfigured(this)
        launch(ProotLauncher.args(this), ProotLauncher.env(this))
    }

    // ------------------------------------------------------------------ qemu mode

    private fun startQemu() {
        if (!Installer.isQemuReady(this)) {
            prepareEnvironment()
            return
        }
        // The aarch64 flavor has no installer and no boot medium choice: its disk is
        // unpacked from the image bundled in the APK.
        if (BuildConfig.ROOTFS_MODE) {
            startRootfsVm()
            return
        }
        val source = bootSource
        if (source == null) {
            askBootSource()
            return
        }
        if (source == QemuLauncher.BootSource.CDROM && !IsoManager.hasIso(this)) {
            promptIsoDownload()
            return
        }
        showStatus("正在准备虚拟磁盘…")
        Thread {
            try {
                val grown = QemuLauncher.ensureDisk(this)
                if (grown != null) {
                    Logs.i(this, "qemu", grown)
                    runOnUiThread { Toast.makeText(this, grown, Toast.LENGTH_LONG).show() }
                }
                if (source == QemuLauncher.BootSource.CDROM) IsoManager.ensureBootFiles(this)
                val args = QemuLauncher.args(this, source)
                Logs.i(this, "qemu", "launch($source): " + args.joinToString(" "))
                runOnUiThread {
                    if (mode == Mode.QEMU && !isFinishing) {
                        launch(args, QemuLauncher.env(this))
                    }
                }
            } catch (t: Throwable) {
                Logs.e(this, "qemu", "start failed", t)
                runOnUiThread {
                    showStatus(
                        "虚拟机启动失败：${t.message}",
                        listOf("重试" to { startQemu() }, "查看日志" to { showLog() })
                    )
                }
            }
        }.start()
    }

    private fun startRootfsVm() {
        val tv = showStatus("正在准备虚拟机…")
        Thread {
            try {
                Rootfs.prepare(this) { msg -> runOnUiThread { tv.text = msg } }
                val args = QemuLauncher.args(this, QemuLauncher.BootSource.HARD_DISK)
                Logs.i(this, "qemu", "launch(aarch64): " + args.joinToString(" "))
                runOnUiThread {
                    if (mode == Mode.QEMU && !isFinishing) {
                        launch(args, QemuLauncher.env(this))
                    }
                }
            } catch (t: Throwable) {
                Logs.e(this, "qemu", "rootfs start failed", t)
                runOnUiThread {
                    showStatus(
                        "虚拟机启动失败：${t.message}",
                        listOf("重试" to { startQemu() }, "查看日志" to { showLog() })
                    )
                }
            }
        }.start()
    }

    /**
     * Installing and running are two different boots, and nothing in the guest tells us
     * which one the user wants (setup-alpine does not reboot, so the app cannot detect
     * a finished install). Ask instead of guessing.
     */
    private fun askBootSource() {
        val hasIso = IsoManager.hasIso(this)
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (hasIso) {
            actions += "① 光盘启动（安装 / 救援）" to {
                chooseBootSource(QemuLauncher.BootSource.CDROM)
            }
        }
        if (QemuLauncher.isInstalled(this) || QemuLauncher.diskFile(this).isFile) {
            actions += "② 硬盘启动（已安装的系统）" to {
                chooseBootSource(QemuLauncher.BootSource.HARD_DISK)
            }
        }
        if (!hasIso) {
            actions += "下载最新版 Alpine 并安装" to {
                bootSource = QemuLauncher.BootSource.CDROM
                QemuSettings.setLastBootSource(this, QemuLauncher.BootSource.CDROM)
                downloadIso()
            }
        }
        actions += "查看日志" to { showLog() }
        showStatus(
            "从哪里启动？\n\n" +
                "光盘启动：进入 live 环境运行 setup-alpine。\n" +
                "硬盘启动：启动已安装到 /dev/vda 的系统。\n\n" +
                "安装完成后先退出 live（Ctrl-A 再按 x），\n" +
                "再选「硬盘启动」，App 会自动记住这个选择。",
            actions
        )
    }

    private fun chooseBootSource(source: QemuLauncher.BootSource) {
        bootSource = source
        QemuSettings.setLastBootSource(this, source)
        Logs.i(this, "qemu", "boot source=$source")
        startQemu()
    }

    private fun promptIsoDownload() {
        showStatus(
            "Alpine 虚拟机\n\n尚未创建虚拟机。\n将在线下载最新版 Alpine virt ISO（约 70 MB），\n启动后通过 setup-alpine 安装到虚拟磁盘。\n\n安装完成后应用会自动删除 ISO。",
            listOf("下载最新版并开始安装" to {
                bootSource = QemuLauncher.BootSource.CDROM
                QemuSettings.setLastBootSource(this, QemuLauncher.BootSource.CDROM)
                downloadIso()
            })
        )
    }

    private fun downloadIso() {
        val tv = showStatus("正在获取最新版信息…")
        Thread {
            try {
                val release = IsoManager.resolve()
                Logs.i(this, "iso", "resolved ${release.version} ${release.file} size=${release.size} sha256=${release.sha256}")
                runOnUiThread {
                    tv.text = "Alpine ${release.version}\n准备下载 ${release.size / 1024 / 1024} MB…"
                }
                IsoManager.download(this, release) { percent ->
                    runOnUiThread {
                        tv.text = "正在下载 Alpine ${release.version}…\n$percent%"
                    }
                }
                Logs.i(this, "iso", "downloaded ${release.file}")
                runOnUiThread { if (mode == Mode.QEMU && !isFinishing) startQemu() }
            } catch (t: Throwable) {
                Logs.e(this, "iso", "download failed", t)
                runOnUiThread {
                    showStatus(
                        "下载失败：${t.message}",
                        listOf("重试" to { downloadIso() }, "查看日志" to { showLog() })
                    )
                }
            }
        }.start()
    }

    /** Called once the guest has been installed to the virtual disk. */
    private fun finishInstall() {
        File(filesDir, "vm").mkdirs()
        QemuLauncher.installedMarker(this).writeText("installed")
        IsoManager.deleteIso(this)
        bootSource = QemuLauncher.BootSource.HARD_DISK
        QemuSettings.setLastBootSource(this, QemuLauncher.BootSource.HARD_DISK)
        Logs.i(this, "qemu", "install marked done, iso removed")
        Toast.makeText(this, "安装镜像已删除，改为从虚拟磁盘启动", Toast.LENGTH_SHORT).show()
        startQemu()
    }

    // ------------------------------------------------------------------ terminal

    private fun launch(args: Array<String>, env: Array<String>) {
        val previous = session
        session = null
        previous?.finishIfRunning()

        content.removeAllViews()
        val view = TerminalView(this, null).apply {
            // Termux sets android:focusableInTouchMode="true" on its TerminalView. Without
            // it requestFocus() fails, onCreateInputConnection() is never called and the IME
            // shows up while every committed character is dropped.
            isFocusable = true
            isFocusableInTouchMode = true
            setTerminalViewClient(this@MainActivity)
            setTextSize(fontSizePx)
        }
        terminalView = view
        content.addView(
            view,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        extraKeys.visibility = LinearLayout.VISIBLE
        extraKeys.reset()
        ctrlDown = false
        altDown = false

        val s = TerminalSession(args[0], filesDir.absolutePath, args, env, 2000, this)
        session = s
        view.attachSession(s)
        view.requestFocus()
        view.postDelayed({ requestKeyboard() }, 350)
        Logs.i(this, "session", "started ${if (mode == Mode.QEMU) "qemu" else "proot"}")
    }

    private fun stopSession() {
        val s = session
        session = null
        s?.finishIfRunning()
        if (s != null) Logs.i(this, "session", "stopped by user")
        terminalView = null
        content.removeAllViews()
        extraKeys.visibility = LinearLayout.GONE
        extraKeys.reset()
    }

    private fun showStatus(text: String, actions: List<Pair<String, () -> Unit>> = emptyList()): TextView {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 32, 48, 32)
        }
        val tv = TextView(this).apply {
            this.text = text
            setTextColor(Color.parseColor("#7EE787"))
            textSize = 14f
            gravity = Gravity.CENTER
        }
        box.addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        for ((label, action) in actions) {
            val button = TextView(this).apply {
                this.text = label
                setTextColor(Color.parseColor("#80DEEA"))
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(24, 24, 24, 24)
                setOnClickListener { action() }
            }
            box.addView(
                button,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
        }
        content.removeAllViews()
        content.addView(
            box,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        extraKeys.visibility = LinearLayout.GONE
        statusText = tv
        return tv
    }

    /**
     * targetSdk 28 still uses the legacy storage model, so requesting the classic
     * permissions is enough to let the container read and write /sdcard.
     */
    private fun ensureStoragePermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) return
        requestPermissions(
            arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ),
            REQ_STORAGE
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                Toast.makeText(
                    this,
                    "未授予存储权限，容器内 /sdcard 不可读写。可在系统设置中开启后重开应用。",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onBackPressed() {
        if (sheetOverlay != null) {
            closeSheet()
            return
        }
        val overlay = logOverlay
        if (overlay != null) {
            root.removeView(overlay)
            logOverlay = null
            return
        }
        moveTaskToBack(true)
    }

    /** Full-screen, scrollable view of the persistent log. */
    private fun showLog() {
        logOverlay?.let { root.removeView(it) }
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F0000000"))
            setPadding(24, 24, 24, 24)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(this).apply {
                text = "运行日志"
                setTextColor(Color.parseColor("#7EE787"))
                textSize = 15f
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        fun headerButton(label: String, action: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#80DEEA"))
            textSize = 13f
            setPadding(20, 10, 20, 10)
            setOnClickListener { action() }
        }
        header.addView(headerButton("复制") { copyText(Logs.readTail(this, 400 * 1024)) })
        header.addView(headerButton("清空") {
            Logs.clear(this)
            showLog()
        })
        header.addView(headerButton("关闭") {
            root.removeView(overlay)
            logOverlay = null
        })
        overlay.addView(
            header,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        val scroll = ScrollView(this)
        val body = TextView(this).apply {
            text = Logs.readTail(this@MainActivity)
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, 16, 0, 16)
        }
        scroll.addView(body)
        overlay.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        // Start at the bottom: the newest lines are what matters.
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        root.addView(
            overlay,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        logOverlay = overlay
    }

    // --------------------------------------------------------------- more / settings

    private fun closeSheet() {
        sheetOverlay?.let { root.removeView(it) }
        sheetOverlay = null
    }

    private fun showMenu() {
        closeSheet()
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += "日志" to {
            closeSheet()
            showLog()
        }
        if (BuildConfig.WITH_QEMU) {
            items += "QEMU 设置（长按「更多」直接打开）" to {
                closeSheet()
                showSettings()
            }
            items += "重新选择启动方式" to {
                bootSource = null
                closeSheet()
                askBootSource()
            }
        }
        items += "关闭" to { closeSheet() }
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F0000000"))
            setPadding(32, 48, 32, 48)
        }
        overlay.addView(TextView(this).apply {
            text = "选项"
            setTextColor(Color.parseColor("#7EE787"))
            textSize = 17f
            setPadding(0, 0, 0, 20)
        })
        for ((label, action) in items) {
            overlay.addView(TextView(this).apply {
                text = label
                setTextColor(Color.parseColor("#DDDDDD"))
                textSize = 15f
                setPadding(0, 22, 0, 22)
                setOnClickListener { action() }
            })
        }
        root.addView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        sheetOverlay = overlay
    }

    /** Machine parameters: memory, vCPU count, disk size and slirp port forwards. */
    private fun showSettings() {
        if (!BuildConfig.WITH_QEMU) {
            Toast.makeText(this, "这是 PRoot 容器版，没有虚拟机设置", Toast.LENGTH_SHORT).show()
            return
        }
        closeSheet()
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F0000000"))
            setPadding(32, 40, 32, 24)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(this).apply {
                text = "QEMU 设置"
                setTextColor(Color.parseColor("#7EE787"))
                textSize = 17f
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        header.addView(TextView(this).apply {
            text = "关闭"
            setTextColor(Color.parseColor("#80DEEA"))
            textSize = 13f
            setPadding(20, 10, 20, 10)
            setOnClickListener { closeSheet() }
        })
        overlay.addView(header)

        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun field(label: String, value: String, hint: String, numeric: Boolean): EditText {
            body.addView(TextView(this).apply {
                text = label
                setTextColor(Color.parseColor("#80DEEA"))
                textSize = 14f
                setPadding(0, 20, 0, 6)
            })
            val edit = EditText(this).apply {
                setText(value)
                textSize = 15f
                setTextColor(Color.WHITE)
                setSingleLine(true)
                if (numeric) inputType = InputType.TYPE_CLASS_NUMBER
            }
            body.addView(
                edit,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
            body.addView(TextView(this).apply {
                text = hint
                setTextColor(Color.parseColor("#808080"))
                textSize = 11f
            })
            return edit
        }

        val mem = field(
            "内存（MB）", QemuSettings.memMb(this).toString(),
            "256 – 4096，设备内存不足时建议 1024", numeric = true
        )
        val cpus = field(
            "CPU 核心数", QemuSettings.cpus(this).toString(),
            "1 – 4，TCG 下多核不一定更快", numeric = true
        )
        val disk = field(
            "虚拟硬盘大小（GB）", QemuSettings.diskGb(this).toString(),
            "2 – 64，调大后下次启动自动扩容（x86 客户机再 growpart，aarch64 客户机只需 resize2fs）", numeric = true
        )
        body.addView(TextView(this).apply {
            text = "端口映射"
            setTextColor(Color.parseColor("#80DEEA"))
            textSize = 14f
            setPadding(0, 20, 0, 6)
        })
        val fwd = EditText(this).apply {
            setText(QemuSettings.portForwards(this@MainActivity))
            textSize = 14f
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT
            setHint("8080:80")
            setHintTextColor(Color.parseColor("#555555"))
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
        }
        body.addView(
            fwd,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        body.addView(TextView(this).apply {
            text = "每行一条「手机端口:客户机端口」，可加 /udp。\n" +
                "例如 2222:22 让局域网 ssh 到手机:2222，\n8080:80 让手机:8080 访问虚拟机里的网页服务。\n" +
                "虚拟机是 NAT，没有映射的端口外部访问不到。"
            setTextColor(Color.parseColor("#808080"))
            textSize = 11f
            setPadding(0, 8, 0, 8)
        })
        scroll.addView(body)
        overlay.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        overlay.addView(TextView(this).apply {
            text = "保存"
            setTextColor(Color.parseColor("#7EE787"))
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(24, 26, 24, 26)
            setOnClickListener {
                QemuSettings.setMemMb(this@MainActivity, mem.text.toString().toIntOrNull() ?: QemuSettings.DEFAULT_MEM_MB)
                QemuSettings.setCpus(this@MainActivity, cpus.text.toString().toIntOrNull() ?: QemuSettings.DEFAULT_CPUS)
                QemuSettings.setDiskGb(this@MainActivity, disk.text.toString().toIntOrNull() ?: QemuSettings.DEFAULT_DISK_GB)
                QemuSettings.setPortForwards(this@MainActivity, fwd.text.toString())
                Logs.i(
                    this@MainActivity, "qemu",
                    "settings mem=${QemuSettings.memMb(this@MainActivity)}MB " +
                        "cpus=${QemuSettings.cpus(this@MainActivity)} " +
                        "disk=${QemuSettings.diskGb(this@MainActivity)}GB " +
                        "fwd=${QemuSettings.hostFwdOptions(this@MainActivity)}"
                )
                Toast.makeText(this@MainActivity, "已保存，重新启动虚拟机后生效", Toast.LENGTH_SHORT).show()
                closeSheet()
            }
        })
        root.addView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        sheetOverlay = overlay
    }

    private fun copyText(text: String) {        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("alpterm", text))
    }

    // ------------------------------------------------------------------ soft keyboard

    private fun imm(): InputMethodManager =
        getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

    /**
     * Brings the soft keyboard up on tap. Termux passes flags 0 (not SHOW_IMPLICIT),
     * which several IMEs otherwise ignore. If the first request is ignored we fall
     * back to toggleSoftInput(SHOW_FORCED), but only when the IME is not visible.
     */
    private fun requestKeyboard() {
        val view = terminalView ?: return
        view.requestFocus()
        if (imeVisible) return
        view.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val imm = imm()
            imm.showSoftInput(view, 0)
            view.postDelayed({
                if (!isFinishing && !isDestroyed && !imeVisible) {
                    imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
                }
            }, 250)
        }, 60)
    }

    private fun toggleKeyboard() {
        val view = terminalView ?: return
        val imm = imm()
        if (imm.isActive(view) && imeVisible) {
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } else {
            view.requestFocus()
            imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && terminalView != null && !imeVisible) {
            terminalView?.postDelayed({ requestKeyboard() }, 150)
        }
    }

    // ------------------------------------------------------------------ ExtraKeysBar.Listener

    override fun onExtraKey(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        session?.write(bytes, 0, bytes.size)
    }

    override fun onCtrlStateChanged(pressed: Boolean) {
        ctrlDown = pressed
    }

    override fun onAltStateChanged(pressed: Boolean) {
        altDown = pressed
    }

    override fun onShiftStateChanged(pressed: Boolean) {
        shiftDown = pressed
    }

    override fun onKeyboardToggle() {
        toggleKeyboard()
    }

    // ------------------------------------------------------------------ TerminalViewClient

    override fun onScale(scale: Float): Float {
        if (scale < 0.9f || scale > 1.1f) {
            val next = (fontSizePx * if (scale > 1f) 1.1f else 0.9f).toInt()
                .coerceIn(MIN_FONT_PX, MAX_FONT_PX)
            if (next != fontSizePx) {
                fontSizePx = next
                terminalView?.setTextSize(next)
            }
            return 1.0f
        }
        return scale
    }

    override fun onSingleTapUp(e: MotionEvent) {
        requestKeyboard()
    }

    override fun shouldBackButtonBeMappedToEscape(): Boolean = false
    // Character-based input: sends committed characters straight to the PTY instead of
    // relying on composing text. Several IMEs (notably Chinese ones) do not work with
    // TYPE_NULL and appear to accept keystrokes without producing any input.
    override fun shouldEnforceCharBasedInput(): Boolean = true
    override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
    override fun isTerminalViewSelected(): Boolean = true
    override fun copyModeChanged(copyMode: Boolean) {}
    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false
    override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
    override fun onLongPress(event: MotionEvent): Boolean = false
    override fun readControlKey(): Boolean = ctrlDown
    override fun readAltKey(): Boolean = altDown
    override fun readShiftKey(): Boolean = shiftDown
    override fun readFnKey(): Boolean = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false
    override fun onEmulatorSet() {}

    // --------------------------------------------------------------- TerminalSessionClient

    override fun onTextChanged(changedSession: TerminalSession) {
        terminalView?.onScreenUpdated()
    }

    override fun onTitleChanged(changedSession: TerminalSession) {}

    override fun onSessionFinished(finishedSession: TerminalSession) {
        if (finishedSession !== session) return
        session = null
        terminalView = null
        val code = finishedSession.exitStatus
        val label = if (mode == Mode.QEMU) "qemu" else "proot"
        val transcript = try {
            finishedSession.getEmulator()?.getScreen()?.getTranscriptText()
        } catch (t: Throwable) {
            Logs.e(this, "session", "transcript dump failed", t)
            null
        }
        val dump = Logs.dumpTranscript(this, label, transcript)
        Logs.i(
            this,
            "session",
            "$label finished, exit=$code" + (dump?.let { ", transcript=${it.name}" } ?: "")
        )
        val tail = transcript?.takeLast(4000)
        if (code != 0 && !tail.isNullOrBlank()) {
            // Keep the tail in the main log too, so "复制日志" alone is enough to
            // report a failure without hunting for the transcript file.
            Logs.i(this, "session", "transcript tail:\n$tail")
        }
        runOnUiThread {
            when (mode) {
                Mode.QEMU -> onQemuSessionFinished(code)
                Mode.PROOT -> showStatus(
                    "会话已结束（退出码 $code）",
                    listOf("重新启动" to { startProot() }, "查看日志" to { showLog() })
                )
            }
        }
    }

    /**
     * A QEMU session can end for three very different reasons, and only one of them
     * means the guest was installed. Never offer "installation done" for a non-zero
     * exit: QEMU uses exit code 1 for "could not start" (missing firmware, bad disk).
     */
    private fun onQemuSessionFinished(code: Int) {
        val source = bootSource ?: QemuLauncher.BootSource.CDROM
        when {
            source == QemuLauncher.BootSource.CDROM && code == 0 -> showStatus(
                "安装会话已结束（退出码 0）。\n\n" +
                    "如果你已在 setup-alpine 里把系统写入 /dev/vda，\n" +
                    "点下面第一个按钮删除安装镜像并直接从硬盘启动。",
                listOf(
                    "安装完成，删除镜像并启动硬盘" to { finishInstall() },
                    "继续用光盘（安装 / 救援）" to {
                        chooseBootSource(QemuLauncher.BootSource.CDROM)
                    },
                    "查看日志" to { showLog() }
                )
            )
            source == QemuLauncher.BootSource.CDROM -> showStatus(
                "安装会话异常退出（退出码 $code）。\n\n" +
                    "这通常表示 QEMU 没能正常启动或中途出错，\n" +
                    "而不是安装完成。详细输出已写入日志（右上角\n" +
                    "「更多」→「日志」），其中最后的 QEMU 报错最关键。",
                listOf(
                    "查看日志" to { showLog() },
                    "重新进入光盘" to {
                        chooseBootSource(QemuLauncher.BootSource.CDROM)
                    }
                )
            )
            else -> showStatus(
                "虚拟机已停止（退出码 $code）",
                listOf(
                    "重新启动硬盘" to {
                        chooseBootSource(QemuLauncher.BootSource.HARD_DISK)
                    },
                    "重新选择启动方式" to {
                        bootSource = null
                        askBootSource()
                    },
                    "查看日志" to { showLog() }
                )
            )
        }
    }

    override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
        copyText(text)
    }

    override fun onPasteTextFromClipboard(session: TerminalSession?) {
        val target = session ?: return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).coerceToText(this).toString()
        val bytes = text.toByteArray(Charsets.UTF_8)
        target.write(bytes, 0, bytes.size)
    }

    override fun onBell(session: TerminalSession) {}
    override fun onColorsChanged(session: TerminalSession) {}
    override fun onTerminalCursorStateChange(state: Boolean) {}
    override fun setTerminalShellPid(session: TerminalSession, pid: Int) {}

    override fun getTerminalCursorStyle(): Int = TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK

    override fun logError(tag: String, message: String) {
        Logs.e(this, tag, message)
    }

    override fun logWarn(tag: String, message: String) {
        Logs.w(this, tag, message)
    }

    override fun logInfo(tag: String, message: String) {
        Logs.i(this, tag, message)
    }

    override fun logDebug(tag: String, message: String) {
        Logs.d(this, tag, message)
    }

    override fun logVerbose(tag: String, message: String) {
        Logs.d(this, tag, message)
    }

    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
        Logs.e(this, tag, "$message: ${e.message}", e)
    }

    override fun logStackTrace(tag: String, e: Exception) {
        Logs.e(this, tag, "exception", e)
    }
}
