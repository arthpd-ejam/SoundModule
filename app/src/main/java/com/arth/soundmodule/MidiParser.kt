package com.arth.soundmodule

/**
 * Turns a raw MIDI byte stream into channel messages.
 * Handles running status, skips SysEx, system common and real-time bytes.
 */
class MidiParser(private val sink: (status: Int, data1: Int, data2: Int) -> Unit) {
    private var running = 0
    private var needed = 0
    private var count = 0
    private val data = IntArray(2)
    private var inSysex = false

    fun feed(bytes: ByteArray, offset: Int, length: Int) {
        for (i in offset until offset + length) {
            val v = bytes[i].toInt() and 0xFF
            when {
                v >= 0xF8 -> continue                   // real-time (clock, active sensing)
                v == 0xF0 -> { inSysex = true; running = 0 }
                v == 0xF7 -> inSysex = false
                v and 0x80 != 0 -> {
                    inSysex = false
                    count = 0
                    if (v >= 0xF0) {
                        running = 0                     // system common: ignore with its data
                    } else {
                        running = v
                        val type = v and 0xF0
                        needed = if (type == 0xC0 || type == 0xD0) 1 else 2
                    }
                }
                inSysex || running == 0 -> continue
                else -> {
                    data[count++] = v
                    if (count == needed) {
                        sink(running, data[0], if (needed == 2) data[1] else 0)
                        count = 0
                    }
                }
            }
        }
    }
}
