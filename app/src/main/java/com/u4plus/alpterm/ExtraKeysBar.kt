package com.u4plus.alpterm

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Extra key bar laid out like Termux's default `extra-keys` property:
 *
 *   [['ESC','/',{key: '-', popup: '|'},'HOME','UP','END','PGUP'],
 *    ['TAB','CTRL','ALT','LEFT','DOWN','RIGHT','PGDN']]
 *
 * plus a keyboard toggle key. Keys are plain views that never take focus, so tapping
 * them keeps the IME (and text input) attached to the TerminalView.
 */
class ExtraKeysBar(context: Context) : LinearLayout(context) {

    interface Listener {
        fun onExtraKey(text: String)
        fun onCtrlStateChanged(active: Boolean)
        fun onAltStateChanged(active: Boolean)
        fun onKeyboardToggle()
    }

    var listener: Listener? = null

    private var ctrlActive = false
    private var altActive = false
    private lateinit var ctrlKey: TextView
    private lateinit var altKey: TextView

    private data class Key(val label: String, val send: String, val popup: String? = null)

    init {
        orientation = VERTICAL
        setBackgroundColor(0xFF181818.toInt())
        isFocusable = false
        isFocusableInTouchMode = false

        addRow(
            listOf(
                key(Key("ESC", "\u001b")),
                key(Key("/", "/")),
                key(Key("-", "-", "|")),
                key(Key("HOME", "\u001b[H")),
                key(Key("\u2191", "\u001b[A")),
                key(Key("END", "\u001b[F")),
                key(Key("PGUP", "\u001b[5~"))
            )
        )

        ctrlKey = key(Key("CTRL", ""))
        altKey = key(Key("ALT", ""))
        ctrlKey.setOnClickListener { setCtrl(!ctrlActive) }
        altKey.setOnClickListener { setAlt(!altActive) }

        addRow(
            listOf(
                key(Key("TAB", "\t")),
                ctrlKey,
                altKey,
                key(Key("\u2190", "\u001b[D")),
                key(Key("\u2193", "\u001b[B")),
                key(Key("\u2192", "\u001b[C")),
                key(Key("PGDN", "\u001b[6~")),
                key(Key("\u2328", "")).also { kb ->
                    kb.contentDescription = "Show or hide keyboard"
                    kb.setOnClickListener { listener?.onKeyboardToggle() }
                }
            )
        )
    }

    fun readCtrl(): Boolean = ctrlActive

    fun readAlt(): Boolean = altActive

    /** Clears sticky modifiers, e.g. when a new session starts. */
    fun reset() {
        setCtrl(false)
        setAlt(false)
    }

    private fun setCtrl(active: Boolean) {
        ctrlActive = active
        styleToggle(ctrlKey, active)
        listener?.onCtrlStateChanged(active)
    }

    private fun setAlt(active: Boolean) {
        altActive = active
        styleToggle(altKey, active)
        listener?.onAltStateChanged(active)
    }

    private fun styleToggle(view: TextView, active: Boolean) {
        view.setBackgroundColor(if (active) 0xFF7F7F7F.toInt() else 0xFF2A2A2A.toInt())
        view.setTextColor(if (active) 0xFF80DEEA.toInt() else 0xFFE6E6E6.toInt())
    }

    private fun addRow(keys: List<TextView>) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            layoutParams = LayoutParams(MATCH_PARENT, dp(34))
        }
        for (k in keys) {
            k.layoutParams = LayoutParams(0, MATCH_PARENT, 1f)
            row.addView(k)
        }
        addView(row)
    }

    private fun key(key: Key): TextView {
        val view = TextView(context).apply {
            text = key.label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(0xFFE6E6E6.toInt())
            setBackgroundColor(0xFF2A2A2A.toInt())
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = true
            setPadding(dp(1), 0, dp(1), 0)
            layoutParams = LayoutParams(0, MATCH_PARENT, 1f)
        }
        view.setOnClickListener {
            listener?.onExtraKey(key.send)
        }
        if (key.popup != null) {
            view.setOnLongClickListener {
                listener?.onExtraKey(key.popup!!)
                true
            }
        }
        return view
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(dp(68), MeasureSpec.EXACTLY))
    }
}
