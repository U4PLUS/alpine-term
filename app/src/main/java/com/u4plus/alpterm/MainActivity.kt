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
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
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
    private var terminalView: TerminalView? = null
    private var session: TerminalSession? = null
    private var mode = Mode.PROOT
    private var fontSizePx = 0
    private var ctrlDown = false
    private var altDown = false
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
        topBar.addView(tabProot, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        topBar.addView(tabQemu, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        val logButton = TextView(this).apply {
            text = "日志"
            textSize = 12f
            setTextColor(Color.parseColor("#80DEEA"))
            gravity = Gravity.CENTER
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
            setOnClickListener { showLog() }
        }
        topBar.addView(logButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT))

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
        if (Installer.isQemuReady(this)) {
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
        if (!QemuLauncher.isInstalled(this) && !IsoManager.hasIso(this)) {
            promptIsoDownload()
            return
        }
        showStatus("正在准备虚拟磁盘…")
        Thread {
            try {
                QemuLauncher.ensureDisk(this)
                if (!QemuLauncher.isInstalled(this)) IsoManager.ensureBootFiles(this)
                val args = QemuLauncher.args(this, install = !QemuLauncher.isInstalled(this))
                Logs.i(this, "qemu", "launch: " + args.joinToString(" "))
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

    private fun promptIsoDownload() {
        showStatus(
            "Alpine 虚拟机\n\n尚未创建虚拟机。\n将在线下载最新版 Alpine virt ISO（约 70 MB），\n启动后通过 setup-alpine 安装到虚拟磁盘。\n\n安装完成后应用会自动删除 ISO。",
            listOf("下载最新版并开始安装" to { downloadIso() })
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

    private fun copyText(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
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
    override fun readShiftKey(): Boolean = false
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
        val hasIso = IsoManager.hasIso(this)
        val installed = QemuLauncher.isInstalled(this)
        when {
            !installed && hasIso && code == 0 -> showStatus(
                "安装会话已正常结束（退出码 0）。\n\n" +
                    "如果你已在 setup-alpine 中完成安装并写入 /dev/vda，\n" +
                    "点下面的按钮删除安装镜像并从虚拟磁盘启动。",
                listOf(
                    "安装完成，删除镜像" to { finishInstall() },
                    "继续安装（重新挂载镜像）" to { startQemu() },
                    "查看日志" to { showLog() }
                )
            )
            !installed && hasIso -> showStatus(
                "安装会话异常退出（退出码 $code）。\n\n" +
                    "这通常表示 QEMU 没能正常启动或中途出错，\n" +
                    "而不是安装完成。详细输出已写入日志（右上角\n" +
                    "「日志」），其中最后的 QEMU 报错最关键。",
                listOf(
                    "查看日志" to { showLog() },
                    "重新开始安装" to { startQemu() }
                )
            )
            else -> showStatus(
                "虚拟机已停止（退出码 $code）",
                listOf("重新启动" to { startQemu() }, "查看日志" to { showLog() })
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
