package com.u4plus.alpterm

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Termux-style extra keys bar: ESC, CTRL, ALT, TAB, arrows and a soft-keyboard toggle.
 *
 * The bar never takes focus, so tapping a key does not close the keyboard. CTRL and ALT
 * are sticky toggles, matching Termux behaviour.
 */
class ExtraKeysBar(context: Context) : HorizontalScrollView(context) {

    interface Listener {
        fun onExtraKey(bytes: ByteArray)
        fun onCtrlStateChanged(pressed: Boolean)
        fun onAltStateChanged(pressed: Boolean)
        fun onKeyboardToggle()
    }

    var listener: Listener? = null

    private val row = LinearLayout(context)
    private lateinit var ctrlKey: TextView
    private lateinit var altKey: TextView
    private var ctrlPressed = false
    private var altPressed = false

    init {
        isHorizontalScrollBarEnabled = false
        setBackgroundColor(Color.parseColor("#101410"))
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        addView(row, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))

        addKey("ESC") { listener?.onExtraKey(byteArrayOf(0x1b)) }
        ctrlKey = addKey("CTRL") {
            ctrlPressed = !ctrlPressed
            paint(ctrlKey, ctrlPressed)
            listener?.onCtrlStateChanged(ctrlPressed)
        }
        altKey = addKey("ALT") {
            altPressed = !altPressed
            paint(altKey, altPressed)
            listener?.onAltStateChanged(altPressed)
        }
        addKey("TAB") { listener?.onExtraKey(byteArrayOf(0x09)) }
        addKey("↑") { listener?.onExtraKey("\u001b[A".toByteArray()) }
        addKey("↓") { listener?.onExtraKey("\u001b[B".toByteArray()) }
        addKey("←") { listener?.onExtraKey("\u001b[D".toByteArray()) }
        addKey("→") { listener?.onExtraKey("\u001b[C".toByteArray()) }
        addKey("⌨") { listener?.onKeyboardToggle() }
    }

    private fun addKey(label: String, onClick: () -> Unit): TextView {
        val tv = TextView(context).apply {
            text = label
            setTextColor(Color.parseColor("#7EE787"))
            textSize = 13f
            gravity = Gravity.CENTER
            val h = dp(9)
            val v = dp(5)
            setPadding(h, v, h, v)
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = true
            setOnClickListener { onClick() }
        }
        row.addView(
            tv,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        return tv
    }

    private fun paint(key: TextView, on: Boolean) {
        key.setBackgroundColor(if (on) Color.parseColor("#2E7D32") else Color.TRANSPARENT)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    fun reset() {
        ctrlPressed = false
        altPressed = false
        paint(ctrlKey, false)
        paint(altKey, false)
    }
}
