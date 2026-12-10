package com.u4plus.alpterm

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent, in-app log. Android's logcat is not reachable without a PC on most
 * devices, so every interesting step is also appended to files/logs/alpterm.log,
 * which the "日志" button in the title bar shows and copies.
 */
object Logs {

    private const val APP_TAG = "AlpineTerm"
    private const val MAX_BYTES = 256 * 1024L

    private val clock = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    fun dir(context: Context): File = File(context.filesDir, "logs").apply { mkdirs() }

    fun file(context: Context): File = File(dir(context), "alpterm.log")

    fun d(context: Context, tag: String, message: String) {
        Log.d(APP_TAG, "$tag: $message")
        append(context, "D/$tag $message")
    }

    fun i(context: Context, tag: String, message: String) {
        Log.i(APP_TAG, "$tag: $message")
        append(context, "I/$tag $message")
    }

    fun w(context: Context, tag: String, message: String) {
        Log.w(APP_TAG, "$tag: $message")
        append(context, "W/$tag $message")
    }

    fun e(context: Context, tag: String, message: String, t: Throwable? = null) {
        Log.e(APP_TAG, "$tag: $message", t)
        val trace = if (t == null) "" else "\n" + Log.getStackTraceString(t)
        append(context, "E/$tag $message$trace")
    }

    private fun append(context: Context, line: String) {
        try {
            val f = file(context)
            if (f.length() > MAX_BYTES) {
                val old = File(dir(context), "alpterm.log.1")
                old.delete()
                f.renameTo(old)
            }
            val time = clock.get()?.format(Date()) ?: ""
            f.appendText("$time $line\n")
        } catch (_: Throwable) {
        }
    }

    /** Saves the terminal transcript of a finished session next to the log. */
    fun dumpTranscript(context: Context, label: String, text: String?): File? {
        if (text.isNullOrBlank()) return null
        return try {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            File(dir(context), "session-$label-$stamp.log").apply { writeText(text) }
        } catch (_: Throwable) {
            null
        }
    }

    fun readTail(context: Context, maxChars: Int = 64 * 1024): String {
        return try {
            val text = file(context).readText()
            if (text.length <= maxChars) text
            else "…(前 ${text.length - maxChars} 字符已省略)…\n" + text.takeLast(maxChars)
        } catch (t: Throwable) {
            "（暂无日志：${t.message}）"
        }
    }

    fun clear(context: Context) {
        file(context).delete()
        File(dir(context), "alpterm.log.1").delete()
    }
}
