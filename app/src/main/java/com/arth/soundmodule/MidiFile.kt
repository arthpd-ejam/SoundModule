package com.arth.soundmodule

/** One note of a tutorial song. hand: 0 = right, 1 = left. */
class TutorialNote(
    /** Pitch as written in the file. */
    val origKey: Int,
    val start: Double,
    val end: Double,
    val velocity: Int,
    /** 0 = right, 1 = left (can be changed by the hand fixer) */
    var hand: Int,
    /** Source part in the file: track * 16 + channel */
    val part: Int = 0,
) {
    /** Hand as first assigned when the file was read (used to undo the hand fixer). */
    val origHand: Int = hand
    /** True when this note is the top voice (melody) at its start. */
    var isMelody = false
    /** Pitch to play/show (may be moved by octaves to fit the player's keyboard). */
    var key = origKey
    /** 0 = pending, 1 = hit / played, 2 = missed, 3 = skipped (before a seek point) */
    var state = 0
}

/**
 * beatSec: length of one beat (time-signature denominator) in seconds at the first tempo;
 * beatsPerBar: time-signature numerator.
 */
class TutorialSong(
    val title: String,
    val notes: List<TutorialNote>,
    val beatSec: Double = 0.5,
    val beatsPerBar: Int = 4,
    /** part id -> display name (track name / channel) */
    val partNames: Map<Int, String> = emptyMap(),
) {
    init { markMelody() }

    /** Marks the highest-sounding note at each moment as melody. */
    fun markMelody() {
        val active = ArrayList<TutorialNote>()
        for (n in notes) {
            active.removeAll { it.end <= n.start + 0.03 }
            n.isMelody = true
            for (m in active) {
                if (m.key > n.key) n.isMelody = false
                else if (m.key < n.key && m.start > n.start - 0.03) m.isMelody = false
            }
            active.add(n)
        }
    }

    /** Copy of this song played `times` times in a row (hymn verses), with one bar of rest between. */
    fun repeated(times: Int): TutorialSong {
        if (times <= 1) return this
        val gap = beatSec * beatsPerBar
        val span = duration + gap
        val all = ArrayList<TutorialNote>(notes.size * times)
        for (v in 0 until times) for (n in notes) {
            all.add(TutorialNote(n.origKey, n.start + v * span, n.end + v * span, n.velocity, n.hand, n.part).also { it.isMelody = n.isMelody })
        }
        return TutorialSong(title, all, beatSec, beatsPerBar, partNames).also { it.verseSpan = span }
    }

    /** Length of one verse including the gap (only for repeated songs). */
    var verseSpan = 0.0

    val duration: Double = notes.maxOfOrNull { it.end } ?: 0.0
    val minKey: Int get() = notes.minOfOrNull { it.key } ?: 60
    val maxKey: Int get() = notes.maxOfOrNull { it.key } ?: 72
    fun reset() = notes.forEach { it.state = 0 }
}

/** Minimal Standard MIDI File (.mid) reader: notes, tempo map, track names. */
object MidiFile {

    private class Reader(val b: ByteArray, var p: Int = 0) {
        fun u8(): Int = b[p++].toInt() and 0xFF
        fun u16(): Int = (u8() shl 8) or u8()
        fun u32(): Int = (u16() shl 16) or u16()
        fun vlq(): Int {
            var v = 0
            repeat(4) {
                val c = u8()
                v = (v shl 7) or (c and 0x7F)
                if (c and 0x80 == 0) return v
            }
            return v
        }
        fun str(n: Int): String = String(b, p, n, Charsets.ISO_8859_1).also { p += n }
    }

    private class RawNote(val track: Int, val ch: Int, val key: Int, val vel: Int, val startTick: Long, var endTick: Long)

    fun parse(bytes: ByteArray, title: String): TutorialSong {
        val r = Reader(bytes)
        require(bytes.size > 14 && r.str(4) == "MThd") { "Not a MIDI file" }
        val headerLen = r.u32()
        r.u16() // format
        val trackCount = r.u16()
        val division = r.u16()
        r.p = 8 + headerLen
        val ppq = if (division and 0x8000 != 0) 480 else division.coerceAtLeast(1)

        val tempos = mutableListOf(0L to 500_000)
        var tsNum = 4
        var tsDen = 4
        var tsSeen = false
        val names = mutableMapOf<Int, String>()
        val raw = mutableListOf<RawNote>()

        var t = 0
        while (t < trackCount && r.p + 8 <= bytes.size) {
            val id = r.str(4)
            val len = r.u32()
            val end = minOf(bytes.size, r.p + len)
            if (id != "MTrk") { r.p = end; continue }
            val track = t++
            var tick = 0L
            var running = 0
            val open = HashMap<Int, ArrayDeque<RawNote>>()
            try {
                while (r.p < end) {
                    tick += r.vlq()
                    var st = r.u8()
                    if (st < 0x80) { r.p--; st = running } else if (st < 0xF0) running = st
                    when {
                        st == 0xFF -> {
                            val type = r.u8()
                            val l = r.vlq()
                            when {
                                type == 0x51 && l == 3 -> tempos.add(tick to ((r.u8() shl 16) or (r.u8() shl 8) or r.u8()))
                                type == 0x03 && l > 0 -> names[track] = r.str(l)
                                type == 0x58 && l >= 2 && !tsSeen -> {
                                    tsNum = r.u8().coerceIn(1, 32)
                                    tsDen = 1 shl r.u8().coerceIn(0, 5)
                                    tsSeen = true
                                    r.p += l - 2
                                }
                                else -> r.p += l
                            }
                        }
                        st == 0xF0 || st == 0xF7 -> r.p += r.vlq()
                        st >= 0x80 -> {
                            val type = st and 0xF0
                            val ch = st and 0x0F
                            val d1 = r.u8()
                            val d2 = if (type == 0xC0 || type == 0xD0) 0 else r.u8()
                            if (ch == 9) continue // drums
                            val id2 = (ch shl 7) or d1
                            if (type == 0x90 && d2 > 0) {
                                val n = RawNote(track, ch, d1, d2, tick, -1)
                                open.getOrPut(id2) { ArrayDeque() }.addLast(n)
                                raw.add(n)
                            } else if (type == 0x80 || type == 0x90) {
                                open[id2]?.removeFirstOrNull()?.endTick = tick
                            }
                        }
                        else -> break // corrupt
                    }
                }
            } catch (_: IndexOutOfBoundsException) { /* truncated track: keep what we have */ }
            open.values.forEach { q -> q.forEach { it.endTick = tick } }
            r.p = end
        }

        // Tempo map → seconds
        val sorted = tempos.sortedBy { it.first }
        val segTick = LongArray(sorted.size)
        val segSec = DoubleArray(sorted.size)
        val segTempo = IntArray(sorted.size)
        for (i in sorted.indices) {
            segTick[i] = sorted[i].first
            segTempo[i] = sorted[i].second
            segSec[i] = if (i == 0) 0.0
                else segSec[i - 1] + (segTick[i] - segTick[i - 1]) * segTempo[i - 1] / 1e6 / ppq
        }
        fun secs(tick: Long): Double {
            var i = segTick.size - 1
            while (i > 0 && segTick[i] > tick) i--
            return segSec[i] + (tick - segTick[i]) * segTempo[i] / 1e6 / ppq
        }

        val hands = assignHands(raw, names)
        val notes = raw.filter { it.endTick >= it.startTick }.map { n ->
            val s = secs(n.startTick)
            val e = maxOf(secs(n.endTick), s + 0.05)
            TutorialNote(n.key, s, e, n.vel, hands(n), n.track * 16 + n.ch)
        }.sortedWith(compareBy({ it.start }, { it.key }))
        val partNames = raw.map { it.track * 16 + it.ch }.distinct().sorted().associateWith { part ->
            val tr = part / 16
            val nm = names[tr]?.trim()?.takeIf { it.isNotEmpty() } ?: "Track ${tr + 1}"
            val chans = raw.filter { it.track == tr }.map { it.ch }.distinct()
            if (chans.size > 1) "$nm · ch ${part % 16 + 1}" else nm
        }
        val firstTempo = sorted.lastOrNull { it.first == 0L }?.second ?: sorted.first().second
        val beatSec = firstTempo / 1e6 * 4.0 / tsDen
        return TutorialSong(title, notes, beatSec, tsNum, partNames)
    }

    /** Decides which hand plays each note: by track name, else by track order, else by pitch. */
    private fun assignHands(raw: List<RawNote>, names: Map<Int, String>): (RawNote) -> Int {
        val tracks = raw.map { it.track }.distinct().sorted()
        val byName = HashMap<Int, Int>()
        for (tr in tracks) {
            val n = names[tr]?.lowercase() ?: continue
            when {
                // English, French, Spanish, German, Italian
                listOf("left", "gauche", "izquierda", "links", "sinistra", "bass").any { it in n } ||
                    Regex("\\b(lh|mg|m\\.g\\.)\\b").containsMatchIn(n) -> byName[tr] = 1
                listOf("right", "droite", "derecha", "rechts", "destra", "melody").any { it in n } ||
                    Regex("\\b(rh|md|m\\.d\\.)\\b").containsMatchIn(n) -> byName[tr] = 0
            }
        }
        if (byName.size == tracks.size && tracks.isNotEmpty()) return { byName[it.track] ?: 0 }
        if (tracks.size == 2) {
            // Higher-pitched track is the right hand.
            val avg = tracks.associateWith { tr -> raw.filter { it.track == tr }.map { it.key }.average() }
            val right = tracks.maxByOrNull { avg[it] ?: 0.0 }
            return { if (it.track == right) 0 else 1 }
        }
        return { if (it.key < 60) 1 else 0 }
    }
}
