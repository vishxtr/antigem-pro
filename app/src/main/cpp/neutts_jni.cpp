#include <jni.h>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>
#include <algorithm>
#include <cmath>
#include "neutts.h"

namespace {

struct NeuTtsHandle {
    neutts_model * model = nullptr;
    neutts_voice * voice = nullptr;
    std::string voice_key;
};

static std::string jstr_to_std(JNIEnv * env, jstring s) {
    if (!s) return "";
    const char * utf = env->GetStringUTFChars(s, nullptr);
    if (!utf) return "";
    std::string out(utf);
    env->ReleaseStringUTFChars(s, utf);
    return out;
}

static void write_le16(std::vector<uint8_t> & buf, uint16_t v) {
    buf.push_back(static_cast<uint8_t>(v & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
}

static void write_le32(std::vector<uint8_t> & buf, uint32_t v) {
    buf.push_back(static_cast<uint8_t>(v & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
}

static std::vector<uint8_t> encode_wav_16bit(const float * samples, size_t n_samples, uint32_t sample_rate) {
    const uint32_t data_bytes = static_cast<uint32_t>(n_samples * 2);
    const uint32_t riff_size = 36 + data_bytes;
    std::vector<uint8_t> wav;
    wav.reserve(44 + data_bytes);

    wav.insert(wav.end(), {'R', 'I', 'F', 'F'});
    write_le32(wav, riff_size);
    wav.insert(wav.end(), {'W', 'A', 'V', 'E'});
    wav.insert(wav.end(), {'f', 'm', 't', ' '});
    write_le32(wav, 16);                  // PCM fmt chunk size
    write_le16(wav, 1);                   // PCM format
    write_le16(wav, 1);                   // Mono
    write_le32(wav, sample_rate);         // 24000 Hz
    write_le32(wav, sample_rate * 2);     // Byte rate
    write_le16(wav, 2);                   // Block align
    write_le16(wav, 16);                  // Bits per sample
    wav.insert(wav.end(), {'d', 'a', 't', 'a'});
    write_le32(wav, data_bytes);

    for (size_t i = 0; i < n_samples; ++i) {
        float s = samples[i];
        if (!std::isfinite(s)) s = 0.0f;
        s = std::max(-1.0f, std::min(1.0f, s));
        int16_t pcm = static_cast<int16_t>(std::lrintf(s * 32767.0f));
        write_le16(wav, static_cast<uint16_t>(pcm));
    }
    return wav;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_ai_antigem_data_audio_speech_NeuTtsJni_nativeOpen(
        JNIEnv * env,
        jobject /* thiz */,
        jstring backbone_path,
        jstring decoder_path,
        jstring data_dir,
        jint n_threads) {
    const std::string bb = jstr_to_std(env, backbone_path);
    const std::string dec = jstr_to_std(env, decoder_path);
    const std::string data = jstr_to_std(env, data_dir);

    neutts_options opts = neutts_options_default();
    opts.n_threads = n_threads > 0 ? static_cast<int>(n_threads) : 0;
    opts.data_dir = data.empty() ? nullptr : data.c_str();
    opts.neural_engine = NEUTTS_NEURAL_ENGINE_OFF;
    opts.telemetry = 0;

    neutts_model * model = nullptr;
    if (neutts_model_open(bb.c_str(), dec.c_str(), &opts, &model) != NEUTTS_OK || !model) {
        return 0L;
    }
    auto * handle = new NeuTtsHandle();
    handle->model = model;
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT void JNICALL
Java_ai_antigem_data_audio_speech_NeuTtsJni_nativeClose(
        JNIEnv * /* env */,
        jobject /* thiz */,
        jlong raw_handle) {
    auto * handle = reinterpret_cast<NeuTtsHandle *>(raw_handle);
    if (!handle) return;
    if (handle->voice) {
        neutts_voice_close(handle->voice);
        handle->voice = nullptr;
    }
    if (handle->model) {
        neutts_model_close(handle->model);
        handle->model = nullptr;
    }
    delete handle;
}

JNIEXPORT jbyteArray JNICALL
Java_ai_antigem_data_audio_speech_NeuTtsJni_nativeSynthesizeWav(
        JNIEnv * env,
        jobject /* thiz */,
        jlong raw_handle,
        jstring voice_path,
        jstring voice_text,
        jstring voice_lang,
        jstring text,
        jstring lang,
        jlong seed) {
    auto * handle = reinterpret_cast<NeuTtsHandle *>(raw_handle);
    if (!handle || !handle->model) return nullptr;

    const std::string vp = jstr_to_std(env, voice_path);
    const std::string vt = jstr_to_std(env, voice_text);
    const std::string vl = jstr_to_std(env, voice_lang);
    const std::string txt = jstr_to_std(env, text);
    const std::string lg = jstr_to_std(env, lang);

    const std::string key = vp + "\n" + vt + "\n" + vl;
    if (!handle->voice || handle->voice_key != key) {
        if (handle->voice) {
            neutts_voice_close(handle->voice);
            handle->voice = nullptr;
            handle->voice_key.clear();
        }
        neutts_voice * v = nullptr;
        if (neutts_voice_open(handle->model, vp.c_str(), vt.c_str(), vl.c_str(), &v) != NEUTTS_OK || !v) {
            return nullptr;
        }
        handle->voice = v;
        handle->voice_key = key;
    }

    neutts_audio * audio = nullptr;
    if (neutts_synthesize(handle->model, handle->voice, txt.c_str(), lg.c_str(),
                          static_cast<uint64_t>(seed), &audio) != NEUTTS_OK || !audio) {
        return nullptr;
    }
    size_t n_samples = 0;
    const float * pcm = neutts_audio_samples(audio, &n_samples);
    if (!pcm || n_samples == 0) {
        neutts_audio_free(audio);
        return nullptr;
    }

    const std::vector<uint8_t> wav = encode_wav_16bit(pcm, n_samples, NEUTTS_SAMPLE_RATE);
    neutts_audio_free(audio);

    jbyteArray out = env->NewByteArray(static_cast<jsize>(wav.size()));
    if (!out) return nullptr;
    env->SetByteArrayRegion(out, 0, static_cast<jsize>(wav.size()),
                            reinterpret_cast<const jbyte *>(wav.data()));
    return out;
}

JNIEXPORT jstring JNICALL
Java_ai_antigem_data_audio_speech_NeuTtsJni_nativeVersion(JNIEnv * env, jobject /* thiz */) {
    const char * v = neutts_version();
    return env->NewStringUTF(v ? v : "");
}

JNIEXPORT jstring JNICALL
Java_ai_antigem_data_audio_speech_NeuTtsJni_nativeLastError(JNIEnv * env, jobject /* thiz */) {
    const char * e = neutts_last_error();
    return env->NewStringUTF(e ? e : "");
}

} // extern "C"
