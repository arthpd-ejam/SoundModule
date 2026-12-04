// SoundModule native engine: Oboe audio output + TinySoundFont SF2 synth.
//
// Threading model
//  - The audio callback owns all synth state changes. Other threads (MIDI,
//    UI) never touch the synth directly: they append events to a queue under
//    `mtx`, and the audio callback drains it with try_lock so it never blocks.
//  - Loading a SoundFont happens off the audio thread; the finished font is
//    swapped in under the same mutex.

#include <jni.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <oboe/Oboe.h>

#include <atomic>
#include <cmath>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#define TSF_IMPLEMENTATION
#include "tsf.h"

#define LOG_TAG "SoundModule"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int kChannel = 0;
constexpr int kMaxVoices = 128;

enum class EvType { NoteOn, NoteOff, Control, PitchBend, SetPreset, SetVolume, AllOff, Fx, ChannelVolume };

struct Event {
    EvType type;
    int a;
    int b;
    float f;
    int ch = 0;   // synth channel: 0 = the player's notes, 1 = notes the app plays
};

/** Tiny built-in sound effects (UI feedback), mixed on top of the synth. */
struct FxVoice {
    float freq = 0, freqEnd = 0, phase = 0, amp = 0, t = 0, dur = 0;
    bool active = false;
};


/** Small Freeverb-style stereo reverb (4 combs + 2 allpasses per side). */
class Reverb {
public:
    void prepare(int rate) {
        const int combs[4] = {1116, 1188, 1277, 1356};
        const int alls[2] = {556, 441};
        float sc = rate / 44100.0f;
        for (int c = 0; c < 2; c++) {
            int spread = c == 0 ? 0 : 23;
            for (int i = 0; i < 4; i++) { comb[c][i].assign((size_t)((combs[i] + spread) * sc), 0.0f); combIdx[c][i] = 0; store[c][i] = 0; }
            for (int i = 0; i < 2; i++) { all[c][i].assign((size_t)((alls[i] + spread) * sc), 0.0f); allIdx[c][i] = 0; }
        }
        ready = true;
    }

    void process(float* out, int frames, float wet, float room) {
        if (!ready || wet <= 0.0001f) return;
        const float feedback = 0.70f + room * 0.28f;
        const float damp = 0.3f;
        for (int n = 0; n < frames; n++) {
            float in = (out[2 * n] + out[2 * n + 1]) * 0.03f;
            for (int c = 0; c < 2; c++) {
                float acc = 0;
                for (int i = 0; i < 4; i++) {
                    std::vector<float>& b = comb[c][i];
                    size_t& idx = combIdx[c][i];
                    float y = b[idx];
                    store[c][i] = y * (1 - damp) + store[c][i] * damp;
                    b[idx] = in + store[c][i] * feedback;
                    if (++idx >= b.size()) idx = 0;
                    acc += y;
                }
                for (int i = 0; i < 2; i++) {
                    std::vector<float>& b = all[c][i];
                    size_t& idx = allIdx[c][i];
                    float bo = b[idx];
                    float o = -acc + bo;
                    b[idx] = acc + bo * 0.5f;
                    if (++idx >= b.size()) idx = 0;
                    acc = o;
                }
                out[2 * n + c] += acc * wet;
            }
        }
    }

private:
    bool ready = false;
    std::vector<float> comb[2][4];
    std::vector<float> all[2][2];
    size_t combIdx[2][4] = {};
    size_t allIdx[2][2] = {};
    float store[2][4] = {};
};

struct PresetInfo {
    std::string name;
    int bank;
    int number;
};

class Engine : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
public:
    bool start() {
        std::lock_guard<std::mutex> streamLock(streamMtx);
        return openStreamLocked();
    }

    void stop() {
        std::lock_guard<std::mutex> streamLock(streamMtx);
        if (stream) {
            stream->stop();
            stream->close();
            stream.reset();
        }
    }

    int sampleRate() const { return currentRate.load(); }

    std::string audioInfo() {
        std::lock_guard<std::mutex> streamLock(streamMtx);
        if (!stream) return "Audio: not running";
        char buf[160];
        snprintf(buf, sizeof(buf), "Audio: %d Hz, %s, buffer %d frames (burst %d)",
                 stream->getSampleRate(),
                 stream->getAudioApi() == oboe::AudioApi::AAudio ? "AAudio" : "OpenSL ES",
                 stream->getBufferSizeInFrames(), stream->getFramesPerBurst());
        return buf;
    }

    // Takes ownership of `font` (already parsed, not yet in use).
    bool installFont(tsf* font) {
        if (!font) return false;
        tsf_set_output(font, TSF_STEREO_INTERLEAVED, currentRate.load(), 0.0f);
        tsf_set_max_voices(font, kMaxVoices);
        tsf_channel_set_presetindex(font, 0, 0);
        tsf_channel_set_presetindex(font, 1, 0);
        tsf_channel_set_volume(font, 0, chVol[0].load());
        tsf_channel_set_volume(font, 1, chVol[1].load());
        tsf_set_volume(font, volume.load());

        std::vector<PresetInfo> list;
        int count = tsf_get_presetcount(font);
        list.reserve(count);
        for (int i = 0; i < count; i++) {
            const char* n = tsf_get_presetname(font, i);
            list.push_back({n ? n : "", font->presets[i].bank, font->presets[i].preset});
        }

        tsf* old;
        {
            std::lock_guard<std::mutex> lk(mtx);
            old = synth;
            synth = font;
            pending.clear();
        }
        {
            std::lock_guard<std::mutex> lk(presetMtx);
            presets = std::move(list);
        }
        if (old) tsf_close(old);
        return true;
    }

    void push(const Event& e) {
        std::lock_guard<std::mutex> lk(mtx);
        if (pending.size() < 4096) pending.push_back(e);
    }

    void setVolume(float v) {
        volume.store(v);
        push({EvType::SetVolume, 0, 0, v});
    }

    std::vector<PresetInfo> presetList() {
        std::lock_guard<std::mutex> lk(presetMtx);
        return presets;
    }

    // ---- Oboe callbacks ----
    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* s, void* audioData, int32_t numFrames) override {
        float* out = static_cast<float*>(audioData);
        std::unique_lock<std::mutex> lk(mtx, std::try_to_lock);
        if (!lk.owns_lock() || !synth) {
            memset(out, 0, sizeof(float) * numFrames * 2);
            return oboe::DataCallbackResult::Continue;
        }
        for (const Event& e : pending) apply(e);
        pending.clear();
        tsf_render_float(synth, out, numFrames, 0);
        reverb.process(out, numFrames, reverbWet.load(), reverbRoom.load());
        renderFx(out, numFrames);
        return oboe::DataCallbackResult::Continue;
    }

    void onErrorAfterClose(oboe::AudioStream*, oboe::Result error) override {
        // Typically the output device changed (headphones plugged/unplugged).
        LOGI("Stream closed (%s), reopening", oboe::convertToText(error));
        std::lock_guard<std::mutex> streamLock(streamMtx);
        stream.reset();
        openStreamLocked();
    }

private:
    bool openStreamLocked() {
        if (stream) return true;
        oboe::AudioStreamBuilder b;
        b.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Exclusive)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(oboe::ChannelCount::Stereo)
            ->setUsage(oboe::Usage::Game)
            ->setDataCallback(this)
            ->setErrorCallback(this);
        oboe::Result r = b.openStream(stream);
        if (r != oboe::Result::OK) {
            LOGE("openStream failed: %s", oboe::convertToText(r));
            stream.reset();
            return false;
        }
        // Two bursts is the usual sweet spot between latency and glitches.
        stream->setBufferSizeInFrames(stream->getFramesPerBurst() * 2);
        int rate = stream->getSampleRate();
        if (rate != reverbRate) { reverb.prepare(rate); reverbRate = rate; }
        if (rate != currentRate.load()) {
            currentRate.store(rate);
            std::lock_guard<std::mutex> lk(mtx);
            if (synth) tsf_set_output(synth, TSF_STEREO_INTERLEAVED, rate, 0.0f);
        }
        r = stream->requestStart();
        if (r != oboe::Result::OK) {
            LOGE("requestStart failed: %s", oboe::convertToText(r));
            stream->close();
            stream.reset();
            return false;
        }
        LOGI("Stream started: %d Hz, burst %d", rate, stream->getFramesPerBurst());
        return true;
    }

    void apply(const Event& e) {
        switch (e.type) {
            case EvType::NoteOn:
                if (e.b > 0) tsf_channel_note_on(synth, e.ch, e.a, e.b / 127.0f);
                else tsf_channel_note_off(synth, e.ch, e.a);
                break;
            case EvType::NoteOff:
                tsf_channel_note_off(synth, e.ch, e.a);
                break;
            case EvType::Control:
                // Bank select is handled by the app's sound list, not the keyboard.
                if (e.a == 0 || e.a == 32) break;
                tsf_channel_midi_control(synth, kChannel, e.a, e.b);
                break;
            case EvType::PitchBend:
                tsf_channel_set_pitchwheel(synth, kChannel, e.a);
                break;
            case EvType::SetPreset:
                for (int c = 0; c < 2; c++) {
                    tsf_channel_sounds_off_all(synth, c);
                    tsf_channel_set_presetindex(synth, c, e.a);
                    tsf_channel_set_volume(synth, c, chVol[c].load());
                }
                break;
            case EvType::SetVolume:
                tsf_set_volume(synth, e.f);
                break;
            case EvType::ChannelVolume:
                tsf_channel_set_volume(synth, e.a, e.f);
                break;
            case EvType::Fx:
                startFx(e.a);
                break;
            case EvType::AllOff:
                for (int c = 0; c < 2; c++) {
                    tsf_channel_set_sustain(synth, c, 0);
                    tsf_channel_sounds_off_all(synth, c);
                }
                break;
        }
    }

    // ---- UI sound effects ----
    FxVoice fx[8];

    void addFxVoice(float f0, float f1, float amp, float dur, float delay = 0.0f) {
        for (FxVoice& v : fx) {
            if (v.active) continue;
            v.freq = f0; v.freqEnd = f1; v.amp = amp; v.dur = dur; v.t = -delay; v.phase = 0; v.active = true;
            return;
        }
    }

    // 1 = correct ("perfect"), 2 = wrong ("oops"), 3 = combo sparkle, 4/5 = metronome accent/tick
    void startFx(int kind) {
        switch (kind) {
            case 1: addFxVoice(2093.0f, 2093.0f, 0.05f, 0.09f); break;                   // soft high tick (C7)
            case 2: addFxVoice(220.0f, 150.0f, 0.10f, 0.18f); break;                      // soft low "bonk"
            case 4: addFxVoice(1760.0f, 1600.0f, 0.16f, 0.035f); break;                    // metronome accent
            case 5: addFxVoice(1320.0f, 1200.0f, 0.10f, 0.028f); break;                    // metronome tick
            case 3: addFxVoice(1567.98f, 1567.98f, 0.05f, 0.15f);                          // G6
                    addFxVoice(2093.0f, 2093.0f, 0.05f, 0.18f, 0.07f);                     // C7
                    addFxVoice(2637.0f, 2637.0f, 0.05f, 0.25f, 0.14f); break;              // E7
            default: break;
        }
    }

    void renderFx(float* out, int frames) {
        const float rate = static_cast<float>(currentRate.load());
        const float dt = 1.0f / rate;
        for (FxVoice& v : fx) {
            if (!v.active) continue;
            for (int i = 0; i < frames; i++) {
                v.t += dt;
                if (v.t < 0) continue;
                if (v.t >= v.dur) { v.active = false; break; }
                float x = v.t / v.dur;
                float f = v.freq + (v.freqEnd - v.freq) * x;
                // fast attack, exponential-ish decay
                float env = (v.t < 0.004f ? v.t / 0.004f : 1.0f) * (1.0f - x) * (1.0f - x);
                v.phase += 2.0f * 3.14159265f * f * dt;
                if (v.phase > 6.2831853f) v.phase -= 6.2831853f;
                float sample = sinf(v.phase) * v.amp * env;
                out[2 * i] += sample;
                out[2 * i + 1] += sample;
            }
        }
    }

public:
    std::atomic<float> chVol[2] = {{1.0f}, {1.0f}};
    std::atomic<float> reverbWet{0.0f};
    std::atomic<float> reverbRoom{0.6f};
private:
    Reverb reverb;
    int reverbRate = 0;

    std::mutex mtx;          // guards synth + pending
    std::mutex streamMtx;    // guards stream
    std::mutex presetMtx;    // guards presets
    tsf* synth = nullptr;
    std::vector<Event> pending;
    std::vector<PresetInfo> presets;
    std::shared_ptr<oboe::AudioStream> stream;
    std::atomic<int> currentRate{48000};
    std::atomic<float> volume{1.0f};
};

Engine& engine() {
    static Engine e;
    return e;
}

}  // namespace

extern "C" {

#define FN(name) Java_com_arth_soundmodule_NativeEngine_##name

JNIEXPORT jboolean JNICALL FN(start)(JNIEnv*, jobject) {
    return engine().start() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL FN(stop)(JNIEnv*, jobject) {
    engine().stop();
}

JNIEXPORT jstring JNICALL FN(audioInfo)(JNIEnv* env, jobject) {
    return env->NewStringUTF(engine().audioInfo().c_str());
}

JNIEXPORT jboolean JNICALL FN(loadAsset)(JNIEnv* env, jobject, jobject assetManager, jstring jname) {
    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    const char* name = env->GetStringUTFChars(jname, nullptr);
    AAsset* asset = AAssetManager_open(mgr, name, AASSET_MODE_BUFFER);
    env->ReleaseStringUTFChars(jname, name);
    if (!asset) {
        LOGE("asset not found");
        return JNI_FALSE;
    }
    const void* buf = AAsset_getBuffer(asset);
    off_t len = AAsset_getLength(asset);
    tsf* font = buf ? tsf_load_memory(buf, static_cast<int>(len)) : nullptr;
    AAsset_close(asset);
    if (!font) {
        LOGE("failed to parse asset soundfont");
        return JNI_FALSE;
    }
    return engine().installFont(font) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL FN(loadFile)(JNIEnv* env, jobject, jstring jpath) {
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    tsf* font = tsf_load_filename(path);
    env->ReleaseStringUTFChars(jpath, path);
    if (!font) {
        LOGE("failed to parse soundfont file");
        return JNI_FALSE;
    }
    return engine().installFont(font) ? JNI_TRUE : JNI_FALSE;
}

// Returns presets as "bank|number|name" strings.
JNIEXPORT jobjectArray JNICALL FN(presets)(JNIEnv* env, jobject) {
    std::vector<PresetInfo> list = engine().presetList();
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(list.size()), strCls, nullptr);
    for (size_t i = 0; i < list.size(); i++) {
        std::string s = std::to_string(list[i].bank) + "|" + std::to_string(list[i].number) + "|" + list[i].name;
        jstring js = env->NewStringUTF(s.c_str());
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), js);
        env->DeleteLocalRef(js);
    }
    return arr;
}

JNIEXPORT void JNICALL FN(setPreset)(JNIEnv*, jobject, jint index) {
    engine().push({EvType::SetPreset, index, 0, 0.0f});
}

JNIEXPORT void JNICALL FN(noteOn)(JNIEnv*, jobject, jint key, jint vel) {
    engine().push({EvType::NoteOn, key, vel, 0.0f});
}

JNIEXPORT void JNICALL FN(noteOff)(JNIEnv*, jobject, jint key) {
    engine().push({EvType::NoteOff, key, 0, 0.0f});
}

JNIEXPORT void JNICALL FN(control)(JNIEnv*, jobject, jint cc, jint value) {
    engine().push({EvType::Control, cc, value, 0.0f});
}

JNIEXPORT void JNICALL FN(pitchBend)(JNIEnv*, jobject, jint value14bit) {
    engine().push({EvType::PitchBend, value14bit, 0, 0.0f});
}

JNIEXPORT void JNICALL FN(setVolume)(JNIEnv*, jobject, jfloat v) {
    engine().setVolume(v);
}

JNIEXPORT void JNICALL FN(playFx)(JNIEnv*, jobject, jint kind) {
    engine().push({EvType::Fx, kind, 0, 0.0f});
}

JNIEXPORT void JNICALL FN(noteOnCh)(JNIEnv*, jobject, jint ch, jint key, jint vel) {
    Event e{EvType::NoteOn, key, vel, 0.0f};
    e.ch = ch & 1;
    engine().push(e);
}

JNIEXPORT void JNICALL FN(noteOffCh)(JNIEnv*, jobject, jint ch, jint key) {
    Event e{EvType::NoteOff, key, 0, 0.0f};
    e.ch = ch & 1;
    engine().push(e);
}

/** ch 0 = the player's notes, ch 1 = notes the app plays. */
JNIEXPORT void JNICALL FN(setChannelVolume)(JNIEnv*, jobject, jint ch, jfloat v) {
    engine().chVol[ch & 1].store(v);
    engine().push({EvType::ChannelVolume, ch & 1, 0, v});
}

JNIEXPORT void JNICALL FN(setReverb)(JNIEnv*, jobject, jfloat wet, jfloat room) {
    engine().reverbWet.store(wet);
    engine().reverbRoom.store(room);
}

JNIEXPORT void JNICALL FN(allNotesOff)(JNIEnv*, jobject) {
    engine().push({EvType::AllOff, 0, 0, 0.0f});
}

}  // extern "C"
