package com.arth.soundmodule

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max

/**
 * Note reading game: a note appears on the grand staff, answer with your keyboard
 * or the on-screen buttons.
 */
class NoteGameView(
    ctx: Context,
    private val prefs: SharedPreferences,
    private val playNote: (Int) -> Unit,
    private val onClose: () -> Unit,
) : LinearLayout(ctx) {

    private val main = Handler(Looper.getMainLooper())
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun dpi(v: Float) = dp(v).toInt()
    private val cyan = Color.rgb(41, 182, 246)
    private val green = Color.rgb(46, 160, 90)
    private val red = Color.rgb(220, 60, 60)

    private val letters = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    private val solfege = arrayOf("Do", "Do#", "Re", "Re#", "Mi", "Fa", "Fa#", "Sol", "Sol#", "La", "La#", "Ti")
    private fun nm(k: Int) = (if (prefs.getInt("noteNames", 1) == 2) solfege else letters)[k % 12]
    private fun black(k: Int) = when (k % 12) { 1, 3, 6, 8, 10 -> true; else -> false }

    // settings
    private var clef = prefs.getInt("gameClef", 0)      // 0 treble, 1 bass, 2 both
    private var level = prefs.getInt("gameLevel", 0)    // 0 easy, 1 medium, 2 hard
    private var exact = prefs.getBoolean("gameExact", false)

    // state
    private var target = 60
    private var answered = false
    private var shownAt = 0L
    private var correct = 0
    private var total = 0
    private var streak = 0
    private var timeSum = 0L
    private var feedback = ""
    private var feedbackColor = Color.WHITE
    private var wrongKey = -1

    private val staff = StaffCanvas(ctx)
    private val tvScore = TextView(ctx)
    private val answerRow = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER }
    private val optionRow = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.rgb(10, 10, 18))
        isClickable = true
        setPadding(dpi(16f), dpi(8f), dpi(16f), dpi(8f))

        val header = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(ctx).apply {
            text = "🎯 Note reading"
            setTextColor(Color.WHITE); textSize = 22f; typeface = Typeface.DEFAULT_BOLD
        })
        tvScore.apply { setTextColor(Color.rgb(255, 202, 40)); textSize = 15f; setPadding(dpi(16f), 0, dpi(8f), 0) }
        header.addView(tvScore, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        header.addView(chip("Done", true) { onClose() })
        addView(header)
        addView(HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; addView(optionRow) },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(6f) })
        addView(staff, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dpi(8f); bottomMargin = dpi(8f) })
        addView(HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; addView(answerRow) },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        buildOptions()
        buildAnswers()
        next()
    }

    /** Call when shown, to restart the round. */
    fun start() {
        correct = 0; total = 0; streak = 0; timeSum = 0
        buildAnswers()
        next()
    }

    // ---------------------------------------------------------------- game logic

    private fun pool(): List<Int> {
        val treble = when (level) { 0 -> 64..77; else -> 57..84 }   // E4–F5 / A3–C6
        val bass = when (level) { 0 -> 43..57; else -> 36..64 }     // G2–A3 / C2–E4
        val ranges = when (clef) { 0 -> listOf(treble); 1 -> listOf(bass); else -> listOf(treble, bass) }
        return ranges.flatMap { r -> r.filter { level == 2 || !black(it) } }.distinct()
    }

    private fun next() {
        val p = pool()
        var t: Int
        do { t = p.random() } while (p.size > 1 && t == target)
        target = t
        answered = false
        wrongKey = -1
        feedback = ""
        shownAt = SystemClock.uptimeMillis()
        updateScore()
        staff.invalidate()
    }

    /** Answer from the MIDI keyboard. */
    fun onKey(key: Int) {
        if (answered) return
        val ok = if (exact) key == target else key % 12 == target % 12
        answer(ok, key)
    }

    private fun answer(ok: Boolean, given: Int) {
        answered = true
        total++
        val octave = target / 12 - 1
        if (ok) {
            correct++; streak++
            timeSum += SystemClock.uptimeMillis() - shownAt
            feedback = "✓ ${nm(target)}$octave"
            feedbackColor = green
            val best = prefs.getInt("gameBestStreak", 0)
            if (streak > best) prefs.edit().putInt("gameBestStreak", streak).apply()
            playNote(target)
            main.postDelayed({ next() }, 650)
        } else {
            streak = 0
            wrongKey = given
            feedback = "✗ It was ${nm(target)}$octave"
            feedbackColor = red
            playNote(target)
            main.postDelayed({ next() }, 1600)
        }
        updateScore()
        staff.invalidate()
    }

    private fun updateScore() {
        val avg = if (correct > 0) "%.1fs".format(timeSum / 1000.0 / correct) else "–"
        tvScore.text = "✓ $correct / $total    🔥 $streak    best ${prefs.getInt("gameBestStreak", 0)}    avg $avg"
    }

    // ---------------------------------------------------------------- options + answer buttons

    private fun buildOptions() {
        optionRow.removeAllViews()
        fun group(label: String, items: List<String>, sel: Int, onPick: (Int) -> Unit) {
            optionRow.addView(TextView(context).apply { text = label; setTextColor(Color.GRAY); textSize = 13f; setPadding(0, 0, dpi(6f), 0) })
            items.forEachIndexed { i, s -> optionRow.addView(chip(s, i == sel) { onPick(i); buildOptions(); buildAnswers(); next() }) }
            optionRow.addView(View(context), LayoutParams(dpi(14f), 1))
        }
        group("Clef", listOf("Treble", "Bass", "Both"), clef) { clef = it; prefs.edit().putInt("gameClef", it).apply() }
        group("Level", listOf("Easy", "Medium", "Hard (♯)"), level) { level = it; prefs.edit().putInt("gameLevel", it).apply() }
        group("Keyboard answer", listOf("Any octave", "Exact key"), if (exact) 1 else 0) { exact = it == 1; prefs.edit().putBoolean("gameExact", exact).apply() }
    }

    private fun buildAnswers() {
        answerRow.removeAllViews()
        val keys = if (level == 2) (0..11).toList() else listOf(0, 2, 4, 5, 7, 9, 11)
        for (pc in keys) {
            answerRow.addView(TextView(context).apply {
                text = (if (prefs.getInt("noteNames", 1) == 2) solfege else letters)[pc]
                textSize = 20f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(if (pc in listOf(1, 3, 6, 8, 10)) Color.WHITE else Color.rgb(20, 20, 30))
                background = GradientDrawable().apply {
                    cornerRadius = dp(12f)
                    setColor(if (pc in listOf(1, 3, 6, 8, 10)) Color.rgb(45, 42, 75) else Color.rgb(240, 240, 245))
                }
                setPadding(dpi(6f), dpi(12f), dpi(6f), dpi(12f))
                setOnClickListener { if (!answered) answer(pc == target % 12, target - target % 12 + pc) }
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dpi(6f) })
        }
    }

    private fun chip(text: String, filled: Boolean, onClick: () -> Unit) = TextView(context).apply {
        this.text = text
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (filled) Color.rgb(10, 10, 18) else Color.rgb(210, 210, 225))
        setPadding(dpi(12f), dpi(7f), dpi(12f), dpi(7f))
        background = GradientDrawable().apply {
            cornerRadius = dp(18f)
            if (filled) setColor(cyan) else { setColor(Color.rgb(40, 37, 70)); setStroke(dpi(1f), Color.rgb(80, 76, 120)) }
        }
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { rightMargin = dpi(6f) }
        setOnClickListener { onClick() }
    }

    // ---------------------------------------------------------------- staff drawing

    private inner class StaffCanvas(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true }
        private val clefP = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        private val diat = intArrayOf(0, 0, 1, 1, 2, 3, 3, 4, 4, 5, 5, 6)
        private fun stepOf(k: Int) = (k / 12 - 1) * 7 + diat[k % 12]

        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            p.color = Color.rgb(246, 243, 235)
            r.set(0f, 0f, w, h); c.drawRoundRect(r, dp(16f), dp(16f), p)
            val sp = h / 17f
            val midY = h / 2f
            fun y(step: Int) = midY - (step - 28) * sp / 2f
            val left = w * 0.18f
            val right = w * 0.82f
            p.color = Color.rgb(60, 60, 70)
            p.strokeWidth = max(2f, sp * 0.08f)
            val lines = when (clef) { 0 -> intArrayOf(30, 32, 34, 36, 38); 1 -> intArrayOf(18, 20, 22, 24, 26); else -> intArrayOf(30, 32, 34, 36, 38, 18, 20, 22, 24, 26) }
            for (st in lines) c.drawLine(left, y(st), right, y(st), p)
            clefP.color = Color.rgb(40, 40, 50)
            val glyph = clefP.hasGlyph("𝄞")
            if (clef != 1) {
                if (glyph) { clefP.textSize = sp * 6.2f; c.drawText("𝄞", left + sp * 0.3f, y(30) + sp * 1.4f, clefP) }
                else { clefP.textSize = sp * 1.8f; clefP.isFakeBoldText = true; c.drawText("G", left + sp * 0.5f, y(32) + sp * 0.6f, clefP) }
            }
            if (clef != 0) {
                if (glyph) { clefP.textSize = sp * 3.2f; c.drawText("𝄢", left + sp * 0.3f, y(24) + sp * 1.5f, clefP) }
                else { clefP.textSize = sp * 1.8f; clefP.isFakeBoldText = true; c.drawText("F", left + sp * 0.5f, y(24) + sp * 0.6f, clefP) }
            }
            // the note
            val x = (left + right) / 2f
            val st = stepOf(target)
            val ny = y(st)
            p.color = Color.rgb(60, 60, 70)
            val inTreble = target >= 60 && clef != 1 || clef == 0
            if (inTreble) {
                var l = 28; while (l >= st) { c.drawLine(x - sp * 1.2f, y(l), x + sp * 1.2f, y(l), p); l -= 2 }
                l = 40; while (l <= st) { c.drawLine(x - sp * 1.2f, y(l), x + sp * 1.2f, y(l), p); l += 2 }
            } else {
                var l = 16; while (l >= st) { c.drawLine(x - sp * 1.2f, y(l), x + sp * 1.2f, y(l), p); l -= 2 }
                l = 28; while (l <= st) { c.drawLine(x - sp * 1.2f, y(l), x + sp * 1.2f, y(l), p); l += 2 }
            }
            p.color = when { !answered -> Color.rgb(25, 25, 35); feedbackColor == green -> green; else -> red }
            p.style = Paint.Style.STROKE
            p.strokeWidth = sp * 0.22f
            c.save(); c.rotate(-20f, x, ny)
            r.set(x - sp * 0.75f, ny - sp * 0.5f, x + sp * 0.75f, ny + sp * 0.5f)
            c.drawOval(r, p)
            c.restore()
            p.style = Paint.Style.FILL
            if (black(target)) {
                t.textSize = sp * 1.6f; t.color = p.color
                c.drawText("#", x - sp * 2f, ny + sp * 0.55f, t)
            }
            // feedback
            if (feedback.isNotEmpty()) {
                t.textSize = sp * 1.6f
                t.color = feedbackColor
                c.drawText(feedback, w * 0.5f, sp * 1.8f, t)
            } else {
                t.textSize = sp * 0.9f
                t.color = Color.rgb(120, 120, 135)
                c.drawText("Play this note on your keyboard, or tap its name below", w * 0.5f, sp * 1.4f, t)
            }
        }
    }
}
