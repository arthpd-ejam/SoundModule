# SoundModule

A simple Android "sound module": plug a USB MIDI keyboard into the phone (OTG adapter) and play SoundFont (SF2) instruments with low latency.

## Get the app
Download **SoundModule.apk** from the [latest-build release](../../releases/tag/latest-build) on your phone and install it (allow "install unknown apps" once). Every push to `main` rebuilds it automatically.

## Features (v1)
- Auto-detects USB MIDI keyboards (plug in any time)
- Built-in General MIDI bank (GeneralUser GS, 287 sounds incl. drum kits)
- Add your own `.sf2` files with **+ SF2** (e.g. a Mellotron SoundFont); they're copied into the app and remembered
- Searchable sound list; remembers the last sound per SoundFont
- Velocity modes: Fixed / Light touch / Normal / Heavy
- Sustain pedal, pitch bend, mod/volume CCs
- Volume slider, "Stop all notes" panic button, on-screen test note

## Tech
- Kotlin UI (no AndroidX dependencies), `android.media.midi` for input
- C++ engine: [Oboe](https://github.com/google/oboe) for low-latency audio, [TinySoundFont](https://github.com/schellingb/TinySoundFont) (MIT) for SF2 playback
- Built by GitHub Actions (`.github/workflows/build.yml`), no Android Studio needed

## Credits
- GeneralUser GS by S. Christian Collins — see `licenses/GeneralUser-GS-LICENSE.txt`, https://schristiansen.com/generaluser-gs/
- TinySoundFont by Bernhard Schelling (MIT)

## Roadmap
- v2: song presets/favorites, transpose, reverb & chorus
- v3: SFZ support, Mellotron mode (tape time limit + wow/flutter)
