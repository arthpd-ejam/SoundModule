package com.arth.soundmodule

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * "Falling notes" learning screen: notes fall onto an on-screen keyboard.
 * Modes: Wait (pauses until you press the right keys), Play along (keeps time, scores hits),
 * Watch (the app plays everything).
 */
class TutorialView(ctx: Context, private val host: Host) : LinearLayout(ctx) {

    interface Host {
        fun tutorialNoteOn(key: Int, velocity: Int)
        fun tutorialNoteOff(key: Int)
        fun tutorialClose()
        fun tutorialChooseSong()
    }

    private enum class Mode(val label: String) { WAIT("Wait for me"), PLAY_ALONG("Play along"), WATCH("Watch") }

    private val hands = listOf("Both hands", "Right hand", "Left hand")
    private val speeds = listOf(1.0, 0.75, 0.5)

    private var song: TutorialSong? = null
    private var mode = Mode.WAIT
    private var handIdx = 0
    private var speedIdx = 0

    private var time = LEAD_IN
    private var playing = false
    private var waiting = false
    private var lastFrameNs = 0L
    private var nextAuto = 0
    private val autoActive = mutableListOf<TutorialNote>()
    private val userDown = BooleanArray(128)
    private var hits = 0
    private var misses = 0

    private val btnSong: Button
    private val btnPlay: Button
    private val btnMode: Button
    private val btnHands: Button
    private val btnSpeed: Button
    private val tvScore: TextView
    private val notesView = NotesView(ctx)

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.rgb(18, 18, 22))
        isClickable = true // swallow touches meant for the screen underneath

        val bar = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun button(text: String, onClick: () -> Unit) = Button(ctx).apply {
            this.text = text
            isAllCaps = false
            setOnClickListener { onClick() }
            bar.addView(this)
        }
        button("✕") { stop(); host.tutorialClose() }
        btnSong = button("Choose song ▾") { pause(); host.tutorialChooseSong() }
        btnPlay = button("▶ Play") { if (playing) pause() else play() }
        button("⟲ Restart") { restart() }
        btnMode = button(mode.label) {
            mode = Mode.values()[(mode.ordinal + 1) % Mode.values().size]
            restart()
        }
        btnHands = button(hands[handIdx]) {
            handIdx = (handIdx + 1) % hands.size
            restart()
        }
        btnSpeed = button("Speed 100%") {
            speedIdx = (speedIdx + 1) % speeds.size
            updateLabels()
        }
        tvScore = TextView(ctx).apply {
            setTextColor(Color.LTGRAY)
            textSize = 14f
            setPadding(24, 0, 24, 0)
        }
        bar.addView(tvScore)

        addView(HorizontalScrollView(ctx).apply { addView(bar) }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(notesView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        updateLabels()
    }

    // ---------------------------------------------------------------- public API

    fun setSong(s: TutorialSong) {
        stop()
        song = s
        btnSong.text = "${s.title} ▾"
        restart()
    }

    val hasSong get() = song != null

    fun userNoteOn(key: Int) {
        if (key !in 0..127) return
        userDown[key] = true
        val s = song ?: return
        if (mode == Mode.WATCH) return
        // Match the closest pending note for this key that is due (or nearly due).
        val window = if (mode == Mode.WAIT) 0.35 else 0.2
        var best: TutorialNote? = null
        for (n in s.notes) {
            if (n.start > time + window) break
            if (n.key != key || n.state != 0 || !isUserNote(n)) continue
            if (mode == Mode.PLAY_ALONG && n.start < time - window) continue
            if (best == null || abs(n.start - time) < abs(best.start - time)) best = n
        }
        best?.let { it.state = 1; hits++ }
        if (!playing && mode == Mode.WAIT) play()
        updateLabels()
        notesView.invalidate()
    }

    fun userNoteOff(key: Int) {
        if (key in 0..127) userDown[key] = false
        notesView.invalidate()
    }

    fun stop() {
        playing = false
        releaseAuto()
        Choreographer.getInstance().removeFrameCallback(frame)
        updateLabels()
    }

    // ---------------------------------------------------------------- transport

    private fun play() {
        val s = song ?: return
        if (time >= s.duration + 0.5) restart()
        playing = true
        lastFrameNs = 0L
        Choreographer.getInstance().removeFrameCallback(frame)
        Choreographer.getInstance().postFrameCallback(frame)
        updateLabels()
    }

    private fun pause() {
        playing = false
        releaseAuto()
        updateLabels()
    }

    private fun restart() {
        stop()
        song?.reset()
        time = LEAD_IN
        nextAuto = 0
        hits = 0
        misses = 0
        waiting = false
        updateLabels()
        notesView.invalidate()
    }

    private fun releaseAuto() {
        autoActive.forEach { host.tutorialNoteOff(it.key) }
        autoActive.clear()
    }

    private fun isUserNote(n: TutorialNote): Boolean = when {
        mode == Mode.WATCH -> false
        handIdx == 1 -> n.hand == 0
        handIdx == 2 -> n.hand == 1
        else -> true
    }

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(nowNs: Long) {
            if (!playing) return
            val dt = if (lastFrameNs == 0L) 0.0 else min(0.1, (nowNs - lastFrameNs) / 1e9)
            lastFrameNs = nowNs
            step(dt * speeds[speedIdx])
            notesView.invalidate()
            if (playing) Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun step(dt: Double) {
        val s = song ?: return
        var t = time + dt

        if (mode == Mode.WAIT) {
            // Stop at the next chord the player hasn't played yet.
            val next = s.notes.firstOrNull { it.state == 0 && isUserNote(it) }
            waiting = next != null && t >= next.start
            if (waiting) t = next!!.start
        } else waiting = false

        // Auto-play notes that belong to the app (other hand, or everything in Watch mode).
        while (nextAuto < s.notes.size && s.notes[nextAuto].start <= t) {
            val n = s.notes[nextAuto]
            if (!isUserNote(n)) {
                n.state = 1
                host.tutorialNoteOn(n.key, n.velocity)
                autoActive.add(n)
            }
            nextAuto++
        }
        val ended = autoActive.filter { it.end <= t }
        ended.forEach { host.tutorialNoteOff(it.key) }
        autoActive.removeAll(ended)

        if (mode == Mode.PLAY_ALONG) {
            for (n in s.notes) {
                if (n.start > t - 0.2) break
                if (n.state == 0 && isUserNote(n)) { n.state = 2; misses++ }
            }
        }
        time = t
        if (time > s.duration + 1.0) {
            pause()
            time = s.duration + 1.0
        }
        updateLabels()
    }

    private fun updateLabels() {
        btnPlay.text = if (playing) "❚❚ Pause" else "▶ Play"
        btnMode.text = mode.label
        btnHands.text = hands[handIdx]
        btnSpeed.text = "Speed ${(speeds[speedIdx] * 100).toInt()}%"
        val s = song
        tvScore.text = when {
            s == null -> "Pick a song to start"
            mode == Mode.WATCH -> "Watching"
            else -> {
                val total = s.notes.count { isUserNote(it) }
                val done = time > s.duration
                val base = "✓ $hits / $total" + if (mode == Mode.PLAY_ALONG) "   ✗ $misses" else ""
                if (done) "$base   — finished!" else base
            }
        }
    }

    // ---------------------------------------------------------------- drawing

    private inner class NotesView(ctx: Context) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        private val rect = RectF()
        private val blackPattern = booleanArrayOf(false, true, false, true, false, false, true, false, true, false, true, false)
        private val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

        private val colRight = Color.rgb(79, 195, 247)
        private val colLeft = Color.rgb(255, 183, 77)
        private val colHit = Color.rgb(102, 187, 106)
        private val colMiss = Color.rgb(239, 83, 80)
        private val colUser = Color.rgb(171, 71, 188)

        private fun isBlack(k: Int) = blackPattern[k % 12]

        /** Keyboard range: at least C2–C7 (61 keys), widened to fit the song. */
        private fun range(): Pair<Int, Int> {
            val s = song
            var lo = 36
            var hi = 96
            if (s != null && s.notes.isNotEmpty()) {
                lo = min(lo, s.minKey - s.minKey % 12)
                hi = max(hi, s.maxKey + (12 - s.maxKey % 12) % 12)
            }
            return lo to hi
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val (lo, hi) = range()
            val whiteCount = (lo..hi).count { !isBlack(it) }
            val ww = w / whiteCount
            val kbH = h * 0.24f
            val hitY = h - kbH
            val secondsVisible = 3.0
            val pps = hitY / secondsVisible

            // x position and width of any key
            val whiteIndex = IntArray(128)
            var wi = 0
            for (k in lo..hi) { whiteIndex[k] = wi; if (!isBlack(k)) wi++ }
            fun keyX(k: Int): Float = if (!isBlack(k)) whiteIndex[k] * ww else whiteIndex[k] * ww - ww * 0.3f
            fun keyW(k: Int): Float = if (!isBlack(k)) ww else ww * 0.6f

            // Octave guide lines
            paint.color = Color.argb(40, 255, 255, 255)
            for (k in lo..hi) if (k % 12 == 0) c.drawRect(keyX(k), 0f, keyX(k) + 1.5f, hitY, paint)

            // Falling notes
            val s = song
            if (s != null) {
                for (n in s.notes) {
                    if (n.start > time + secondsVisible) break
                    if (n.end < time - 0.3 || n.key < lo || n.key > hi) continue
                    val yBottom = (hitY - (n.start - time) * pps).toFloat()
                    val yTop = (hitY - (n.end - time) * pps).toFloat()
                    val x = keyX(n.key)
                    rect.set(x + 2f, yTop, x + keyW(n.key) - 2f, min(yBottom, hitY))
                    if (rect.bottom <= rect.top) continue
                    val base = if (n.hand == 0) colRight else colLeft
                    paint.color = when (n.state) {
                        1 -> if (isUserNote(n)) colHit else base
                        2 -> colMiss
                        else -> base
                    }
                    paint.alpha = if (isUserNote(n) || mode == Mode.WATCH) 255 else 110
                    c.drawRoundRect(rect, 8f, 8f, paint)
                }
            }

            // Hit line
            paint.color = if (waiting) Color.rgb(255, 235, 59) else Color.argb(160, 255, 255, 255)
            paint.alpha = 255
            c.drawRect(0f, hitY - 3f, w, hitY, paint)

            // Keys lit by the song (notes sounding now)
            val lit = IntArray(128) { -1 }
            if (s != null) {
                for (n in s.notes) {
                    if (n.start > time) break
                    if (n.end > time && n.key in lo..hi) lit[n.key] = n.hand
                }
            }
            // Expected keys while waiting
            val expected = BooleanArray(128)
            if (waiting && s != null) {
                val next = s.notes.firstOrNull { it.state == 0 && isUserNote(it) }
                if (next != null) s.notes.filter { it.state == 0 && isUserNote(it) && it.start - next.start < 0.05 && it.start >= next.start }
                    .forEach { expected[it.key] = true }
            }

            fun keyColor(k: Int, default: Int): Int = when {
                userDown[k] -> colUser
                expected[k] -> Color.rgb(255, 235, 59)
                lit[k] == 0 -> colRight
                lit[k] == 1 -> colLeft
                else -> default
            }
            // White keys
            for (k in lo..hi) {
                if (isBlack(k)) continue
                val x = keyX(k)
                paint.color = keyColor(k, Color.WHITE)
                rect.set(x + 1f, hitY, x + ww - 1f, h)
                c.drawRoundRect(rect, 6f, 6f, paint)
                if (k % 12 == 0) {
                    text.color = Color.DKGRAY
                    text.textSize = min(ww * 0.45f, 28f)
                    c.drawText(names[0] + (k / 12 - 1), x + ww / 2, h - 10f, text)
                }
            }
            // Black keys
            for (k in lo..hi) {
                if (!isBlack(k)) continue
                val x = keyX(k)
                paint.color = keyColor(k, Color.rgb(30, 30, 30))
                rect.set(x, hitY, x + ww * 0.6f, hitY + kbH * 0.62f)
                c.drawRoundRect(rect, 4f, 4f, paint)
            }

            // Hints
            if (s == null) {
                text.color = Color.LTGRAY
                text.textSize = 40f
                c.drawText("Tap \"Choose song\" to pick a demo or your own MIDI file", w / 2, hitY / 2, text)
            } else if (!playing && time <= LEAD_IN) {
                text.color = Color.LTGRAY
                text.textSize = 36f
                val hint = if (mode == Mode.WAIT) "Press ▶ Play or just start playing" else "Press ▶ Play"
                c.drawText(hint, w / 2, hitY / 2, text)
            }
        }
    }

    companion object {
        private const val LEAD_IN = -2.0
    }
}
