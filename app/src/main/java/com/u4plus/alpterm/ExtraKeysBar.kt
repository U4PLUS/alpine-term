package com.u4plus.alpterm

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Termux-style two-row key bar. Every key has the same width so the grid stays even,
 * and presses animate (scale + highlight) the way Termux's own extra-keys row does.
 */
class ExtraKeysBar(context: Context) : LinearLayout(context) {

    interface Listener {
        fun onExtraKey(text: String)
        fun onCtrlStateChanged(active: Boolean)
        fun onAltStateChanged(active: Boolean)
        fun onShiftStateChanged(active: Boolean)
        fun onKeyboardToggle()
    }

    var listener: Listener? = null

    private var ctrlActive = false
    private var altActive = false
    private var shiftActive = false

    private lateinit var ctrlKey: TextView
    private lateinit var altKey: TextView
    private lateinit var shiftKey: TextView

    private class Key(
        val label: String,
        val send: String = "",
        val toggle: Toggle? = null
    )

    private enum class Toggle { CTRL, ALT, SHIFT }

    companion object {
        private const val BG_BAR = 0xFF000000.toInt()
        private const val BG_KEY = 0xFF1C1C1C.toInt()
        private const val BG_KEY_ACTIVE = 0xFF2F4F3A.toInt()
        private const val FG_KEY = 0xFFE6E6E6.toInt()
        private const val FG_KEY_ACTIVE = 0xFF7EE787.toInt()
        private const val KEY_HEIGHT_DP = 40
        private const val GAP_DP = 3
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(BG_BAR)
        isFocusable = false
        isFocusableInTouchMode = false
        setPadding(dp(GAP_DP), dp(GAP_DP), dp(GAP_DP), dp(GAP_DP))

        val row1 = listOf(
            Key("ESC", "\u001b"),
            Key("TAB", "\t"),
            Key("CTRL", toggle = Toggle.CTRL),
            Key("ALT", toggle = Toggle.ALT),
            Key("-", "-"),
            Key("↑", "\u001b[A"),
            Key("⏎", "\r")
        )
        val row2 = listOf(
            Key("INS", "\u001b[2~"),
            Key("END", "\u001b[F"),
            Key("SHIFT", toggle = Toggle.SHIFT),
            Key(":", ":"),
            Key("←", "\u001b[D"),
            Key("↓", "\u001b[B"),
            Key("→", "\u001b[C")
        )
        addRow(row1)
        addRow(row2)
    }

    private fun addRow(keys: List<Key>) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            isFocusable = false
        }
        for (key in keys) {
            val view = makeKey(key)
            val params = LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
            params.setMargins(dp(GAP_DP), dp(GAP_DP), dp(GAP_DP), dp(GAP_DP))
            row.addView(view, params)
        }
        addView(
            row,
            LayoutParams(LayoutParams.MATCH_PARENT, dp(KEY_HEIGHT_DP))
        )
    }

    private fun makeKey(key: Key): TextView {
        val view = TextView(context).apply {
            text = key.label
            gravity = Gravity.CENTER
            textSize = 13f
            setTextColor(FG_KEY)
            isFocusable = false
            isClickable = true
            background = keyBackground(BG_KEY, FG_KEY)
            setOnTouchListener { v, event -> handleTouch(v, event, key) }
        }
        when (key.toggle) {
            Toggle.CTRL -> ctrlKey = view
            Toggle.ALT -> altKey = view
            Toggle.SHIFT -> shiftKey = view
            null -> {}
        }
        return view
    }

    private fun keyBackground(fill: Int, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(7).toFloat()
            setColor(fill)
            setStroke(dp(1), stroke and 0x33FFFFFF)
        }

    private fun handleTouch(view: View, event: MotionEvent, key: Key): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.background = keyBackground(BG_KEY_ACTIVE, FG_KEY_ACTIVE)
                view.animate().scaleX(0.93f).scaleY(0.93f).setDuration(60).start()
            }
            MotionEvent.ACTION_UP -> {
                releaseLook(view, key)
                if (key.toggle == null) {
                    listener?.onExtraKey(key.send)
                } else {
                    toggle(key.toggle)
                }
                view.performClick()
            }
            MotionEvent.ACTION_CANCEL -> releaseLook(view, key)
        }
        return true
    }

    private fun releaseLook(view: View, key: Key) {
        view.animate().scaleX(1f).scaleY(1f).setDuration(60).start()
        view.background = keyBackground(idleFill(key), idleText(key))
    }

    private fun idleFill(key: Key): Int = when (key.toggle) {
        Toggle.CTRL -> if (ctrlActive) BG_KEY_ACTIVE else BG_KEY
        Toggle.ALT -> if (altActive) BG_KEY_ACTIVE else BG_KEY
        Toggle.SHIFT -> if (shiftActive) BG_KEY_ACTIVE else BG_KEY
        null -> BG_KEY
    }

    private fun idleText(key: Key): Int = when (key.toggle) {
        Toggle.CTRL -> if (ctrlActive) FG_KEY_ACTIVE else FG_KEY
        Toggle.ALT -> if (altActive) FG_KEY_ACTIVE else FG_KEY
        Toggle.SHIFT -> if (shiftActive) FG_KEY_ACTIVE else FG_KEY
        null -> FG_KEY
    }

    private fun toggle(which: Toggle) {
        when (which) {
            Toggle.CTRL -> {
                ctrlActive = !ctrlActive
                styleToggle(ctrlKey, ctrlActive)
                listener?.onCtrlStateChanged(ctrlActive)
            }
            Toggle.ALT -> {
                altActive = !altActive
                styleToggle(altKey, altActive)
                listener?.onAltStateChanged(altActive)
            }
            Toggle.SHIFT -> {
                shiftActive = !shiftActive
                styleToggle(shiftKey, shiftActive)
                listener?.onShiftStateChanged(shiftActive)
            }
        }
    }

    private fun styleToggle(view: TextView, active: Boolean) {
        view.background = keyBackground(
            if (active) BG_KEY_ACTIVE else BG_KEY,
            if (active) FG_KEY_ACTIVE else FG_KEY
        )
        view.setTextColor(if (active) FG_KEY_ACTIVE else FG_KEY)
    }

    fun readCtrl(): Boolean = ctrlActive

    fun readAlt(): Boolean = altActive

    fun readShift(): Boolean = shiftActive

    fun reset() {
        ctrlActive = false
        altActive = false
        shiftActive = false
        if (::ctrlKey.isInitialized) styleToggle(ctrlKey, false)
        if (::altKey.isInitialized) styleToggle(altKey, false)
        if (::shiftKey.isInitialized) styleToggle(shiftKey, false)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = dp(KEY_HEIGHT_DP) * 2 + dp(GAP_DP) * 4
        super.onMeasure(
            widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        )
    }
}
