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
        fun tutorialFx(kind: Int)
        fun tutorialPrefs(): android.content.SharedPreferences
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
    private var combo = 0
    private var misses = 0

    private val btnSong: Button
    private val btnPlay: Button
    private val btnMode: Button
    private val btnHands: Button
    private val btnSpeed: Button
    private val tvScore: TextView
    private val btnFx: Button
    private var fxOn = true
    private val notesView = NotesView(ctx)

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.rgb(10, 10, 18))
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
        btnFx = button("") {
            fxOn = !fxOn
            host.tutorialPrefs().edit().putBoolean("fxSounds", fxOn).apply()
            updateLabels()
        }
        fxOn = host.tutorialPrefs().getBoolean("fxSounds", true)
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
        if (best != null) {
            best.state = 1
            hits++
            combo++
            notesView.hit(key, combo)
            if (fxOn) host.tutorialFx(if (combo >= 5 && combo % 5 == 0) 3 else 1)
        } else if (time > LEAD_IN || playing) {
            combo = 0
            notesView.wrong(key)
            if (fxOn) host.tutorialFx(2)
        }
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
        combo = 0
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
                if (n.state == 0 && isUserNote(n)) { n.state = 2; misses++; combo = 0; notesView.missed(); if (fxOn) host.tutorialFx(2) }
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
        btnFx.text = if (fxOn) "🔔 Effects on" else "🔕 Effects off"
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
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true }
        private val rect = RectF()
        private val blackPattern = booleanArrayOf(false, true, false, true, false, false, true, false, true, false, true, false)
        private val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

        private val colRight = Color.rgb(41, 182, 246)
        private val colLeft = Color.rgb(255, 167, 38)
        private val colHit = Color.rgb(105, 240, 174)
        private val colMiss = Color.rgb(255, 82, 82)
        private val colGold = Color.rgb(255, 238, 88)

        private var bgShader: android.graphics.Shader? = null

        // ---- effects ----
        private inner class Particle(var x: Float, var y: Float, var vx: Float, var vy: Float, var life: Float, val maxLife: Float, val color: Int, val size: Float)
        private val particles = ArrayList<Particle>()
        /** key → (time left, color) for the hit/wrong flash on the keyboard */
        private val flashLeft = FloatArray(128)
        private val flashColor = IntArray(128)
        private var popup = ""
        private var popupColor = Color.WHITE
        private var popupLeft = 0f
        private var shake = 0f
        private var lastNs = 0L
        private val rnd = java.util.Random()

        init {
            // Glow (shadow layers) on shapes needs software rendering before Android 9.
            if (android.os.Build.VERSION.SDK_INT < 28) setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        fun handColor(hand: Int) = if (hand == 0) colRight else colLeft

        fun hit(key: Int, combo: Int) {
            flash(key, colHit)
            burst(key, colHit, 22)
            if (combo >= 5 && combo % 5 == 0) showPopup("$combo combo!", colGold) else if (combo >= 2) showPopup("Perfect", colHit)
        }

        fun wrong(key: Int) {
            flash(key, colMiss)
            burst(key, colMiss, 10)
            shake = 0.25f
            showPopup("Oops", colMiss)
        }

        fun missed() = showPopup("Miss", colMiss)

        private fun showPopup(t: String, c: Int) { popup = t; popupColor = c; popupLeft = 0.7f }

        private fun flash(key: Int, color: Int) {
            if (key !in 0..127) return
            flashLeft[key] = 0.45f
            flashColor[key] = color
            postInvalidateOnAnimation()
        }

        private var lastKeyCenter = FloatArray(128)
        private var lastHitY = 0f

        private fun burst(key: Int, color: Int, count: Int) {
            if (key !in 0..127 || lastHitY == 0f) return
            val x = lastKeyCenter[key]
            repeat(count) {
                val a = Math.toRadians(200.0 + rnd.nextDouble() * 140.0) // mostly upward
                val sp = 250f + rnd.nextFloat() * 650f
                val life = 0.35f + rnd.nextFloat() * 0.45f
                particles.add(Particle(x, lastHitY, (Math.cos(a) * sp).toFloat(), (Math.sin(a) * sp).toFloat(),
                    life, life, if (rnd.nextInt(4) == 0) Color.WHITE else color, 3f + rnd.nextFloat() * 5f))
            }
            postInvalidateOnAnimation()
        }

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

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            bgShader = android.graphics.LinearGradient(0f, 0f, 0f, h.toFloat(),
                intArrayOf(Color.rgb(8, 8, 20), Color.rgb(22, 16, 40), Color.rgb(10, 10, 18)), null,
                android.graphics.Shader.TileMode.CLAMP)
        }

        private fun withAlpha(c: Int, a: Int) = Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))
        private fun lighten(c: Int, f: Float) = Color.rgb(
            (Color.red(c) + (255 - Color.red(c)) * f).toInt(),
            (Color.green(c) + (255 - Color.green(c)) * f).toInt(),
            (Color.blue(c) + (255 - Color.blue(c)) * f).toInt())

        override fun onDraw(c: Canvas) {
            val now = System.nanoTime()
            val dt = if (lastNs == 0L) 0f else min(0.05f, (now - lastNs) / 1e9f)
            lastNs = now

            val w = width.toFloat()
            val h = height.toFloat()
            val (lo, hi) = range()
            val whiteCount = (lo..hi).count { !isBlack(it) }
            val ww = w / whiteCount
            val kbH = h * 0.24f
            val hitY = h - kbH
            lastHitY = hitY
            val secondsVisible = 3.0
            val pps = hitY / secondsVisible

            if (shake > 0f) shake = max(0f, shake - dt)
            val dx = if (shake > 0f) (rnd.nextFloat() - 0.5f) * 14f * (shake / 0.25f) else 0f
            c.save()
            c.translate(dx, 0f)

            // Background
            paint.shader = bgShader
            c.drawRect(-20f, 0f, w + 20f, h, paint)
            paint.shader = null

            val whiteIndex = IntArray(128)
            var wi = 0
            for (k in lo..hi) { whiteIndex[k] = wi; if (!isBlack(k)) wi++ }
            fun keyX(k: Int): Float = if (!isBlack(k)) whiteIndex[k] * ww else whiteIndex[k] * ww - ww * 0.3f
            fun keyW(k: Int): Float = if (!isBlack(k)) ww else ww * 0.6f
            for (k in lo..hi) lastKeyCenter[k] = keyX(k) + keyW(k) / 2

            // Lane lines (every C brighter, every F faint)
            for (k in lo..hi) {
                if (k % 12 == 0) { paint.color = Color.argb(45, 140, 160, 255); c.drawRect(keyX(k), 0f, keyX(k) + 1.5f, hitY, paint) }
                else if (k % 12 == 5) { paint.color = Color.argb(18, 140, 160, 255); c.drawRect(keyX(k), 0f, keyX(k) + 1f, hitY, paint) }
            }

            // Falling notes with glow
            val s = song
            if (s != null) {
                for (n in s.notes) {
                    if (n.start > time + secondsVisible) break
                    if (n.end < time - 0.3 || n.key < lo || n.key > hi) continue
                    val yBottom = (hitY - (n.start - time) * pps).toFloat()
                    val yTop = (hitY - (n.end - time) * pps).toFloat()
                    val x = keyX(n.key)
                    val kw = keyW(n.key)
                    rect.set(x + 2f, yTop, x + kw - 2f, min(yBottom, hitY))
                    if (rect.bottom <= rect.top) continue
                    val mine = isUserNote(n) || mode == Mode.WATCH
                    val base = handColor(n.hand)
                    val col = when (n.state) {
                        1 -> if (isUserNote(n)) colHit else lighten(base, 0.25f)
                        2 -> colMiss
                        else -> base
                    }
                    val alpha = if (mine) 255 else 120
                    val radius = min(kw * 0.35f, 14f)
                    // glow
                    paint.color = withAlpha(col, alpha)
                    paint.setShadowLayer(if (mine) 22f else 8f, 0f, 0f, withAlpha(col, if (mine) 200 else 60))
                    c.drawRoundRect(rect, radius, radius, paint)
                    paint.clearShadowLayer()
                    // inner highlight
                    glow.style = Paint.Style.STROKE
                    glow.strokeWidth = 2f
                    glow.color = withAlpha(lighten(col, 0.6f), if (mine) 200 else 80)
                    c.drawRoundRect(rect, radius, radius, glow)
                    glow.style = Paint.Style.FILL
                    // note name near the bottom of the note
                    if (kw > 22f && rect.height() > kw * 0.9f && mine) {
                        text.color = withAlpha(Color.rgb(10, 10, 25), 200)
                        text.textSize = min(kw * 0.5f, 26f)
                        c.drawText(names[n.key % 12].take(if (isBlack(n.key)) 2 else 1), rect.centerX(), rect.bottom - 8f, text)
                    }
                }
            }

            // Keys currently lit by the song and expected keys
            val lit = IntArray(128) { -1 }
            if (s != null) for (n in s.notes) {
                if (n.start > time) break
                if (n.end > time && n.key in lo..hi) lit[n.key] = n.hand
            }
            val expected = BooleanArray(128)
            if (waiting && s != null) {
                val next = s.notes.firstOrNull { it.state == 0 && isUserNote(it) }
                if (next != null) s.notes.filter { it.state == 0 && isUserNote(it) && it.start >= next.start && it.start - next.start < 0.05 }
                    .forEach { expected[it.key] = true }
            }

            fun activeColor(k: Int): Int? = when {
                flashLeft[k] > 0f -> flashColor[k]
                userDown[k] -> Color.rgb(179, 136, 255)
                expected[k] -> colGold
                lit[k] >= 0 -> handColor(lit[k])
                else -> null
            }

            // Light beams rising from active keys
            for (k in lo..hi) {
                val col = activeColor(k) ?: continue
                val cx = keyX(k) + keyW(k) / 2
                val bw = keyW(k) * 1.3f
                val beamH = kbH * (if (flashLeft[k] > 0f) 1.6f else 1.0f)
                paint.shader = android.graphics.LinearGradient(0f, hitY, 0f, hitY - beamH,
                    withAlpha(col, 150), withAlpha(col, 0), android.graphics.Shader.TileMode.CLAMP)
                c.drawRect(cx - bw / 2, hitY - beamH, cx + bw / 2, hitY, paint)
                paint.shader = null
            }

            // Glowing hit line
            val lineCol = if (waiting) colGold else Color.rgb(170, 120, 255)
            paint.color = lineCol
            paint.setShadowLayer(16f, 0f, 0f, lineCol)
            c.drawRect(0f - 20f, hitY - 3f, w + 20f, hitY, paint)
            paint.clearShadowLayer()

            // Keyboard base
            paint.color = Color.rgb(12, 12, 16)
            c.drawRect(-20f, hitY, w + 20f, h, paint)

            // White keys
            for (k in lo..hi) {
                if (isBlack(k)) continue
                val x = keyX(k)
                rect.set(x + 1.5f, hitY + 2f, x + ww - 1.5f, h - 2f)
                val col = activeColor(k)
                paint.shader = if (col != null)
                    android.graphics.LinearGradient(0f, hitY, 0f, h, lighten(col, 0.35f), col, android.graphics.Shader.TileMode.CLAMP)
                else android.graphics.LinearGradient(0f, hitY, 0f, h, Color.rgb(205, 205, 212), Color.WHITE, android.graphics.Shader.TileMode.CLAMP)
                if (col != null) paint.setShadowLayer(18f, 0f, 0f, col)
                c.drawRoundRect(rect, 7f, 7f, paint)
                paint.clearShadowLayer()
                paint.shader = null
                if (k % 12 == 0) {
                    text.color = Color.rgb(90, 90, 110)
                    text.textSize = min(ww * 0.42f, 26f)
                    c.drawText(names[0] + (k / 12 - 1), x + ww / 2, h - 12f, text)
                }
            }
            // Black keys
            for (k in lo..hi) {
                if (!isBlack(k)) continue
                val x = keyX(k)
                rect.set(x, hitY + 2f, x + ww * 0.6f, hitY + kbH * 0.62f)
                val col = activeColor(k)
                paint.shader = if (col != null)
                    android.graphics.LinearGradient(0f, hitY, 0f, rect.bottom, lighten(col, 0.2f), col, android.graphics.Shader.TileMode.CLAMP)
                else android.graphics.LinearGradient(0f, hitY, 0f, rect.bottom, Color.rgb(20, 20, 24), Color.rgb(58, 58, 66), android.graphics.Shader.TileMode.CLAMP)
                if (col != null) paint.setShadowLayer(16f, 0f, 0f, col)
                c.drawRoundRect(rect, 5f, 5f, paint)
                paint.clearShadowLayer()
                paint.shader = null
            }

            // Particles
            val iter = particles.iterator()
            while (iter.hasNext()) {
                val p = iter.next()
                p.life -= dt
                if (p.life <= 0f) { iter.remove(); continue }
                p.vy += 900f * dt
                p.x += p.vx * dt
                p.y += p.vy * dt
                val a = (255 * (p.life / p.maxLife)).toInt().coerceIn(0, 255)
                paint.color = withAlpha(p.color, a)
                paint.setShadowLayer(p.size * 2, 0f, 0f, withAlpha(p.color, a))
                c.drawCircle(p.x, p.y, p.size * (0.5f + 0.5f * p.life / p.maxLife), paint)
                paint.clearShadowLayer()
            }
            for (k in 0..127) if (flashLeft[k] > 0f) flashLeft[k] = max(0f, flashLeft[k] - dt)

            c.restore()

            // Popup text (Perfect / combo / Oops)
            if (popupLeft > 0f) {
                popupLeft = max(0f, popupLeft - dt)
                val a = (255 * min(1f, popupLeft / 0.3f)).toInt()
                text.textSize = min(h * 0.09f, 72f)
                text.color = withAlpha(popupColor, a)
                text.setShadowLayer(20f, 0f, 0f, withAlpha(popupColor, a))
                c.drawText(popup, w / 2, hitY * 0.35f - (0.7f - popupLeft) * 60f, text)
                text.clearShadowLayer()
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

            // Keep animating while effects are alive (even when paused)
            val anyFlash = flashLeft.any { it > 0f }
            if (particles.isNotEmpty() || anyFlash || popupLeft > 0f || shake > 0f) postInvalidateOnAnimation()
            else lastNs = 0L
        }
    }

    companion object {
        private const val LEAD_IN = -2.0
    }
}
