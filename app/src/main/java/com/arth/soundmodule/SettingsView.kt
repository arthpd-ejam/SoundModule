package com.arth.soundmodule

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/** Full-screen settings panel built from simple rows of option chips. */
class SettingsView(ctx: Context, private val onClose: () -> Unit) : LinearLayout(ctx) {

    private val content = LinearLayout(ctx).apply { orientation = VERTICAL }
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun dpi(v: Float) = dp(v).toInt()

    private val cyan = Color.rgb(41, 182, 246)
    private val card = Color.rgb(28, 26, 52)

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.rgb(10, 10, 18))
        isClickable = true
        setPadding(dpi(20f), dpi(10f), dpi(20f), 0)

        val header = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(ctx).apply {
            text = "Settings"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        header.addView(chip("Done", cyan, true) { onClose() })
        addView(header)
        addView(ScrollView(ctx).apply { addView(content); isVerticalScrollBarEnabled = false },
            LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun clear() = content.removeAllViews()

    fun section(title: String) {
        content.addView(TextView(context).apply {
            text = title.uppercase()
            setTextColor(cyan)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.1f
            setPadding(0, dpi(18f), 0, dpi(4f))
        })
    }

    /** A label on the left and a row of chips; tapping a chip selects it. */
    fun options(label: String, choices: List<String>, selected: Int, onSelect: (Int) -> Unit) {
        val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(rowLabel(label))
        val chips = LinearLayout(context).apply { orientation = HORIZONTAL }
        fun build(sel: Int) {
            chips.removeAllViews()
            choices.forEachIndexed { i, c ->
                chips.addView(chip(c, cyan, i == sel) { build(i); onSelect(i) })
            }
        }
        build(selected)
        row.addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(chips) },
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        content.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(6f) })
    }

    fun toggle(label: String, on: Boolean, onChange: (Boolean) -> Unit) =
        options(label, listOf("On", "Off"), if (on) 0 else 1) { onChange(it == 0) }

    fun slider(label: String, value: Int, max: Int, onChange: (Int) -> Unit) {
        val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(rowLabel(label))
        row.addView(SeekBar(context).apply {
            this.max = max
            progress = value
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) onChange(p) }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        content.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(6f) })
    }

    /** A status line with action buttons; returns the status TextView so it can be updated. */
    fun status(label: String, text: String, actions: List<Pair<String, () -> Unit>>): TextView {
        val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(rowLabel(label))
        val tv = TextView(context).apply { this.text = text; setTextColor(Color.WHITE); textSize = 15f }
        row.addView(tv, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        actions.forEach { (t, a) -> row.addView(chip(t, cyan, false) { a() }) }
        content.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(6f) })
        return tv
    }

    fun note(text: String) {
        content.addView(TextView(context).apply {
            this.text = text
            setTextColor(Color.GRAY)
            textSize = 12f
            setPadding(dpi(150f), dpi(2f), 0, 0)
        })
    }

    private fun rowLabel(text: String) = TextView(context).apply {
        this.text = text
        setTextColor(Color.rgb(200, 200, 215))
        textSize = 15f
        layoutParams = LayoutParams(dpi(150f), LayoutParams.WRAP_CONTENT)
    }

    private fun chip(text: String, color: Int, filled: Boolean, onClick: () -> Unit) = TextView(context).apply {
        this.text = text
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (filled) Color.rgb(10, 10, 18) else Color.rgb(200, 200, 215))
        setPadding(dpi(14f), dpi(8f), dpi(14f), dpi(8f))
        background = GradientDrawable().apply {
            cornerRadius = dp(20f)
            if (filled) setColor(color) else { setColor(card); setStroke(dpi(1f), Color.rgb(70, 66, 110)) }
        }
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { rightMargin = dpi(8f) }
        setOnClickListener { onClick() }
    }
}
