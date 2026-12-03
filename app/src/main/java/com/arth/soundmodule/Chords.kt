package com.arth.soundmodule

/** Finds chord names (C, G7, Am/E, …) for groups of notes that start together. */
object Chords {
    private val names = arrayOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")

    // suffix to intervals above the root
    private val templates = listOf(
        "" to setOf(0, 4, 7), "m" to setOf(0, 3, 7), "7" to setOf(0, 4, 7, 10), "maj7" to setOf(0, 4, 7, 11),
        "m7" to setOf(0, 3, 7, 10), "dim" to setOf(0, 3, 6), "dim7" to setOf(0, 3, 6, 9), "m7b5" to setOf(0, 3, 6, 10),
        "aug" to setOf(0, 4, 8), "sus4" to setOf(0, 5, 7), "sus2" to setOf(0, 2, 7), "6" to setOf(0, 4, 7, 9),
        "add9" to setOf(0, 2, 4, 7), "7" to setOf(0, 4, 10), "maj7" to setOf(0, 4, 11),
    )

    fun name(keys: Collection<Int>): String? {
        val pcs = keys.map { it % 12 }.toSet()
        if (pcs.size < 3) return null
        val bass = keys.minOrNull()!! % 12
        // Try the bass note as root first, so inversions are named sensibly.
        val roots = listOf(bass) + pcs.filter { it != bass }
        for (root in roots) {
            val rel = pcs.map { (it - root + 12) % 12 }.toSet()
            val match = templates.firstOrNull { it.second == rel } ?: continue
            val base = names[root] + match.first
            return if (root == bass) base else base + "/" + names[bass]
        }
        return null
    }

    /** Chord changes over the whole song: (time, name), skipping repeats. */
    fun detect(song: TutorialSong): List<Pair<Double, String>> {
        val out = mutableListOf<Pair<Double, String>>()
        val notes = song.notes
        var i = 0
        while (i < notes.size) {
            val t0 = notes[i].start
            // Notes starting together, plus notes still held from just before (e.g. a held bass).
            val group = notes.filter { it.start >= t0 - 0.001 && it.start < t0 + 0.06 }.map { it.origKey }.toMutableSet()
            notes.filter { it.start < t0 - 0.001 && it.end > t0 + 0.1 }.forEach { group.add(it.origKey) }
            val nm = name(group)
            if (nm != null && out.lastOrNull()?.second != nm) out.add(t0 to nm)
            while (i < notes.size && notes[i].start < t0 + 0.06) i++
        }
        return out
    }
}
