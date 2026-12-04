package com.arth.soundmodule

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Learn mode: notes fall onto an on-screen keyboard.
 * Modes: Wait (pauses until you press the right keys), Play along (keeps time, grades timing),
 * Watch (the app plays everything). Practice tools: seek bar, A–B loop, count-in, metronome,
 * results with stars. Settings (keyboard size, note names, …) are read from SharedPreferences.
 */
class TutorialView(ctx: Context, private val host: Host) : LinearLayout(ctx) {

    interface Host {
        fun tutorialNoteOn(key: Int, velocity: Int)
        fun tutorialNoteOff(key: Int)
        /** Sounds for the player's own notes (touch keys, recordings): uses "my hand" volume. */
        fun tutorialPlayerNoteOn(key: Int, velocity: Int)
        fun tutorialPlayerNoteOff(key: Int)
        fun tutorialChooseSong()
        fun tutorialOpenSettings()
        fun tutorialOpenKeyboardSetup()
        fun tutorialSaveTake(midi: ByteArray, title: String)
        fun tutorialNoteGame()
        fun tutorialFx(kind: Int)
        fun tutorialPrefs(): SharedPreferences
    }

    private enum class Mode(val label: String) { WAIT("Wait for me"), PLAY_ALONG("Play along"), WATCH("Watch") }

    private val hands = listOf("Both hands", "Right hand", "Left hand", "Melody only")
    private val speeds = listOf(1.0, 0.75, 0.5, 0.25)
    /** speedIdx == speeds.size means "Auto": starts slow and speeds up after clean passes. */
    private var autoSpeed = 0.5
    private val isAuto get() = speedIdx == speeds.size
    private fun speed() = if (isAuto) autoSpeed else speeds[speedIdx]
    private val prefs get() = host.tutorialPrefs()

    // ---- song + transport
    private var song: TutorialSong? = null
    private var songKey: String? = null
    private var mode = Mode.WAIT
    private var handIdx = 0
    private var speedIdx = 0
    private var time = -2.0
    private var leadIn = -2.0
    private var playing = false
    private var waiting = false
    private var finished = false
    private var lastFrameNs = 0L
    private var nextAuto = 0
    private val autoActive = mutableListOf<TutorialNote>()
    private val userDown = BooleanArray(128)
    private var lastBeat = Long.MIN_VALUE

    private var chords = listOf<Pair<Double, String>>()

    // ---- loop
    private var loopA = -1.0
    private var loopB = -1.0
    private val loopOn get() = loopA >= 0 && loopB > loopA

    // ---- stats
    private var hits = 0
    private var wrong = 0
    private var misses = 0
    private var combo = 0
    private var maxCombo = 0
    private var timingSum = 0.0
    private var timingCount = 0
    private var perfects = 0
    private var wrongThisPass = 0

    // ---- settings (see applySettings)
    private var kbSize = 61
    private var zoomToSong = false
    private var foldNotes = true
    private var noteNames = 1 // 0 off, 1 letters, 2 do-re-mi
    private var countIn = true
    private var metronome = false
    private var fxOn = true
    private var touchKeys = false
    private var chordNames = true
    private var sustainDown = false
    private var showStaff = false

    // ---- views
    private val btnPlay: Button
    private val btnMode: Button
    private val btnHands: Button
    private val btnSpeed: Button
    private val btnLoop: Button
    private val btnMetro: Button
    private val btnRec: Button
    private val tvScore: TextView
    private val tvKeyboard: TextView
    private val progress = ProgressView(ctx)
    private val notesView = NotesView(ctx)
    private val results = LinearLayout(ctx)
    private val sessionErrors = HashMap<Int, Int>()
    private val resultTrouble = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER }
    private val historyChart = HistoryChart(ctx)
    private val goalRing = GoalRing(ctx)
    private val tvStars = TextView(ctx)
    private val tvResultTitle = TextView(ctx)
    private val tvResultBody = TextView(ctx)

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.rgb(10, 10, 18))
        isClickable = true

        val bar = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun button(text: String, onClick: () -> Unit) = Button(ctx).apply {
            this.text = text
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(12f).toInt(), 0, dp(12f).toInt(), 0)
            setOnClickListener { onClick() }
            bar.addView(this)
        }
        button("☰ Songs") { pause(); host.tutorialChooseSong() }
        btnPlay = button("▶ Play") { if (playing) pause() else play() }
        button("⟲") { restart() }
        btnMode = button("") { mode = Mode.values()[(mode.ordinal + 1) % Mode.values().size]; restart() }
        btnHands = button("") { handIdx = (handIdx + 1) % hands.size; restart() }
        btnSpeed = button("") {
            speedIdx = (speedIdx + 1) % (speeds.size + 1)
            if (isAuto) autoSpeed = 0.5
            updateLabels()
        }
        button("A") { setLoopPoint(true) }
        button("B") { setLoopPoint(false) }
        btnLoop = button("") { loopA = -1.0; loopB = -1.0; updateLabels(); progress.invalidate() }
        btnMetro = button("") {
            metronome = !metronome
            prefs.edit().putBoolean("metronome", metronome).apply()
            updateLabels()
        }
        btnRec = button("⏺ Rec") { if (recording) stopRec() else startRec() }
        lateinit var more: Button
        more = button("⋯ More") { showMoreMenu(more) }
        bar.addView(goalRing, LayoutParams(dp(34f).toInt(), dp(34f).toInt()).apply { leftMargin = dp(4f).toInt(); rightMargin = dp(4f).toInt() })
        goalRing.setOnClickListener {
            val goal = prefs.getInt("dailyGoalMin", 15)
            notesView.toast(if (goal == 0) "Daily goal is off (⚙ Settings)" else "${todaySeconds() / 60} of $goal min today")
        }
        button("⚙") { pause(); host.tutorialOpenSettings() }
        tvScore = TextView(ctx).apply { setTextColor(Color.LTGRAY); textSize = 14f; setPadding(dp(10f).toInt(), 0, dp(10f).toInt(), 0) }
        bar.addView(tvScore)
        tvKeyboard = TextView(ctx).apply {
            textSize = 13f
            setPadding(dp(10f).toInt(), dp(4f).toInt(), dp(10f).toInt(), dp(4f).toInt())
            setOnClickListener { pause(); host.tutorialOpenKeyboardSetup() }
        }
        bar.addView(tvKeyboard)

        addView(HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; addView(bar) },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(progress, LayoutParams(LayoutParams.MATCH_PARENT, dp(26f).toInt()))

        val stage = FrameLayout(ctx)
        stage.addView(notesView)
        buildResults()
        stage.addView(results, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        addView(stage, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        applySettings()
    }

    // ================================================================ public API

    val hasSong get() = song != null

    fun setSong(s: TutorialSong, key: String) {
        stop()
        baseSong = s
        songKey = key
        verses = 1
        applyHandOverrides(s)
        rebuildSong()
    }

    /** The song as loaded (one verse); `song` is what's being played (maybe several verses). */
    private var baseSong: TutorialSong? = null
    private var verses = 1

    private fun rebuildSong() {
        saveTrouble()
        val b = baseSong ?: return
        stop()
        val s = b.repeated(verses)
        song = s
        loopA = -1.0; loopB = -1.0
        leadIn = -max(2.0, s.beatsPerBar * s.beatSec)
        applyFold()
        chords = Chords.detect(s)
        cachedSpots = troubleSpots()
        restart()
    }

    /** Re-reads settings (keyboard size, note names, …) from preferences. */
    fun applySettings() {
        kbSize = prefs.getInt("kbSize", 61)
        zoomToSong = prefs.getBoolean("zoomToSong", false)
        foldNotes = prefs.getBoolean("foldNotes", true)
        noteNames = prefs.getInt("noteNames", 1)
        countIn = prefs.getBoolean("countIn", true)
        metronome = prefs.getBoolean("metronome", false)
        fxOn = prefs.getBoolean("fxSounds", true)
        touchKeys = prefs.getBoolean("touchKeys", false)
        chordNames = prefs.getBoolean("chordNames", true)
        showStaff = prefs.getBoolean("showStaff", false)
        applyFold()
        updateLabels()
        notesView.invalidate()
    }

    fun setKeyboardStatus(text: String, connected: Boolean) {
        tvKeyboard.text = "🎹 $text"
        tvKeyboard.setTextColor(if (connected) Color.rgb(105, 240, 174) else Color.rgb(255, 138, 128))
    }

    fun userNoteOn(key: Int, velocity: Int = 100) {
        if (key !in 0..127) return
        userDown[key] = true
        if (recording) take.add(TakeEvent(android.os.SystemClock.uptimeMillis() - recStart, true, key, velocity))
        val s = song ?: return
        if (mode == Mode.WATCH || finished) { notesView.invalidate(); return }
        val window = if (mode == Mode.WAIT) 0.35 else 0.25
        var best: TutorialNote? = null
        for (n in s.notes) {
            if (n.start > time + window) break
            if (n.key != key || n.state != 0 || !isUserNote(n)) continue
            if (mode == Mode.PLAY_ALONG && n.start < time - window) continue
            if (best == null || abs(n.start - time) < abs(best.start - time)) best = n
        }
        if (best != null) {
            // Mark the note (and any duplicate of it in the same chord) as played.
            for (n in s.notes) {
                if (n.start > best.start + 0.03) break
                if (n.key == key && n.state == 0 && isUserNote(n) && n.start >= best.start - 0.03) { n.state = 1; hits++ }
            }
            combo++
            maxCombo = max(maxCombo, combo)
            val grade: String
            if (mode == Mode.PLAY_ALONG) {
                val off = time - best.start // + = late
                timingSum += off; timingCount++
                grade = when {
                    abs(off) < 0.07 -> { perfects++; "Perfect" }
                    abs(off) < 0.15 -> "Good"
                    off < 0 -> "Early"
                    else -> "Late"
                }
            } else grade = "Perfect"
            notesView.hit(key, combo, grade)
            if (fxOn) host.tutorialFx(if (combo >= 5 && combo % 5 == 0) 3 else 1)
        } else if (time > leadIn || playing) {
            wrong++
            addError(time)
            wrongThisPass++
            combo = 0
            notesView.wrong(key)
            if (fxOn) host.tutorialFx(2)
        }
        if (!playing && mode == Mode.WAIT) play()
        updateLabels()
        notesView.invalidate()
    }

    /** Control changes from the keyboard (sustain pedal shown on screen). */
    fun userControl(cc: Int, value: Int) {
        if (cc == 64) { sustainDown = value >= 64; notesView.invalidate() }
    }

    fun userNoteOff(key: Int) {
        if (key in 0..127) userDown[key] = false
        if (recording && key in 0..127) take.add(TakeEvent(android.os.SystemClock.uptimeMillis() - recStart, false, key, 0))
        notesView.invalidate()
    }

    fun stop() {
        stopTake()
        playing = false
        releaseAuto()
        Choreographer.getInstance().removeFrameCallback(frame)
        updateLabels()
    }

    // ================================================================ keyboard range

    /** The player's physical keyboard. */
    private fun physicalRange(): Pair<Int, Int> = when (kbSize) {
        49 -> 36 to 84   // C2–C6
        76 -> 28 to 103  // E1–G7
        88 -> 21 to 108  // A0–C8
        else -> 36 to 96 // 61: C2–C7
    }

    /** What the screen shows: the whole keyboard, or zoomed to the song's notes. */
    private fun displayRange(): Pair<Int, Int> {
        val (plo, phi) = physicalRange()
        val s = song
        if (!zoomToSong || s == null || s.notes.isEmpty()) return plo to phi
        var lo = s.minKey - s.minKey % 12          // down to a C
        var hi = s.maxKey + (11 - s.maxKey % 12)   // up to a B
        if (hi - lo < 24) hi = lo + 35             // at least 3 octaves
        lo = max(lo, plo); hi = min(hi, phi)
        if (isBlack(hi)) hi++
        return lo to hi
    }

    /** Moves notes the player's keyboard doesn't have up/down by octaves. */
    private fun applyFold() {
        val s = song ?: return
        val (lo, hi) = physicalRange()
        for (n in s.notes) {
            var k = n.origKey
            if (foldNotes) {
                while (k < lo) k += 12
                while (k > hi) k -= 12
            }
            n.key = k
        }
    }

    private fun isBlack(k: Int) = when (k % 12) { 1, 3, 6, 8, 10 -> true; else -> false }

    // ================================================================ transport

    private fun play() {
        val s = song ?: return
        stopTake()
        hideResults()
        if (finished || time >= s.duration + 0.5) restart()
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
        hideResults()
        resetStats()
        val start = if (loopOn) loopA else 0.0
        seekTo(start + leadIn, keepStats = true)
        updateLabels()
        notesView.invalidate()
    }

    private fun resetStats() {
        hits = 0; wrong = 0; misses = 0; combo = 0; maxCombo = 0
        timingSum = 0.0; timingCount = 0; perfects = 0
        finished = false
    }

    /** Jumps to time t (song seconds). Notes before t are skipped; notes after are pending again. */
    private fun seekTo(t: Double, keepStats: Boolean = false) {
        val s = song ?: return
        releaseAuto()
        if (!keepStats) resetStats()
        time = t
        nextAuto = 0
        for ((i, n) in s.notes.withIndex()) {
            if (n.start < t - 0.001) { n.state = 3; nextAuto = i + 1 } else n.state = 0
        }
        lastBeat = floor(t / s.beatSec).toLong() - 1
        waiting = false
        finished = false
        hideResults()
        updateLabels()
        progress.invalidate()
        notesView.invalidate()
    }

    private fun setLoopPoint(isA: Boolean) {
        val s = song ?: return
        val t = time.coerceIn(0.0, s.duration)
        if (isA) { loopA = t; if (loopB <= loopA) loopB = -1.0 } else { if (loopA < 0) loopA = 0.0; if (t > loopA) loopB = t }
        updateLabels()
        progress.invalidate()
    }

    private fun releaseAuto() {
        autoActive.forEach { host.tutorialNoteOff(it.key) }
        autoActive.clear()
    }

    private fun isUserNote(n: TutorialNote): Boolean = when {
        mode == Mode.WATCH -> false
        handIdx == 1 -> n.hand == 0
        handIdx == 2 -> n.hand == 1
        handIdx == 3 -> n.isMelody
        else -> true
    }

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(nowNs: Long) {
            if (!playing) return
            val dt = if (lastFrameNs == 0L) 0.0 else min(0.1, (nowNs - lastFrameNs) / 1e9)
            lastFrameNs = nowNs
            step(dt * speed())
            addPracticeTime(dt)
            notesView.invalidate()
            progress.invalidate()
            if (playing) Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun step(dt: Double) {
        val s = song ?: return
        var t = time + dt

        // A–B loop: jump back with a short lead-in.
        if (loopOn && t >= loopB) {
            if (isAuto && mode != Mode.WATCH) {
                val pass = s.notes.filter { isUserNote(it) && it.start >= loopA && it.start < loopB }
                val ok = pass.count { it.state == 1 }
                if (pass.isNotEmpty() && ok.toDouble() / pass.size >= 0.9 && wrongThisPass <= pass.size / 10) bumpAutoSpeed()
            }
            wrongThisPass = 0
            seekTo(loopA - min(2.0, s.beatsPerBar * s.beatSec), keepStats = true)
            return
        }

        if (mode == Mode.WAIT) {
            val next = s.notes.firstOrNull { it.state == 0 && isUserNote(it) }
            waiting = next != null && t >= next.start
            if (waiting) t = next!!.start
        } else waiting = false

        // Count-in (before the song starts) and metronome clicks.
        val beat = floor(t / s.beatSec).toLong()
        if (beat != lastBeat && !waiting) {
            lastBeat = beat
            val accent = ((beat % s.beatsPerBar) + s.beatsPerBar) % s.beatsPerBar == 0L
            if ((t < 0 && countIn) || (t >= 0 && metronome && t <= s.duration)) host.tutorialFx(if (accent) 4 else 5)
        }

        // Auto-play notes that belong to the app (other hand, or everything in Watch mode).
        while (nextAuto < s.notes.size && s.notes[nextAuto].start <= t) {
            val n = s.notes[nextAuto]
            if (!isUserNote(n) && n.state == 0) {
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
                if (n.start > t - 0.25) break
                if (n.state == 0 && isUserNote(n)) {
                    n.state = 2; misses++; combo = 0; addError(n.start)
                    notesView.missed()
                    if (fxOn) host.tutorialFx(2)
                }
            }
        }
        time = t
        if (time > s.duration + 0.8) {
            time = s.duration + 0.8
            pause()
            if (mode != Mode.WATCH && !finished) { finished = true; showResults() }
        }
        updateLabels()
    }

    private fun totalUserNotes(): Int = song?.notes?.count { isUserNote(it) && it.state != 3 } ?: 0

    private fun updateLabels() {
        btnPlay.text = if (playing) "❚❚ Pause" else "▶ Play"
        btnMode.text = mode.label
        btnHands.text = hands[handIdx]
        btnSpeed.text = if (isAuto) "Auto ${(autoSpeed * 100).toInt()}%" else "${(speeds[speedIdx] * 100).toInt()}%"
        btnLoop.text = if (loopOn) "🔁 Loop on" else if (loopA >= 0) "🔁 A set" else "🔁 Off"
        btnMetro.text = if (metronome) "🥁 On" else "🥁 Off"
        goalRing.invalidate()
        val s = song
        tvScore.text = when {
            s == null -> "Pick a song to start"
            mode == Mode.WATCH -> "Watching"
            else -> "✓ $hits / ${totalUserNotes()}" + (if (mode == Mode.PLAY_ALONG) "   ✗ $misses" else "") +
                (if (combo >= 3) "   🔥$combo" else "")
        }
    }



    // ================================================================ "More" menu: staff, verses, hands, recordings

    private fun showMoreMenu(anchor: View) {
        val pm = android.widget.PopupMenu(context, anchor)
        val m = pm.menu
        m.add(0, 1, 0, if (showStaff) "🎼 Hide staff" else "🎼 Show staff (note reading)")
        val vs = m.addSubMenu(0, 2, 1, "🔁 Verses: $verses×")
        for (v in 1..4) vs.add(1, 100 + v, v, "$v verse" + if (v > 1) "s" else "")
        m.add(0, 3, 2, "✋ Fix hands for this song…")
        m.add(0, 4, 3, "▶ Play my recording")
        m.add(0, 5, 4, "💾 Save my recording")
        m.add(0, 6, 5, "🎯 Note reading game")
        m.add(0, 7, 6, "⚠ Trouble spots in this song")
        m.add(0, 8, 7, "📈 My progress on this song")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { showStaff = !showStaff; prefs.edit().putBoolean("showStaff", showStaff).apply(); notesView.invalidate() }
                in 101..104 -> { verses = item.itemId - 100; rebuildSong(); notesView.toast("$verses verse" + if (verses > 1) "s" else "") }
                3 -> showHandFixer()
                4 -> playTake()
                5 -> saveTake()
                6 -> { pause(); host.tutorialNoteGame() }
                7 -> showTroubleSpots()
                8 -> showHistory()
            }
            true
        }
        pm.show()
    }

    /** Which verse is playing (1-based), or 0 when there's only one. */
    private fun currentVerse(): Int {
        val s = song ?: return 0
        if (verses <= 1 || s.verseSpan <= 0) return 0
        return (max(0.0, time) / s.verseSpan).toInt().coerceIn(0, verses - 1) + 1
    }

    // ---- hand fixer -------------------------------------------------------------------------

    private fun applyHandOverrides(s: TutorialSong) {
        val key = songKey ?: return
        val json = prefs.getString("hands:$key", null)
        if (json == null) { s.notes.forEach { it.hand = it.origHand }; return }
        try {
            val o = org.json.JSONObject(json)
            if (o.optBoolean("split")) {
                val at = o.optInt("splitAt", 60)
                s.notes.forEach { it.hand = if (it.origKey < at) 1 else 0 }
            } else {
                val parts = o.optJSONObject("parts")
                s.notes.forEach { n -> n.hand = if (parts != null && parts.has(n.part.toString())) parts.getInt(n.part.toString()) else n.origHand }
            }
        } catch (_: Exception) { s.notes.forEach { it.hand = it.origHand } }
    }

    private fun showHandFixer() {
        val s = baseSong ?: return
        val key = songKey ?: return
        pause()
        val parts = s.notes.map { it.part }.distinct().sorted()
        val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
        val choice = HashMap<Int, Int>()
        parts.forEach { p -> choice[p] = s.notes.filter { it.part == p }.groupingBy { it.hand }.eachCount().maxByOrNull { it.value }?.key ?: 0 }
        var split = false

        val box = LinearLayout(context).apply { orientation = VERTICAL; setPadding(dp(20f).toInt(), dp(8f).toInt(), dp(20f).toInt(), 0) }
        box.addView(TextView(context).apply {
            text = "Choose which hand plays each part. Hymnals often have 4 parts: soprano + alto = right hand, tenor + bass = left hand."
            textSize = 13f
        })
        val partRows = LinearLayout(context).apply { orientation = VERTICAL }
        for (p in parts) {
            val ns = s.notes.filter { it.part == p }
            val avg = ns.map { it.origKey }.average().toInt()
            val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6f).toInt(), 0, 0) }
            row.addView(TextView(context).apply {
                text = "${s.partNames[p] ?: "Part ${p + 1}"}\n${ns.size} notes · around ${names[avg % 12]}${avg / 12 - 1}"
                textSize = 14f
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            val group = android.widget.RadioGroup(context).apply { orientation = HORIZONTAL }
            val r = android.widget.RadioButton(context).apply { text = "Right"; id = View.generateViewId() }
            val l = android.widget.RadioButton(context).apply { text = "Left"; id = View.generateViewId() }
            group.addView(r); group.addView(l)
            group.check(if (choice[p] == 1) l.id else r.id)
            group.setOnCheckedChangeListener { _, id -> choice[p] = if (id == l.id) 1 else 0 }
            row.addView(group)
            partRows.addView(row)
        }
        val splitBox = android.widget.CheckBox(context).apply {
            text = "Ignore parts — split by pitch (below middle C = left hand)"
            setOnCheckedChangeListener { _, c -> split = c; partRows.alpha = if (c) 0.35f else 1f }
        }
        box.addView(splitBox)
        box.addView(partRows)

        android.app.AlertDialog.Builder(context)
            .setTitle("Fix hands · ${s.title}")
            .setView(android.widget.ScrollView(context).apply { addView(box) })
            .setPositiveButton("Apply") { _, _ ->
                val o = org.json.JSONObject()
                if (split) o.put("split", true).put("splitAt", 60)
                else o.put("parts", org.json.JSONObject().apply { choice.forEach { (p, h) -> put(p.toString(), h) } })
                prefs.edit().putString("hands:$key", o.toString()).apply()
                applyHandOverrides(s)
                rebuildSong()
                notesView.toast("Hands updated")
            }
            .setNeutralButton("Reset") { _, _ ->
                prefs.edit().remove("hands:$key").apply()
                applyHandOverrides(s)
                rebuildSong()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- recording ---------------------------------------------------------------------------

    private class TakeEvent(val ms: Long, val on: Boolean, val key: Int, val vel: Int)
    private val take = ArrayList<TakeEvent>()
    private var recording = false
    private var recStart = 0L
    private val takeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val takeToken = Any()
    private val takeDown = BooleanArray(128)
    private var playingTake = false

    private val recDefaultColor by lazy { btnRec.currentTextColor }

    private fun startRec() {
        recDefaultColor // remember the normal color before changing it
        stopTake()
        take.clear()
        recording = true
        recStart = android.os.SystemClock.uptimeMillis()
        btnRec.text = "⏹ Stop rec"
        btnRec.setTextColor(Color.rgb(255, 82, 82))
        notesView.toast("● Recording")
    }

    private fun stopRec() {
        recording = false
        btnRec.text = "⏺ Rec"
        btnRec.setTextColor(recDefaultColor)
        // close notes still held
        val held = (0..127).filter { userDown[it] }
        held.forEach { take.add(TakeEvent(android.os.SystemClock.uptimeMillis() - recStart, false, it, 0)) }
        notesView.toast(if (take.isEmpty()) "Nothing recorded" else "Recorded ${take.count { it.on }} notes")
    }

    private fun playTake() {
        if (recording) stopRec()
        if (take.isEmpty()) { notesView.toast("Record yourself first (⏺ Rec)"); return }
        pause()
        stopTake()
        playingTake = true
        val first = take.first().ms
        val base = android.os.SystemClock.uptimeMillis() + 300
        for (e in take) {
            takeHandler.postAtTime({
                if (e.on) { host.tutorialPlayerNoteOn(e.key, max(1, e.vel)); takeDown[e.key] = true }
                else { host.tutorialPlayerNoteOff(e.key); takeDown[e.key] = false }
                notesView.invalidate()
            }, takeToken, base + e.ms - first)
        }
        takeHandler.postAtTime({ stopTake(); notesView.toast("End of recording") }, takeToken, base + take.last().ms - first + 600)
        notesView.toast("▶ Playing your recording")
    }

    private fun stopTake() {
        takeHandler.removeCallbacksAndMessages(takeToken)
        if (playingTake) for (k in 0..127) if (takeDown[k]) { host.tutorialPlayerNoteOff(k); takeDown[k] = false }
        playingTake = false
        notesView.invalidate()
    }

    /** Saves the recording as a standard MIDI file (format 0). */
    private fun saveTake() {
        if (recording) stopRec()
        if (take.isEmpty()) { notesView.toast("Record yourself first (⏺ Rec)"); return }
        val out = java.io.ByteArrayOutputStream()
        fun vlq(v: Int) { var n = v; val buf = ArrayList<Int>(); buf.add(n and 0x7F); n = n shr 7
            while (n > 0) { buf.add(0, (n and 0x7F) or 0x80); n = n shr 7 }; buf.forEach { out.write(it) } }
        // tempo 500000 us/quarter, 480 ticks/quarter -> 0.96 ticks per ms
        out.write(0); out.write(0xFF); out.write(0x51); out.write(3); out.write(0x07); out.write(0xA1); out.write(0x20)
        val first = take.first().ms
        var last = 0
        for (e in take) {
            val tick = ((e.ms - first) * 0.96).toInt()
            vlq(tick - last); last = tick
            out.write(if (e.on) 0x90 else 0x80); out.write(e.key); out.write(if (e.on) max(1, e.vel) else 0)
        }
        vlq(0); out.write(0xFF); out.write(0x2F); out.write(0)
        val trk = out.toByteArray()
        val file = java.io.ByteArrayOutputStream()
        file.write("MThd".toByteArray()); file.write(byteArrayOf(0, 0, 0, 6, 0, 0, 0, 1, 0x01, 0xE0.toByte()))
        file.write("MTrk".toByteArray())
        file.write(byteArrayOf((trk.size shr 24).toByte(), (trk.size shr 16).toByte(), (trk.size shr 8).toByte(), trk.size.toByte()))
        file.write(trk)
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH.mm", java.util.Locale.US).format(java.util.Date())
        host.tutorialSaveTake(file.toByteArray(), "My take - ${baseSong?.title ?: "song"} - $stamp")
    }


    // ================================================================ trouble spots, history, daily goal

    private var cachedSpots: List<Pair<Int, Int>> = emptyList()

    private fun barLen(): Double = song?.let { it.beatSec * it.beatsPerBar }?.takeIf { it > 0 } ?: 2.0

    /** Bar number (0-based) for a song time; verses map onto the same bars. */
    private fun barOf(t: Double): Int {
        val s = song ?: return 0
        var x = max(0.0, t)
        if (s.verseSpan > 0) x %= s.verseSpan
        return (x / barLen()).toInt()
    }

    private fun addError(t: Double) {
        if (t < 0) return
        val b = barOf(t)
        sessionErrors[b] = (sessionErrors[b] ?: 0) + 1
    }

    /** Merges this session's mistakes into the song's saved trouble map (older sessions fade out). */
    private fun saveTrouble() {
        val key = songKey ?: return
        if (sessionErrors.isEmpty()) return
        val old = try { org.json.JSONObject(prefs.getString("trouble:$key", "{}")!!) } catch (_: Exception) { org.json.JSONObject() }
        val merged = org.json.JSONObject()
        val keys = old.keys().asSequence().toMutableSet() + sessionErrors.keys.map { it.toString() }
        for (k in keys) {
            val v = old.optDouble(k, 0.0) * 0.7 + (sessionErrors[k.toInt()] ?: 0)
            if (v >= 0.5) merged.put(k, v)
        }
        prefs.edit().putString("trouble:$key", merged.toString()).apply()
        sessionErrors.clear()
        cachedSpots = troubleSpots()
    }

    /** Up to 3 bar ranges with the most mistakes, as (firstBar, lastBar). */
    private fun troubleSpots(): List<Pair<Int, Int>> {
        val key = songKey ?: return emptyList()
        val o = try { org.json.JSONObject(prefs.getString("trouble:$key", "{}")!!) } catch (_: Exception) { return emptyList() }
        val scores = o.keys().asSequence().associate { it.toInt() to o.optDouble(it) }.filterValues { it >= 1.5 }
        val top = scores.entries.sortedByDescending { it.value }.take(5).map { it.key }.sorted()
        val ranges = mutableListOf<Pair<Int, Int>>()
        for (b in top) {
            val last = ranges.lastOrNull()
            if (last != null && b <= last.second + 1) ranges[ranges.size - 1] = last.first to b else ranges.add(b to b)
        }
        return ranges.sortedByDescending { r -> (r.first..r.second).sumOf { scores[it] ?: 0.0 } }.take(3)
    }

    private fun barLabel(r: Pair<Int, Int>) = if (r.first == r.second) "bar ${r.first + 1}" else "bars ${r.first + 1}–${r.second + 1}"

    /** Loops the given bars at auto speed. */
    private fun practiceBars(r: Pair<Int, Int>) {
        val s = song ?: return
        loopA = r.first * barLen()
        loopB = min(s.duration, (r.second + 1) * barLen())
        if (!isAuto) { speedIdx = speeds.size; autoSpeed = 0.6 }
        restart()
        notesView.toast("🎯 Looping ${barLabel(r)}")
        play()
    }

    private fun showTroubleSpots() {
        pause()
        saveTrouble()
        val spots = troubleSpots()
        if (spots.isEmpty()) { notesView.toast("No trouble spots yet — play the song first"); return }
        android.app.AlertDialog.Builder(context)
            .setTitle("Trouble spots")
            .setItems(spots.map { "🎯 Practice " + barLabel(it) }.toTypedArray()) { _, i -> practiceBars(spots[i]) }
            .setNeutralButton("Clear") { _, _ -> songKey?.let { prefs.edit().remove("trouble:$it").apply() }; cachedSpots = emptyList(); progress.invalidate() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun loadHistory(): List<org.json.JSONObject> {
        val key = songKey ?: return emptyList()
        return try {
            val a = org.json.JSONArray(prefs.getString("history:$key", "[]"))
            (0 until a.length()).map { a.getJSONObject(it) }
        } catch (_: Exception) { emptyList() }
    }

    private fun saveHistory(acc: Int, stars: Int) {
        val key = songKey ?: return
        val list = loadHistory().takeLast(39).toMutableList()
        list.add(org.json.JSONObject()
            .put("t", System.currentTimeMillis()).put("acc", acc).put("stars", stars)
            .put("speed", (speed() * 100).toInt()).put("mode", mode.ordinal).put("hands", handIdx))
        prefs.edit().putString("history:$key", org.json.JSONArray(list).toString()).apply()
    }

    private fun showHistory() {
        pause()
        val h = loadHistory()
        if (h.isEmpty()) { notesView.toast("No results yet — finish the song once"); return }
        val fmt = java.text.SimpleDateFormat("MMM d", java.util.Locale.getDefault())
        val accs = h.map { it.optInt("acc") }
        val box = LinearLayout(context).apply { orientation = VERTICAL; setPadding(dp(20f).toInt(), dp(8f).toInt(), dp(20f).toInt(), 0) }
        box.addView(HistoryChart(context).apply { data = accs }, LayoutParams(LayoutParams.MATCH_PARENT, dp(120f).toInt()))
        val recent = accs.takeLast(5)
        box.addView(TextView(context).apply {
            textSize = 14f
            setPadding(0, dp(8f).toInt(), 0, 0)
            text = "Attempts: ${h.size}\nBest: ${accs.max()}%\nLast 5 average: ${recent.average().toInt()}%\n" +
                "First: ${fmt.format(java.util.Date(h.first().optLong("t")))}   ·   Latest: ${fmt.format(java.util.Date(h.last().optLong("t")))}"
        })
        android.app.AlertDialog.Builder(context)
            .setTitle("My progress · ${baseSong?.title ?: ""}")
            .setView(box)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun todaySeconds(): Int {
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        return prefs.getInt("practice:$day", 0) + unsavedPractice.toInt()
    }

    /** Accuracy over past attempts as bars (newest on the right). */
    private inner class HistoryChart(ctx: Context) : View(ctx) {
        var data: List<Int> = emptyList()
            set(v) { field = v.takeLast(20); invalidate() }
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        override fun onDraw(c: Canvas) {
            if (data.isEmpty()) return
            val w = width.toFloat(); val h = height.toFloat()
            val bw = w / data.size
            p.color = Color.argb(60, 255, 255, 255)
            c.drawRect(0f, h * 0.05f, w, h * 0.05f + 1.5f, p) // 95% line
            data.forEachIndexed { i, a ->
                p.color = when { a >= 95 -> Color.rgb(255, 214, 0); a >= 80 -> Color.rgb(105, 240, 174); a >= 50 -> Color.rgb(41, 182, 246); else -> Color.rgb(255, 110, 110) }
                if (i < data.size - 1) p.alpha = 150
                r.set(i * bw + bw * 0.15f, h - h * a / 100f, (i + 1) * bw - bw * 0.15f, h)
                c.drawRoundRect(r, 4f, 4f, p)
            }
        }
    }

    /** Small ring in the top bar: today's practice minutes vs the daily goal. */
    private inner class GoalRing(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true }
        private val r = RectF()
        override fun onDraw(c: Canvas) {
            val goal = prefs.getInt("dailyGoalMin", 15)
            if (goal == 0) return
            val frac = min(1f, todaySeconds() / (goal * 60f))
            val sw = width * 0.12f
            r.set(sw, sw, width - sw, height - sw)
            p.strokeWidth = sw
            p.color = Color.rgb(45, 42, 75)
            c.drawArc(r, 0f, 360f, false, p)
            p.color = if (frac >= 1f) Color.rgb(255, 214, 0) else Color.rgb(105, 240, 174)
            c.drawArc(r, -90f, 360f * frac, false, p)
            t.textSize = height * 0.32f
            t.color = Color.WHITE
            c.drawText(if (frac >= 1f) "✓" else "${todaySeconds() / 60}", width / 2f, height / 2f + t.textSize * 0.35f, t)
        }
    }

    // ================================================================ auto speed & practice time

    private fun bumpAutoSpeed() {
        if (autoSpeed >= 1.0) return
        autoSpeed = min(1.0, autoSpeed + 0.1)
        notesView.toast("⏩ Speed ${(autoSpeed * 100).toInt()}%")
        updateLabels()
    }

    private var unsavedPractice = 0.0
    private fun addPracticeTime(dt: Double) {
        unsavedPractice += dt
        if (unsavedPractice < 5.0) return
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val today = prefs.getInt("practice:$day", 0) + unsavedPractice.toInt()
        prefs.edit()
            .putInt("practice:$day", today)
            .putInt("practiceTotal", prefs.getInt("practiceTotal", 0) + unsavedPractice.toInt())
            .apply()
        unsavedPractice = 0.0
        val goal = prefs.getInt("dailyGoalMin", 15)
        if (goal > 0 && today >= goal * 60 && !prefs.getBoolean("goalDone:$day", false)) {
            prefs.edit().putBoolean("goalDone:$day", true).apply()
            notesView.toast("🎉 Daily goal reached!")
            if (fxOn) host.tutorialFx(3)
        }
    }

    // ================================================================ results

    private fun buildResults() {
        results.apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            setPadding(dp(32f).toInt(), dp(20f).toInt(), dp(32f).toInt(), dp(20f).toInt())
            background = GradientDrawable().apply {
                cornerRadius = dp(20f)
                setColor(Color.argb(240, 28, 26, 52))
                setStroke(dp(2f).toInt(), Color.rgb(41, 182, 246))
            }
            isClickable = true
        }
        tvResultTitle.apply { setTextColor(Color.WHITE); textSize = 22f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER }
        tvStars.apply { setTextColor(Color.rgb(255, 214, 0)); textSize = 40f; gravity = Gravity.CENTER }
        tvResultBody.apply { setTextColor(Color.rgb(200, 200, 215)); textSize = 15f; gravity = Gravity.CENTER; setLineSpacing(0f, 1.25f) }
        results.addView(tvResultTitle)
        results.addView(tvStars)
        results.addView(tvResultBody)
        val buttons = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(14f).toInt(), 0, 0) }
        fun b(text: String, onClick: () -> Unit) = Button(context).apply { this.text = text; isAllCaps = false; setOnClickListener { onClick() }; buttons.addView(this) }
        b("⟲ Try again") { restart(); play() }
        b("☰ Other song") { hideResults(); host.tutorialChooseSong() }
        b("Close") { hideResults() }
        results.addView(historyChart, LayoutParams(dp(320f).toInt(), dp(70f).toInt()).apply { topMargin = dp(8f).toInt() })
        results.addView(resultTrouble)
        results.addView(buttons)
    }

    private fun showResults() {
        val total = max(1, totalUserNotes())
        val acc = when (mode) {
            Mode.WAIT -> hits.toDouble() / (total + wrong)
            else -> hits.toDouble() / total
        }.coerceIn(0.0, 1.0)
        val stars = when { acc >= 0.95 -> 3; acc >= 0.8 -> 2; acc >= 0.5 -> 1; else -> 0 }
        tvResultTitle.text = when (stars) { 3 -> "Excellent!"; 2 -> "Great job!"; 1 -> "Nice try!"; else -> "Keep practicing!" }
        tvStars.text = "★".repeat(stars) + "☆".repeat(3 - stars)
        val lines = mutableListOf(
            "Accuracy ${(acc * 100).toInt()}%",
            "Notes $hits / $total" + if (mode == Mode.WAIT) "   ·   Wrong keys $wrong" else "   ·   Missed $misses",
            "Longest combo $maxCombo",
        )
        if (mode == Mode.PLAY_ALONG && timingCount > 0) {
            val avg = timingSum / timingCount * 1000
            lines.add(when {
                avg < -40 -> "You tend to rush (about ${(-avg).toInt()} ms early)"
                avg > 40 -> "You tend to drag (about ${avg.toInt()} ms late)"
                else -> "Great timing! ($perfects perfect hits)"
            })
        }
        // Best result per song
        val key = songKey
        if (key != null && !loopOn && handIdx == 0 && speed() >= 0.999) {
            val prevStars = prefs.getInt("bestStars:$key", -1)
            val prevAcc = prefs.getInt("bestAcc:$key", -1)
            val accPct = (acc * 100).toInt()
            if (accPct > prevAcc) {
                prefs.edit().putInt("bestStars:$key", stars).putInt("bestAcc:$key", accPct).apply()
                if (prevAcc >= 0) lines.add("🏆 New best! (was $prevAcc%)")
            } else lines.add("Best: $prevAcc%  " + "★".repeat(max(0, prevStars)))
        } else if (key != null) {
            lines.add("Play both hands at 100% without a loop to save a best score")
        }
        if (isAuto) {
            if (acc >= 0.9 && autoSpeed < 1.0) { bumpAutoSpeed(); lines.add("⏩ Speed up! Next try at ${(autoSpeed * 100).toInt()}%") }
            else if (acc < 0.9) lines.add("Auto speed stays at ${(autoSpeed * 100).toInt()}% until you reach 90%")
        }
        // Progress history and trouble spots
        saveHistory((acc * 100).toInt(), stars)
        saveTrouble()
        val spots = troubleSpots()
        resultTrouble.removeAllViews()
        if (spots.isNotEmpty()) {
            lines.add("⚠ Trouble spots: " + spots.joinToString(", ") { barLabel(it) })
            resultTrouble.addView(Button(context).apply {
                text = "🎯 Practice ${barLabel(spots.first())}"
                isAllCaps = false
                setOnClickListener { hideResults(); practiceBars(spots.first()) }
            })
        }
        historyChart.data = loadHistory().map { it.optInt("acc") }
        historyChart.visibility = if (historyChart.data.size >= 2) View.VISIBLE else View.GONE
        tvResultBody.text = lines.joinToString("\n")
        results.visibility = View.VISIBLE
        if (fxOn && stars >= 2) host.tutorialFx(3)
    }

    private fun hideResults() { results.visibility = View.GONE }

    // ================================================================ progress bar

    private inner class ProgressView(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        private var wasPlaying = false

        override fun onDraw(c: Canvas) {
            val s = song ?: return
            val w = width.toFloat()
            val h = height.toFloat()
            val pad = dp(14f)
            val dur = max(0.1, s.duration)
            fun x(t: Double) = (pad + (w - 2 * pad) * (t / dur).coerceIn(0.0, 1.0)).toFloat()
            val cy = h / 2
            // track
            p.color = Color.rgb(45, 42, 75)
            r.set(pad, cy - dp(3f), w - pad, cy + dp(3f)); c.drawRoundRect(r, dp(3f), dp(3f), p)
            // loop region
            if (loopA >= 0) {
                p.color = Color.argb(110, 255, 214, 0)
                r.set(x(loopA), cy - dp(8f), if (loopOn) x(loopB) else x(loopA) + dp(3f), cy + dp(8f)); c.drawRoundRect(r, dp(3f), dp(3f), p)
            }
            // trouble spots (red ticks)
            p.color = Color.rgb(255, 110, 110)
            for ((a, b) in cachedSpots) r.set(x(a * barLen()), cy - dp(9f), max(x(a * barLen()) + dp(3f), x((b + 1) * barLen())), cy - dp(5f)).also { c.drawRoundRect(r, 2f, 2f, p) }
            // played portion
            p.color = Color.rgb(41, 182, 246)
            r.set(pad, cy - dp(3f), x(time), cy + dp(3f)); c.drawRoundRect(r, dp(3f), dp(3f), p)
            // playhead
            p.color = Color.WHITE
            c.drawCircle(x(time), cy, dp(7f), p)
            // time labels
            p.color = Color.LTGRAY
            p.textSize = dp(10f)
            fun mmss(t: Double) = "%d:%02d".format((max(0.0, t) / 60).toInt(), (max(0.0, t) % 60).toInt())
            p.textAlign = Paint.Align.LEFT; c.drawText(mmss(time), 0f, h - dp(1f), p)
            p.textAlign = Paint.Align.RIGHT; c.drawText(mmss(dur), w, h - dp(1f), p)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val s = song ?: return false
            val pad = dp(14f)
            val frac = ((e.x - pad) / (width - 2 * pad)).coerceIn(0f, 1f)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    wasPlaying = playing
                    pause()
                    parent.requestDisallowInterceptTouchEvent(true)
                    seekTo(frac * s.duration)
                }
                MotionEvent.ACTION_MOVE -> seekTo(frac * s.duration)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    seekTo(frac * s.duration - min(1.5, s.beatsPerBar * s.beatSec))
                    if (wasPlaying) play()
                }
            }
            return true
        }
    }

    // ================================================================ falling notes

    private inner class NotesView(ctx: Context) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true }
        private val rect = RectF()
        private val letters = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
        private val solfege = arrayOf("Do", "Do#", "Re", "Re#", "Mi", "Fa", "Fa#", "Sol", "Sol#", "La", "La#", "Ti")

        private val colRight = Color.rgb(41, 182, 246)
        private val colLeft = Color.rgb(255, 167, 38)
        private val colHit = Color.rgb(105, 240, 174)
        private val colMiss = Color.rgb(255, 82, 82)
        private val colGold = Color.rgb(255, 238, 88)

        private var bgShader: Shader? = null

        private inner class Particle(var x: Float, var y: Float, var vx: Float, var vy: Float, var life: Float, val maxLife: Float, val color: Int, val size: Float)
        private val particles = ArrayList<Particle>()
        private val flashLeft = FloatArray(128)
        private val flashColor = IntArray(128)
        private var popup = ""
        private var popupColor = Color.WHITE
        private var popupLeft = 0f
        private var shake = 0f
        private var lastNs = 0L
        private val rnd = java.util.Random()
        private val lastKeyCenter = FloatArray(128)
        private var lastHitY = 0f

        init {
            if (android.os.Build.VERSION.SDK_INT < 28) setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        fun name(k: Int, withOctave: Boolean = false): String {
            val base = if (noteNames == 2) solfege[k % 12] else letters[k % 12]
            return if (withOctave) base + (k / 12 - 1) else base
        }

        fun handColor(hand: Int) = if (hand == 0) colRight else colLeft

        fun hit(key: Int, combo: Int, grade: String) {
            val c = when (grade) { "Perfect" -> colHit; "Good" -> colRight; else -> colGold }
            flash(key, colHit)
            burst(key, colHit, 22)
            when {
                combo >= 5 && combo % 5 == 0 -> showPopup("$combo combo!", colGold)
                grade != "Perfect" || combo >= 2 -> showPopup(grade, c)
            }
        }

        fun wrong(key: Int) {
            flash(key, colMiss)
            burst(key, colMiss, 10)
            shake = 0.25f
            showPopup("Oops", colMiss)
        }

        fun missed() = showPopup("Miss", colMiss)

        fun toast(t: String) = showPopup(t, Color.rgb(41, 182, 246))

        // ---- geometry from the last frame (for the touch keyboard)
        private var gLo = 36
        private var gHi = 96
        private var gWw = 1f
        private var gHitY = 0f
        private var gKbH = 0f
        private val gKeyX = FloatArray(130)
        private val pointerKeys = android.util.SparseIntArray()

        private fun keyAt(x: Float, y: Float): Int {
            if (y < gHitY) return -1
            if (y < gHitY + gKbH * 0.62f) {
                for (k in gLo..gHi) if (isBlack(k) && x >= gKeyX[k] && x <= gKeyX[k] + gWw * 0.6f) return k
            }
            for (k in gLo..gHi) if (!isBlack(k) && x >= gKeyX[k] && x < gKeyX[k] + gWw) return k
            return -1
        }

        private fun touchOn(id: Int, key: Int) {
            if (key < 0) return
            pointerKeys.put(id, key)
            host.tutorialPlayerNoteOn(key, 100)
            userNoteOn(key)
        }

        private fun touchOff(id: Int) {
            val key = pointerKeys.get(id, -1)
            pointerKeys.delete(id)
            if (key >= 0) { host.tutorialPlayerNoteOff(key); userNoteOff(key) }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (!touchKeys) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val i = e.actionIndex
                    touchOn(e.getPointerId(i), keyAt(e.getX(i), e.getY(i)))
                }
                MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) {
                    val id = e.getPointerId(i)
                    val k = keyAt(e.getX(i), e.getY(i))
                    if (k != pointerKeys.get(id, -1)) { touchOff(id); touchOn(id, k) }
                }
                MotionEvent.ACTION_POINTER_UP -> touchOff(e.getPointerId(e.actionIndex))
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    for (j in pointerKeys.size() - 1 downTo 0) touchOff(pointerKeys.keyAt(j))
                }
            }
            return true
        }

        private fun showPopup(t: String, c: Int) { popup = t; popupColor = c; popupLeft = 0.7f; postInvalidateOnAnimation() }

        private fun flash(key: Int, color: Int) {
            if (key !in 0..127) return
            flashLeft[key] = 0.45f
            flashColor[key] = color
            postInvalidateOnAnimation()
        }

        private fun burst(key: Int, color: Int, count: Int) {
            if (key !in 0..127 || lastHitY == 0f) return
            val x = lastKeyCenter[key]
            repeat(count) {
                val a = Math.toRadians(200.0 + rnd.nextDouble() * 140.0)
                val sp = 250f + rnd.nextFloat() * 650f
                val life = 0.35f + rnd.nextFloat() * 0.45f
                particles.add(Particle(x, lastHitY, (Math.cos(a) * sp).toFloat(), (Math.sin(a) * sp).toFloat(),
                    life, life, if (rnd.nextInt(4) == 0) Color.WHITE else color, 3f + rnd.nextFloat() * 5f))
            }
            postInvalidateOnAnimation()
        }


        // ---- grand staff ------------------------------------------------------------------
        private val diat = intArrayOf(0, 0, 1, 1, 2, 3, 3, 4, 4, 5, 5, 6)
        private val sharp = booleanArrayOf(false, true, false, true, false, false, true, false, true, false, true, false)
        private val staffPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val clefPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.LEFT }
        private val oval = RectF()

        /** Diatonic step: C4 = 28, D4 = 29 … */
        private fun stepOf(k: Int) = (k / 12 - 1) * 7 + diat[k % 12]

        private fun drawStaff(c: Canvas, w: Float, h: Float) {
            staffPaint.shader = null
            staffPaint.color = Color.rgb(246, 243, 235) // paper
            c.drawRect(0f, 0f, w, h, staffPaint)
            val sp = h / 16f                       // distance between staff lines
            val midY = h / 2f                      // middle C
            fun y(step: Int) = midY - (step - 28) * sp / 2f
            val left = sp * 4.5f
            staffPaint.color = Color.rgb(60, 60, 70)
            staffPaint.strokeWidth = max(1.5f, sp * 0.08f)
            for (st in intArrayOf(30, 32, 34, 36, 38, 18, 20, 22, 24, 26)) c.drawLine(left - sp * 3.5f, y(st), w, y(st), staffPaint)
            // brace line
            c.drawRect(left - sp * 3.6f, y(38), left - sp * 3.45f, y(18), staffPaint)
            // clefs
            clefPaint.color = Color.rgb(40, 40, 50)
            if (clefPaint.hasGlyph("\uD834\uDD1E")) {
                clefPaint.textSize = sp * 6.2f
                c.drawText("\uD834\uDD1E", left - sp * 3.3f, y(30) + sp * 1.4f, clefPaint)
                clefPaint.textSize = sp * 3.2f
                c.drawText("\uD834\uDD22", left - sp * 3.3f, y(24) + sp * 1.5f, clefPaint)
            } else {
                clefPaint.textSize = sp * 1.6f
                clefPaint.isFakeBoldText = true
                c.drawText("G", left - sp * 3.0f, y(32) + sp * 0.55f, clefPaint)
                c.drawText("F", left - sp * 3.0f, y(24) + sp * 0.55f, clefPaint)
            }
            // playhead
            val playX = left + (w - left) * 0.12f
            staffPaint.color = Color.argb(140, 170, 120, 255)
            c.drawRect(playX - 2f, y(42), playX + 2f, y(14), staffPaint)

            val s = song ?: return
            val window = 4.0
            val pxs = ((w - playX) / window).toFloat()
            for (n in s.notes) {
                if (n.start > time + window) break
                if (n.end < time - 0.6) continue
                val x = playX + ((n.start - time) * pxs).toFloat()
                if (x < left - sp) continue
                val st = stepOf(n.key)
                val ny = y(st)
                // ledger lines
                staffPaint.color = Color.rgb(60, 60, 70)
                var l = 16
                while (l >= st) { c.drawLine(x - sp, y(l), x + sp, y(l), staffPaint); l -= 2 }
                l = 40
                while (l <= st) { c.drawLine(x - sp, y(l), x + sp, y(l), staffPaint); l += 2 }
                if (st == 28) c.drawLine(x - sp, y(28), x + sp, y(28), staffPaint)
                // note color
                val mine = isUserNote(n) || mode == Mode.WATCH
                val col = when (n.state) {
                    1 -> if (isUserNote(n)) Color.rgb(46, 160, 90) else handColor(n.hand)
                    2 -> Color.rgb(220, 60, 60)
                    3 -> Color.argb(90, 80, 80, 90)
                    else -> if (n.hand == 0) Color.rgb(20, 120, 200) else Color.rgb(220, 120, 20)
                }
                // duration line
                val xe = playX + ((n.end - time) * pxs).toFloat()
                staffPaint.color = Color.argb(if (mine) 90 else 45, Color.red(col), Color.green(col), Color.blue(col))
                c.drawRect(x, ny - sp * 0.18f, xe, ny + sp * 0.18f, staffPaint)
                // notehead
                staffPaint.color = if (mine) col else Color.argb(120, Color.red(col), Color.green(col), Color.blue(col))
                c.save()
                c.rotate(-20f, x, ny)
                oval.set(x - sp * 0.62f, ny - sp * 0.45f, x + sp * 0.62f, ny + sp * 0.45f)
                c.drawOval(oval, staffPaint)
                c.restore()
                if (sharp[n.key % 12]) {
                    clefPaint.textSize = sp * 1.3f
                    clefPaint.isFakeBoldText = true
                    clefPaint.color = staffPaint.color
                    c.drawText("#", x - sp * 1.9f, ny + sp * 0.45f, clefPaint)
                }
                if (noteNames != 0 && mine) {
                    text.textSize = sp * 0.95f
                    text.color = Color.rgb(90, 90, 110)
                    c.drawText(name(n.key), x, ny - sp * 0.9f, text)
                }
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            bgShader = LinearGradient(0f, 0f, 0f, h.toFloat(),
                intArrayOf(Color.rgb(8, 8, 20), Color.rgb(22, 16, 40), Color.rgb(10, 10, 18)), null, Shader.TileMode.CLAMP)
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
            val (lo, hi) = displayRange()
            val whiteCount = (lo..hi).count { !isBlack(it) }
            val ww = w / whiteCount
            val kbH = h * 0.24f
            val hitY = h - kbH
            lastHitY = hitY
            val secondsVisible = 3.0
            val staffH = if (showStaff) h * 0.36f else 0f
            val pps = (hitY - staffH) / secondsVisible

            if (shake > 0f) shake = max(0f, shake - dt)
            val dx = if (shake > 0f) (rnd.nextFloat() - 0.5f) * 14f * (shake / 0.25f) else 0f
            c.save()
            c.translate(dx, 0f)

            paint.shader = bgShader
            c.drawRect(-20f, 0f, w + 20f, h, paint)
            paint.shader = null

            val whiteIndex = IntArray(130)
            var wi = 0
            for (k in lo..hi) { whiteIndex[k] = wi; if (!isBlack(k)) wi++ }
            fun keyX(k: Int): Float = if (!isBlack(k)) whiteIndex[k] * ww else whiteIndex[k] * ww - ww * 0.3f
            fun keyW(k: Int): Float = if (!isBlack(k)) ww else ww * 0.6f
            for (k in lo..hi) { lastKeyCenter[k] = keyX(k) + keyW(k) / 2; gKeyX[k] = keyX(k) }
            gLo = lo; gHi = hi; gWw = ww; gHitY = hitY; gKbH = kbH

            for (k in lo..hi) {
                if (k % 12 == 0) { paint.color = Color.argb(45, 140, 160, 255); c.drawRect(keyX(k), 0f, keyX(k) + 1.5f, hitY, paint) }
                else if (k % 12 == 5) { paint.color = Color.argb(18, 140, 160, 255); c.drawRect(keyX(k), 0f, keyX(k) + 1f, hitY, paint) }
            }

            // Loop markers in the note area
            if (loopOn) {
                for (lt in doubleArrayOf(loopA, loopB)) {
                    val y = (hitY - (lt - time) * pps).toFloat()
                    if (y in 0f..hitY) {
                        paint.color = Color.argb(150, 255, 214, 0)
                        c.drawRect(0f, y - 1.5f, w, y + 1.5f, paint)
                    }
                }
            }

            // Falling notes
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
                    val alpha = if (n.state == 3) 60 else if (mine) 255 else 120
                    val radius = min(kw * 0.35f, 14f)
                    paint.color = withAlpha(col, alpha)
                    paint.setShadowLayer(if (mine) 22f else 8f, 0f, 0f, withAlpha(col, if (mine) 200 else 60))
                    c.drawRoundRect(rect, radius, radius, paint)
                    paint.clearShadowLayer()
                    glow.style = Paint.Style.STROKE
                    glow.strokeWidth = 2f
                    glow.color = withAlpha(lighten(col, 0.6f), if (mine) 200 else 80)
                    c.drawRoundRect(rect, radius, radius, glow)
                    glow.style = Paint.Style.FILL
                    // note name (and a small arrow if the note was moved by an octave to fit)
                    if (noteNames != 0 && mine && rect.height() > kw * 0.8f && kw > 16f) {
                        text.color = withAlpha(Color.rgb(10, 10, 25), 210)
                        text.textSize = min(kw * (if (noteNames == 2) 0.38f else 0.5f), 26f)
                        c.drawText(name(n.key), rect.centerX(), rect.bottom - 8f, text)
                    }
                    if (n.key != n.origKey && rect.height() > kw * 1.4f) {
                        text.color = withAlpha(Color.WHITE, 200)
                        text.textSize = min(kw * 0.45f, 22f)
                        c.drawText(if (n.key > n.origKey) "▲" else "▼", rect.centerX(), rect.top + text.textSize + 2f, text)
                    }
                }
            }

            // Chord names: a tag where each chord starts, and the current chord at top-left.
            if (chordNames && chords.isNotEmpty()) {
                text.textAlign = Paint.Align.LEFT
                var current: String? = null
                for ((ct, nm) in chords) {
                    if (ct <= time) current = nm
                    if (ct < time - 0.2 || ct > time + secondsVisible) continue
                    val y = (hitY - (ct - time) * pps).toFloat()
                    text.textSize = 26f
                    val tw = text.measureText(nm)
                    rect.set(8f, y - 34f, 8f + tw + 20f, y - 4f)
                    paint.color = Color.argb(170, 40, 37, 70)
                    c.drawRoundRect(rect, 10f, 10f, paint)
                    text.color = colGold
                    c.drawText(nm, 18f, y - 11f, text)
                }
                if (current != null) {
                    text.textSize = 44f
                    text.color = withAlpha(colGold, 230)
                    text.setShadowLayer(14f, 0f, 0f, withAlpha(colGold, 120))
                    c.drawText(current, w - text.measureText(current) - 20f, staffH + 52f, text)
                    text.clearShadowLayer()
                }
                text.textAlign = Paint.Align.CENTER
            }

            // Sustain pedal indicator
            if (sustainDown) {
                text.textAlign = Paint.Align.LEFT
                text.textSize = 24f
                val label = "PEDAL ▼"
                val tw = text.measureText(label)
                rect.set(12f, hitY - 48f, 12f + tw + 24f, hitY - 12f)
                paint.color = Color.rgb(179, 136, 255)
                paint.setShadowLayer(14f, 0f, 0f, Color.rgb(179, 136, 255))
                c.drawRoundRect(rect, 12f, 12f, paint)
                paint.clearShadowLayer()
                text.color = Color.rgb(20, 16, 40)
                c.drawText(label, 24f, hitY - 21f, text)
                text.textAlign = Paint.Align.CENTER
            }

            val lit = IntArray(130) { -1 }
            if (s != null) for (n in s.notes) {
                if (n.start > time) break
                if (n.end > time && n.key in lo..hi && n.state != 3) lit[n.key] = n.hand
            }
            val expected = BooleanArray(130)
            if (waiting && s != null) {
                val next = s.notes.firstOrNull { it.state == 0 && isUserNote(it) }
                if (next != null) s.notes.filter { it.state == 0 && isUserNote(it) && it.start >= next.start && it.start - next.start < 0.05 }
                    .forEach { expected[it.key] = true }
            }

            fun activeColor(k: Int): Int? = when {
                flashLeft[k] > 0f -> flashColor[k]
                userDown[k] || takeDown[k] -> Color.rgb(179, 136, 255)
                expected[k] -> colGold
                lit[k] >= 0 -> handColor(lit[k])
                else -> null
            }

            for (k in lo..hi) {
                val col = activeColor(k) ?: continue
                val cx = keyX(k) + keyW(k) / 2
                val bw = keyW(k) * 1.3f
                val beamH = kbH * (if (flashLeft[k] > 0f) 1.6f else 1.0f)
                paint.shader = LinearGradient(0f, hitY, 0f, hitY - beamH, withAlpha(col, 150), withAlpha(col, 0), Shader.TileMode.CLAMP)
                c.drawRect(cx - bw / 2, hitY - beamH, cx + bw / 2, hitY, paint)
                paint.shader = null
            }

            val lineCol = if (waiting) colGold else Color.rgb(170, 120, 255)
            paint.color = lineCol
            paint.setShadowLayer(16f, 0f, 0f, lineCol)
            c.drawRect(-20f, hitY - 3f, w + 20f, hitY, paint)
            paint.clearShadowLayer()

            paint.color = Color.rgb(12, 12, 16)
            c.drawRect(-20f, hitY, w + 20f, h, paint)

            // White keys
            for (k in lo..hi) {
                if (isBlack(k)) continue
                val x = keyX(k)
                rect.set(x + 1.5f, hitY + 2f, x + ww - 1.5f, h - 2f)
                val col = activeColor(k)
                paint.shader = if (col != null) LinearGradient(0f, hitY, 0f, h, lighten(col, 0.35f), col, Shader.TileMode.CLAMP)
                    else LinearGradient(0f, hitY, 0f, h, Color.rgb(205, 205, 212), Color.WHITE, Shader.TileMode.CLAMP)
                if (col != null) paint.setShadowLayer(18f, 0f, 0f, col)
                c.drawRoundRect(rect, 7f, 7f, paint)
                paint.clearShadowLayer()
                paint.shader = null
                val label = when {
                    noteNames != 0 && ww > 18f -> if (k % 12 == 0) name(k, true) else name(k)
                    k % 12 == 0 -> letters[0] + (k / 12 - 1)
                    else -> null
                }
                if (label != null) {
                    text.color = if (k % 12 == 0) Color.rgb(70, 70, 95) else Color.rgb(120, 120, 140)
                    text.textSize = min(ww * (if (label.length > 2) 0.32f else 0.42f), 24f)
                    c.drawText(label, x + ww / 2, h - 10f, text)
                }
            }
            // Black keys
            for (k in lo..hi) {
                if (!isBlack(k)) continue
                val x = keyX(k)
                rect.set(x, hitY + 2f, x + ww * 0.6f, hitY + kbH * 0.62f)
                val col = activeColor(k)
                paint.shader = if (col != null) LinearGradient(0f, hitY, 0f, rect.bottom, lighten(col, 0.2f), col, Shader.TileMode.CLAMP)
                    else LinearGradient(0f, hitY, 0f, rect.bottom, Color.rgb(20, 20, 24), Color.rgb(58, 58, 66), Shader.TileMode.CLAMP)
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

            // Scrolling grand staff (note reading)
            if (showStaff) drawStaff(c, w, staffH)

            // Verse counter
            val verse = currentVerse()
            if (verse > 0) {
                text.textAlign = Paint.Align.LEFT
                text.textSize = 30f
                text.color = withAlpha(Color.WHITE, 220)
                c.drawText("Verse $verse of $verses", 20f, staffH + 44f, text)
                text.textAlign = Paint.Align.CENTER
            }

            // Count-in numbers
            if (s != null && playing && time < 0 && countIn) {
                val beatsLeft = (-time / s.beatSec).toInt() + 1
                if (beatsLeft <= s.beatsPerBar) {
                    text.textSize = min(h * 0.22f, 160f)
                    text.color = withAlpha(Color.WHITE, 200)
                    text.setShadowLayer(30f, 0f, 0f, colRight)
                    c.drawText("$beatsLeft", w / 2, hitY * 0.55f, text)
                    text.clearShadowLayer()
                }
            }

            if (popupLeft > 0f) {
                popupLeft = max(0f, popupLeft - dt)
                val a = (255 * min(1f, popupLeft / 0.3f)).toInt()
                text.textSize = min(h * 0.09f, 72f)
                text.color = withAlpha(popupColor, a)
                text.setShadowLayer(20f, 0f, 0f, withAlpha(popupColor, a))
                c.drawText(popup, w / 2, hitY * 0.35f - (0.7f - popupLeft) * 60f, text)
                text.clearShadowLayer()
            }

            if (s == null) {
                text.color = Color.LTGRAY
                text.textSize = 40f
                c.drawText("Tap \"☰ Songs\" to pick a song", w / 2, hitY / 2, text)
            } else if (!playing && time <= leadIn + 0.001 && results.visibility != View.VISIBLE) {
                text.color = Color.LTGRAY
                text.textSize = 36f
                c.drawText(if (mode == Mode.WAIT) "Press ▶ Play or just start playing" else "Press ▶ Play", w / 2, hitY / 2, text)
            }

            val anyFlash = flashLeft.any { it > 0f }
            if (particles.isNotEmpty() || anyFlash || popupLeft > 0f || shake > 0f) postInvalidateOnAnimation()
            else lastNs = 0L
        }
    }
}
