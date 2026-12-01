package com.arth.soundmodule

import android.content.res.AssetManager

/** Bridge to the C++ engine (Oboe + TinySoundFont). */
object NativeEngine {
    init {
        System.loadLibrary("soundmodule")
    }

    external fun start(): Boolean
    external fun stop()
    external fun audioInfo(): String

    external fun loadAsset(assets: AssetManager, name: String): Boolean
    external fun loadFile(path: String): Boolean

    /** Each entry is "bank|number|name". */
    external fun presets(): Array<String>
    external fun setPreset(index: Int)

    external fun noteOn(key: Int, velocity: Int)
    external fun noteOff(key: Int)
    external fun control(cc: Int, value: Int)
    external fun pitchBend(value14bit: Int)
    external fun setVolume(volume: Float)
    external fun allNotesOff()

    /** UI feedback sounds: 1 = correct, 2 = wrong, 3 = combo. */
    external fun playFx(kind: Int)
}
