#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>
#include "whisper.h"

#define LOG_TAG "WhisperJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct ProgressState {
    JavaVM*   vm      = nullptr;
    jobject   jcb     = nullptr;  // global ref to ProgressCallback
    jmethodID onProg  = nullptr;
};

struct WordEntry {
    std::string text;
    int64_t startMs = 0;
    int64_t endMs   = 0;
};

std::atomic_bool g_cancel{false};

void progress_cb(struct whisper_context*, struct whisper_state*, int progress, void* user_data) {
    auto* s = static_cast<ProgressState*>(user_data);
    if (!s || !s->vm || !s->jcb) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (s->vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (s->vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    env->CallVoidMethod(s->jcb, s->onProg, progress);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) s->vm->DetachCurrentThread();
}

bool cancel_cb(void*) {
    return g_cancel.load();
}

bool decode_utf8_at(const uint8_t* data, size_t len, size_t& idx, uint32_t& outCp, bool& outIncomplete) {
    outIncomplete = false;
    if (idx >= len) return false;
    uint8_t b0 = data[idx];
    if (b0 < 0x80) {
        outCp = b0;
        idx += 1;
        return true;
    }
    size_t seqLen = 0;
    uint32_t cp = 0;
    uint32_t minCp = 0;
    if ((b0 & 0xE0) == 0xC0) {
        seqLen = 2;
        cp = b0 & 0x1F;
        minCp = 0x80;
    } else if ((b0 & 0xF0) == 0xE0) {
        seqLen = 3;
        cp = b0 & 0x0F;
        minCp = 0x800;
    } else if ((b0 & 0xF8) == 0xF0) {
        seqLen = 4;
        cp = b0 & 0x07;
        minCp = 0x10000;
    } else {
        idx += 1;
        return false;
    }
    if (idx + seqLen > len) {
        for (size_t k = idx + 1; k < len; ++k) {
            if ((data[k] & 0xC0) != 0x80) {
                idx += 1;
                return false;
            }
        }
        outIncomplete = true;
        return false;
    }
    for (size_t k = 1; k < seqLen; ++k) {
        uint8_t bx = data[idx + k];
        if ((bx & 0xC0) != 0x80) {
            idx += 1;
            return false;
        }
        cp = (cp << 6) | (bx & 0x3F);
    }
    if (cp < minCp || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
        idx += 1;
        return false;
    }
    outCp = cp;
    idx += seqLen;
    return true;
}

bool is_complete_utf8(const std::string& s) {
    const auto* data = reinterpret_cast<const uint8_t*>(s.data());
    const size_t len = s.size();
    size_t idx = 0;
    while (idx < len) {
        uint32_t cp = 0;
        bool incomplete = false;
        if (!decode_utf8_at(data, len, idx, cp, incomplete)) {
            if (incomplete) return false;
        }
    }
    return true;
}

bool is_cjk_word_char(uint32_t cp) {
    // Hiragana (excluding iteration marks), Katakana (excluding middle dot & prolonged sound mark),
    // and CJK Unified Ideographs / Ext A / Compatibility Ideographs.
    return (cp >= 0x3041 && cp <= 0x3096) ||
           (cp >= 0x30A1 && cp <= 0x30FA) ||
           (cp >= 0x3400 && cp <= 0x4DBF) ||
           (cp >= 0x4E00 && cp <= 0x9FFF) ||
           (cp >= 0xF900 && cp <= 0xFAFF);
}

uint32_t first_codepoint(const char* str) {
    if (!str || !str[0]) return 0;
    const auto* data = reinterpret_cast<const uint8_t*>(str);
    size_t len = std::strlen(str);
    size_t idx = 0;
    uint32_t cp = 0;
    bool incomplete = false;
    if (decode_utf8_at(data, len, idx, cp, incomplete)) return cp;
    return 0;
}

uint32_t last_codepoint(const std::string& s) {
    const auto* data = reinterpret_cast<const uint8_t*>(s.data());
    const size_t len = s.size();
    size_t idx = 0;
    uint32_t lastCp = 0;
    while (idx < len) {
        uint32_t cp = 0;
        bool incomplete = false;
        if (decode_utf8_at(data, len, idx, cp, incomplete)) {
            lastCp = cp;
        } else if (incomplete) {
            break;
        }
    }
    return lastCp;
}

jstring new_jstring_utf8(JNIEnv* env, const std::string& s) {
    const auto* data = reinterpret_cast<const uint8_t*>(s.data());
    const size_t len = s.size();
    std::vector<jchar> utf16;
    utf16.reserve(len);
    size_t idx = 0;
    while (idx < len) {
        uint32_t cp = 0;
        bool incomplete = false;
        if (decode_utf8_at(data, len, idx, cp, incomplete)) {
            if (cp <= 0xFFFF) {
                utf16.push_back(static_cast<jchar>(cp));
            } else {
                uint32_t adj = cp - 0x10000;
                utf16.push_back(static_cast<jchar>(0xD800 | (adj >> 10)));
                utf16.push_back(static_cast<jchar>(0xDC00 | (adj & 0x3FF)));
            }
        } else {
            if (incomplete) break;
            utf16.push_back(0xFFFD);
        }
    }
    return env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
}

std::string trim_ascii_whitespace(const std::string& s) {
    size_t start = 0;
    while (start < s.size() && (s[start] == ' ' || s[start] == '\t' || s[start] == '\r' || s[start] == '\n')) {
        ++start;
    }
    size_t end = s.size();
    while (end > start && (s[end - 1] == ' ' || s[end - 1] == '\t' || s[end - 1] == '\r' || s[end - 1] == '\n')) {
        --end;
    }
    return s.substr(start, end - start);
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_subtitlecreator_jni_WhisperLib_nativeInitContext(
        JNIEnv* env, jobject /*thiz*/, jstring modelPath) {
    const char* path = env->GetStringUTFChars(modelPath, nullptr);
    LOGI("Loading model: %s", path);

    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    // Enable FlashAttention on CPU for lower memory traffic & faster attention.
    // DTW is disabled because whisper_full_get_segment_t0/t1 and token_t0/t1 do not
    // consume t_dtw, and enabling DTW would force flash_attn = false for unused compute.
    cparams.flash_attn = true;
    cparams.dtw_token_timestamps = false;

    whisper_context* ctx = whisper_init_from_file_with_params(path, cparams);
    env->ReleaseStringUTFChars(modelPath, path);

    if (!ctx) {
        LOGE("whisper_init_from_file_with_params failed");
        return 0;
    }
    LOGI("Model loaded ok (multilingual=%d, vocab=%d, n_audio_ctx=%d)",
         whisper_is_multilingual(ctx), whisper_n_vocab(ctx), whisper_n_audio_ctx(ctx));
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_com_subtitlecreator_jni_WhisperLib_nativeFreeContext(
        JNIEnv*, jobject, jlong ctxPtr) {
    auto* ctx = reinterpret_cast<whisper_context*>(ctxPtr);
    if (ctx) whisper_free(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_com_subtitlecreator_jni_WhisperLib_nativeCancel(JNIEnv*, jobject) {
    g_cancel.store(true);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_subtitlecreator_jni_WhisperLib_nativeGetDetectedLanguage(
        JNIEnv* env, jobject, jlong ctxPtr) {
    auto* ctx = reinterpret_cast<whisper_context*>(ctxPtr);
    if (!ctx) return nullptr;
    int langId = whisper_full_lang_id(ctx);
    const char* lang = whisper_lang_str(langId);
    if (!lang) return nullptr;
    return env->NewStringUTF(lang);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_subtitlecreator_jni_WhisperLib_nativeTranscribe(
        JNIEnv* env, jobject /*thiz*/,
        jlong ctxPtr,
        jfloatArray pcm,
        jstring language,
        jint nThreads,
        jboolean translate,
        jstring vadModelPath,
        jobject progressCb) {

    auto* ctx = reinterpret_cast<whisper_context*>(ctxPtr);
    if (!ctx) {
        LOGE("nativeTranscribe: null ctx");
        return nullptr;
    }

    g_cancel.store(false);

    jsize nSamples = env->GetArrayLength(pcm);
    jfloat* samples = env->GetFloatArrayElements(pcm, nullptr);

    const char* lang = env->GetStringUTFChars(language, nullptr);
    const char* vadPath = vadModelPath ? env->GetStringUTFChars(vadModelPath, nullptr) : nullptr;

    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.language          = lang;
    p.translate         = translate;
    p.n_threads         = nThreads > 0 ? nThreads : 4;
    p.print_realtime    = false;
    p.print_progress    = false;
    p.print_timestamps  = false;
    p.print_special     = false;
    p.no_context        = true;
    p.single_segment    = false;
    p.suppress_blank    = true;

    // === Native Voice Activity Detection (VAD) tuned for short drama (dialogue + BGM) ===
    if (vadPath && std::strlen(vadPath) > 0) {
        p.vad = true;
        p.vad_model_path = vadPath;
        p.vad_params = whisper_vad_default_params();
        p.vad_params.threshold = 0.50f;
        p.vad_params.min_speech_duration_ms = 200;
        p.vad_params.min_silence_duration_ms = 350;
        p.vad_params.max_speech_duration_s = 28.0f;
        p.vad_params.speech_pad_ms = 120;
        p.vad_params.samples_overlap = 0.05f;
        LOGI("nativeTranscribe: Native whisper.cpp VAD enabled with %s", vadPath);
    } else {
        p.vad = false;
    }

    // === Speed optimizations for mobile CPU inference ===
    p.greedy.best_of        = 1;
    p.temperature_inc       = 0.0f;
    p.beam_search.beam_size = 1;

    // Dynamically shrink encoder audio_ctx only on genuinely short clips (<= 16s),
    // using multiples of 256 so n_ctx_pad == n_ctx in FlashAttention with >4s margin.
    const float durationSec = static_cast<float>(nSamples) / 16000.0f;
    int targetAudioCtx = 0;
    if (durationSec > 0.0f && durationSec <= 11.0f) {
        targetAudioCtx = 768;   // 15.36s window
    } else if (durationSec <= 16.0f) {
        targetAudioCtx = 1024;  // 20.48s window
    }
    const int modelMaxAudioCtx = whisper_n_audio_ctx(ctx);
    p.audio_ctx = (targetAudioCtx > 0 && targetAudioCtx <= modelMaxAudioCtx) ? targetAudioCtx : 0;

    // === Word-level timing via token_timestamps without whisper_wrap_segment distortion ===
    // Decoding with max_len = 0 preserves full natural segments & punctuation and keeps
    // each token's energy-snapped t0/t1 intact (plus handles CJK languages without spaces).
    p.token_timestamps  = true;
    p.split_on_word     = false;
    p.max_len           = 0;
    p.thold_pt          = 0.01f;

    // progress & cancel hooks
    ProgressState pstate;
    pstate.jcb = nullptr;
    if (progressCb) {
        env->GetJavaVM(&pstate.vm);
        pstate.jcb = env->NewGlobalRef(progressCb);
        jclass cbCls = env->GetObjectClass(progressCb);
        pstate.onProg = env->GetMethodID(cbCls, "onProgress", "(I)V");
        env->DeleteLocalRef(cbCls);
        p.progress_callback = progress_cb;
        p.progress_callback_user_data = &pstate;
    }
    p.abort_callback = cancel_cb;
    p.abort_callback_user_data = nullptr;

    LOGI("transcribe: samples=%d (%.1fs) threads=%d lang=%s vad=%d audio_ctx=%d",
         nSamples, durationSec, p.n_threads, lang, p.vad, p.audio_ctx);
    int rc = whisper_full(ctx, p, samples, nSamples);

    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
    env->ReleaseStringUTFChars(language, lang);
    if (vadModelPath && vadPath) {
        env->ReleaseStringUTFChars(vadModelPath, vadPath);
    }

    if (pstate.jcb) env->DeleteGlobalRef(pstate.jcb);

    if (rc != 0) {
        LOGE("whisper_full failed rc=%d", rc);
        return nullptr;
    }

    const int nSeg = whisper_full_n_segments(ctx);
    const whisper_token eot = whisper_token_eot(ctx);

    std::vector<WordEntry> words;
    words.reserve(static_cast<size_t>(nSeg) * 8);

    for (int i = 0; i < nSeg; ++i) {
        int64_t segT0 = whisper_full_get_segment_t0(ctx, i) * 10;
        int64_t segT1 = whisper_full_get_segment_t1(ctx, i) * 10;
        if (segT0 < 0) segT0 = 0;
        if (segT1 <= segT0) segT1 = segT0 + 150;

        const int nTok = whisper_full_n_tokens(ctx, i);
        if (nTok <= 0) {
            const char* segTxt = whisper_full_get_segment_text(ctx, i);
            if (segTxt) {
                std::string cleaned = trim_ascii_whitespace(segTxt);
                if (!cleaned.empty()) {
                    words.push_back({std::move(cleaned), segT0, segT1});
                }
            }
            continue;
        }

        WordEntry pending;
        bool hasPending = false;

        auto flushPending = [&]() {
            if (!hasPending) return;
            std::string cleaned = trim_ascii_whitespace(pending.text);
            if (!cleaned.empty()) {
                int64_t t0 = std::max<int64_t>(0, pending.startMs);
                int64_t t1 = pending.endMs > t0 ? pending.endMs : t0 + 120;
                words.push_back({std::move(cleaned), t0, t1});
            }
            pending = WordEntry{};
            hasPending = false;
        };

        for (int j = 0; j < nTok; ++j) {
            const whisper_token tid = whisper_full_get_token_id(ctx, i, j);
            if (tid >= eot) continue;

            const char* rawTxt = whisper_full_get_token_text(ctx, i, j);
            if (!rawTxt || rawTxt[0] == '\0') continue;

            int64_t tokT0 = whisper_full_get_token_t0(ctx, i, j) * 10;
            int64_t tokT1 = whisper_full_get_token_t1(ctx, i, j) * 10;
            if (tokT0 < 0) tokT0 = segT0;
            if (tokT1 <= tokT0) tokT1 = std::min(segT1, tokT0 + 150);
            if (tokT1 <= tokT0) tokT1 = tokT0 + 100;

            if (hasPending && !is_complete_utf8(pending.text)) {
                pending.text += rawTxt;
                pending.endMs = std::max(pending.endMs, tokT1);
                continue;
            }

            const bool startsWithSpace = (rawTxt[0] == ' ' || rawTxt[0] == '\t');
            std::string trimmedTok = trim_ascii_whitespace(rawTxt);
            if (trimmedTok.empty()) {
                continue;
            }

            if (startsWithSpace) {
                flushPending();
                pending.text = std::move(trimmedTok);
                pending.startMs = tokT0;
                pending.endMs = tokT1;
                hasPending = true;
            } else if (!hasPending) {
                pending.text = std::move(trimmedTok);
                pending.startMs = tokT0;
                pending.endMs = tokT1;
                hasPending = true;
            } else {
                const uint32_t nextCp = first_codepoint(trimmedTok.c_str());
                const uint32_t prevCp = last_codepoint(pending.text);
                if (is_cjk_word_char(nextCp) && is_cjk_word_char(prevCp)) {
                    flushPending();
                    pending.text = std::move(trimmedTok);
                    pending.startMs = tokT0;
                    pending.endMs = tokT1;
                    hasPending = true;
                } else {
                    // Subword continuation or punctuation without leading space -> glue directly
                    pending.text += trimmedTok;
                    pending.endMs = std::max(pending.endMs, tokT1);
                }
            }
        }
        flushPending();
    }

    LOGI("got %d segments -> %zu word-level units", nSeg, words.size());

    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(words.size() * 3), strCls, nullptr);

    for (size_t i = 0; i < words.size(); ++i) {
        const auto& w = words[i];
        jstring jTxt = new_jstring_utf8(env, w.text);
        jstring jT0  = env->NewStringUTF(std::to_string(w.startMs).c_str());
        jstring jT1  = env->NewStringUTF(std::to_string(w.endMs).c_str());

        const jsize base = static_cast<jsize>(i * 3);
        env->SetObjectArrayElement(arr, base + 0, jTxt);
        env->SetObjectArrayElement(arr, base + 1, jT0);
        env->SetObjectArrayElement(arr, base + 2, jT1);

        env->DeleteLocalRef(jTxt);
        env->DeleteLocalRef(jT0);
        env->DeleteLocalRef(jT1);
    }
    env->DeleteLocalRef(strCls);

    return arr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_subtitlecreator_jni_WhisperLib_nativeSystemInfo(JNIEnv* env, jobject) {
    return env->NewStringUTF(whisper_print_system_info());
}
