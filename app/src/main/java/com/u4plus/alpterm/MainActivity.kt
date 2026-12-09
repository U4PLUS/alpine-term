package com.u4plus.alpterm

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient

class MainActivity : Activity(), TerminalViewClient, TerminalSessionClient, ExtraKeysBar.Listener {

    companion object {
        private const val TAG = "AlpineTerm"
        private const val MIN_FONT_PX = 8
        private const val MAX_FONT_PX = 80
        private const val REQ_STORAGE = 1001
    }

    private lateinit var root: FrameLayout
    private lateinit var column: LinearLayout
    private lateinit var status: TextView
    private lateinit var extraKeys: ExtraKeysBar
    private var terminalView: TerminalView? = null
    private var session: TerminalSession? = null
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
        status = TextView(this).apply {
            setTextColor(Color.parseColor("#7EE787"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        extraKeys = ExtraKeysBar(this).apply {
            listener = this@MainActivity
            visibility = LinearLayout.GONE
        }

        root.addView(status, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        setContentView(root)

        ensureStoragePermission()

        // Track IME visibility so a tap can bring the keyboard back after the user
        // dismissed it, without toggling it away when it is already open.
        root.viewTreeObserver.addOnGlobalLayoutListener {
            root.getWindowVisibleDisplayFrame(visibleFrame)
            val screenHeight = resources.displayMetrics.heightPixels
            imeVisible = screenHeight - visibleFrame.bottom > screenHeight * 0.15
        }

        if (Installer.isInstalled(this)) {
            startSession()
        } else {
            installThenStart()
        }
    }

    private fun installThenStart() {
        status.text = "正在安装 Alpine…\n首次启动需要几秒钟"
        Thread {
            try {
                Installer.install(this) { message ->
                    runOnUiThread { status.text = "正在安装 Alpine…\n$message" }
                }
                runOnUiThread {
                    if (!isFinishing) startSession()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "install failed", t)
                runOnUiThread {
                    status.text = "安装失败：${t.message}\n\n清除应用数据后可重试。"
                }
            }
        }.start()
    }

    private fun startSession() {
        Installer.ensureConfigured(this)
        val args = ProotLauncher.args(this)
        val env = ProotLauncher.env(this)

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

        column.removeAllViews()
        column.addView(
            view,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        column.addView(
            extraKeys,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        extraKeys.visibility = LinearLayout.VISIBLE
        extraKeys.reset()
        ctrlDown = false
        altDown = false

        root.removeAllViews()
        root.addView(
            column,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        val s = TerminalSession(args[0], filesDir.absolutePath, args, env, 2000, this)
        session = s
        view.attachSession(s)
        view.requestFocus()
        view.postDelayed({ requestKeyboard() }, 350)
    }

    private fun restartSession() {
        session?.finishIfRunning()
        session = null
        terminalView = null
        root.removeAllViews()
        root.addView(status, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        status.setOnClickListener(null)
        status.text = "正在重新启动…"
        startSession()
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
        moveTaskToBack(true)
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
        if (finishedSession === session) {
            val code = finishedSession.exitStatus
            Toast.makeText(this, "会话已结束（退出码 $code）", Toast.LENGTH_LONG).show()
            runOnUiThread {
                root.removeAllViews()
                root.addView(status, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
                status.text = "会话已结束（退出码 $code）\n点按此处重新启动"
                status.setOnClickListener { restartSession() }
            }
        }
    }

    override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("terminal", text))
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
        Log.e(TAG, "$tag: $message")
    }

    override fun logWarn(tag: String, message: String) {
        Log.w(TAG, "$tag: $message")
    }

    override fun logInfo(tag: String, message: String) {
        Log.i(TAG, "$tag: $message")
    }

    override fun logDebug(tag: String, message: String) {
        Log.d(TAG, "$tag: $message")
    }

    override fun logVerbose(tag: String, message: String) {
        Log.v(TAG, "$tag: $message")
    }

    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
        Log.e(TAG, "$tag: $message", e)
    }

    override fun logStackTrace(tag: String, e: Exception) {
        Log.e(TAG, tag, e)
    }
}
