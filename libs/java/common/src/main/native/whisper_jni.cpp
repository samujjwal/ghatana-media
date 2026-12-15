#include <jni.h>
#include <whisper.h>

#include <cstdint>
#include <algorithm>
#include <atomic>
#include <cctype>
#include <cstring>
#include <limits>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <unordered_map>
#include <vector>

#ifndef MEDIA_WHISPER_CPP_VERSION
#error "MEDIA_WHISPER_CPP_VERSION must be set by the pinned native build"
#endif

namespace {

struct NativeContext {
    explicit NativeContext(whisper_context *value) : context(value) {}

    ~NativeContext() {
        if (context != nullptr) whisper_free(context);
    }

    NativeContext(const NativeContext &) = delete;
    NativeContext &operator=(const NativeContext &) = delete;

    whisper_context *context;
    std::mutex inferenceMutex;
};

struct CancellationState {
    std::atomic<bool> cancelled{false};
};

enum class NativeHandleKind {
    Context,
    Cancellation
};

// Java handles are opaque, process-local IDs rather than native pointers.
// Lookups retain shared ownership so release cannot destroy a context or
// cancellation token while an already-started JNI call is using it.
class NativeHandleRegistry {
public:
    template <typename T>
    jlong insert(NativeHandleKind kind, std::shared_ptr<T> value) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (nextHandle_ == 0) return 0;

        const jlong handle = nextHandle_;
        entries_.emplace(handle, Entry{kind, std::move(value)});
        nextHandle_ = handle == std::numeric_limits<jlong>::max() ? 0 : handle + 1;
        return handle;
    }

    template <typename T>
    std::shared_ptr<T> acquire(jlong handle, NativeHandleKind kind) {
        if (handle == 0) return {};
        std::lock_guard<std::mutex> lock(mutex_);
        const auto entry = entries_.find(handle);
        if (entry == entries_.end() || entry->second.kind != kind) return {};
        return std::static_pointer_cast<T>(entry->second.value);
    }

    void release(jlong handle, NativeHandleKind kind) {
        std::shared_ptr<void> retired;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            const auto entry = entries_.find(handle);
            if (entry == entries_.end() || entry->second.kind != kind) return;
            retired = std::move(entry->second.value);
            entries_.erase(entry);
        }
        // In-flight calls retain their own reference; dispose outside the
        // registry lock when this was the final reference.
        retired.reset();
    }

private:
    struct Entry {
        NativeHandleKind kind;
        std::shared_ptr<void> value;
    };

    std::mutex mutex_;
    std::unordered_map<jlong, Entry> entries_;
    jlong nextHandle_ = 1;
};

NativeHandleRegistry &nativeHandles() {
    static NativeHandleRegistry registry;
    return registry;
}

class UtfChars {
public:
    UtfChars(JNIEnv *env, jstring value) : env_(env), value_(value), chars_(nullptr) {
        if (value_ != nullptr) chars_ = env_->GetStringUTFChars(value_, nullptr);
    }

    ~UtfChars() {
        if (chars_ != nullptr) env_->ReleaseStringUTFChars(value_, chars_);
    }

    UtfChars(const UtfChars &) = delete;
    UtfChars &operator=(const UtfChars &) = delete;

    const char *get() const { return chars_; }

private:
    JNIEnv *env_;
    jstring value_;
    const char *chars_;
};

void throwJava(JNIEnv *env, const char *className, const char *message) {
    jclass exceptionClass = env->FindClass(className);
    if (exceptionClass == nullptr) return;
    env->ThrowNew(exceptionClass, message);
    env->DeleteLocalRef(exceptionClass);
}

void throwIllegalState(JNIEnv *env, const char *message) {
    throwJava(env, "java/lang/IllegalStateException", message);
}

void throwOutOfMemory(JNIEnv *env) {
    throwJava(env, "java/lang/OutOfMemoryError", "native Whisper allocation failed");
}

bool abortIfCancelled(void *userData) {
    const auto *cancellation = static_cast<const CancellationState *>(userData);
    return cancellation == nullptr || cancellation->cancelled.load(std::memory_order_relaxed);
}

void appendReplacement(std::u16string &out) {
    out.push_back(static_cast<char16_t>(0xfffd));
}

std::u16string utf8ToUtf16(const std::string &input) {
    std::u16string output;
    output.reserve(input.size());
    size_t offset = 0;
    while (offset < input.size()) {
        const auto first = static_cast<unsigned char>(input[offset]);
        uint32_t codePoint = 0;
        size_t length = 0;
        uint32_t minimum = 0;
        if (first < 0x80) {
            codePoint = first;
            length = 1;
        } else if ((first & 0xe0) == 0xc0) {
            codePoint = first & 0x1f;
            length = 2;
            minimum = 0x80;
        } else if ((first & 0xf0) == 0xe0) {
            codePoint = first & 0x0f;
            length = 3;
            minimum = 0x800;
        } else if ((first & 0xf8) == 0xf0) {
            codePoint = first & 0x07;
            length = 4;
            minimum = 0x10000;
        } else {
            appendReplacement(output);
            ++offset;
            continue;
        }

        bool valid = offset + length <= input.size();
        for (size_t i = 1; valid && i < length; ++i) {
            const auto continuation = static_cast<unsigned char>(input[offset + i]);
            valid = (continuation & 0xc0) == 0x80;
            if (valid) codePoint = (codePoint << 6) | (continuation & 0x3f);
        }
        valid = valid && codePoint >= minimum && codePoint <= 0x10ffff
                && !(codePoint >= 0xd800 && codePoint <= 0xdfff);
        if (!valid) {
            appendReplacement(output);
            ++offset;
            continue;
        }

        if (codePoint <= 0xffff) {
            output.push_back(static_cast<char16_t>(codePoint));
        } else {
            codePoint -= 0x10000;
            output.push_back(static_cast<char16_t>(0xd800 + (codePoint >> 10)));
            output.push_back(static_cast<char16_t>(0xdc00 + (codePoint & 0x3ff)));
        }
        offset += length;
    }
    return output;
}

jstring toJavaString(JNIEnv *env, const std::string &utf8) {
    const std::u16string utf16 = utf8ToUtf16(utf8);
    if (utf16.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        throwJava(env, "java/lang/IllegalStateException", "native transcription exceeds Java string limits");
        return nullptr;
    }
    return env->NewString(reinterpret_cast<const jchar *>(utf16.data()), static_cast<jsize>(utf16.size()));
}

jobject newResult(JNIEnv *env, const std::string &text, const std::string &language,
                  const std::vector<std::string> &tokenTexts,
                  const std::vector<jlong> &tokenStarts,
                  const std::vector<jlong> &tokenEnds,
                  const std::vector<jfloat> &tokenConfidences) {
    jclass resultClass = env->FindClass(
            "com/ghatana/media/stt/engine/native_whisper/WhisperNativeResult");
    if (resultClass == nullptr) return nullptr;
    jmethodID constructor = env->GetMethodID(resultClass, "<init>",
            "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;[J[J[F)V");
    if (constructor == nullptr) {
        env->DeleteLocalRef(resultClass);
        return nullptr;
    }

    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr) {
        env->DeleteLocalRef(resultClass);
        return nullptr;
    }
    if (tokenTexts.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        env->DeleteLocalRef(stringClass);
        env->DeleteLocalRef(resultClass);
        throwJava(env, "java/lang/IllegalStateException", "native token count exceeds Java array limits");
        return nullptr;
    }

    jstring javaText = toJavaString(env, text);
    jstring javaLanguage = toJavaString(env, language);
    const jsize tokenCount = static_cast<jsize>(tokenTexts.size());
    jobjectArray javaTokens = env->NewObjectArray(tokenCount, stringClass, nullptr);
    jlongArray javaStarts = env->NewLongArray(tokenCount);
    jlongArray javaEnds = env->NewLongArray(tokenCount);
    jfloatArray javaConfidences = env->NewFloatArray(tokenCount);
    if (javaText == nullptr || javaLanguage == nullptr || javaTokens == nullptr
            || javaStarts == nullptr || javaEnds == nullptr || javaConfidences == nullptr) {
        if (javaText != nullptr) env->DeleteLocalRef(javaText);
        if (javaLanguage != nullptr) env->DeleteLocalRef(javaLanguage);
        if (javaTokens != nullptr) env->DeleteLocalRef(javaTokens);
        if (javaStarts != nullptr) env->DeleteLocalRef(javaStarts);
        if (javaEnds != nullptr) env->DeleteLocalRef(javaEnds);
        if (javaConfidences != nullptr) env->DeleteLocalRef(javaConfidences);
        env->DeleteLocalRef(stringClass);
        env->DeleteLocalRef(resultClass);
        return nullptr;
    }

    for (jsize index = 0; index < tokenCount; ++index) {
        jstring token = toJavaString(env, tokenTexts[static_cast<size_t>(index)]);
        if (token == nullptr) {
            env->DeleteLocalRef(javaText);
            env->DeleteLocalRef(javaLanguage);
            env->DeleteLocalRef(javaTokens);
            env->DeleteLocalRef(javaStarts);
            env->DeleteLocalRef(javaEnds);
            env->DeleteLocalRef(javaConfidences);
            env->DeleteLocalRef(stringClass);
            env->DeleteLocalRef(resultClass);
            return nullptr;
        }
        env->SetObjectArrayElement(javaTokens, index, token);
        env->DeleteLocalRef(token);
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(javaText);
            env->DeleteLocalRef(javaLanguage);
            env->DeleteLocalRef(javaTokens);
            env->DeleteLocalRef(javaStarts);
            env->DeleteLocalRef(javaEnds);
            env->DeleteLocalRef(javaConfidences);
            env->DeleteLocalRef(stringClass);
            env->DeleteLocalRef(resultClass);
            return nullptr;
        }
    }
    if (tokenCount > 0) {
        env->SetLongArrayRegion(javaStarts, 0, tokenCount, tokenStarts.data());
        env->SetLongArrayRegion(javaEnds, 0, tokenCount, tokenEnds.data());
        env->SetFloatArrayRegion(javaConfidences, 0, tokenCount, tokenConfidences.data());
    }
    if (env->ExceptionCheck()) {
        env->DeleteLocalRef(javaText);
        env->DeleteLocalRef(javaLanguage);
        env->DeleteLocalRef(javaTokens);
        env->DeleteLocalRef(javaStarts);
        env->DeleteLocalRef(javaEnds);
        env->DeleteLocalRef(javaConfidences);
        env->DeleteLocalRef(stringClass);
        env->DeleteLocalRef(resultClass);
        return nullptr;
    }

    jobject result = env->NewObject(resultClass, constructor, javaText, javaLanguage,
            javaTokens, javaStarts, javaEnds, javaConfidences);
    env->DeleteLocalRef(javaText);
    env->DeleteLocalRef(javaLanguage);
    env->DeleteLocalRef(javaTokens);
    env->DeleteLocalRef(javaStarts);
    env->DeleteLocalRef(javaEnds);
    env->DeleteLocalRef(javaConfidences);
    env->DeleteLocalRef(stringClass);
    env->DeleteLocalRef(resultClass);
    return result;
}

std::string whisperLanguage(const std::string &bcp47) {
    if (bcp47.empty() || bcp47 == "und" || bcp47 == "auto") return "auto";
    const size_t separator = bcp47.find_first_of("-_");
    std::string language = bcp47.substr(0, separator);
    std::transform(language.begin(), language.end(), language.begin(), [](unsigned char value) {
        return static_cast<char>(std::tolower(value));
    });
    return language.empty() ? "auto" : language;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1init_1from_1file(
        JNIEnv *env, jclass, jstring path) {
    if (path == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "model path is required");
        return 0;
    }
    const char *runtimeVersion = whisper_version();
    if (runtimeVersion == nullptr || std::strcmp(runtimeVersion, MEDIA_WHISPER_CPP_VERSION) != 0) {
        throwIllegalState(env, "loaded whisper.cpp version does not match the JNI build pin");
        return 0;
    }
    try {
        UtfChars pathChars(env, path);
        if (pathChars.get() == nullptr) return 0;
        whisper_context *context = whisper_init_from_file_with_params(
                pathChars.get(), whisper_context_default_params());
        if (context == nullptr) return 0;
        std::unique_ptr<whisper_context, void (*)(whisper_context *)> contextOwner(context, whisper_free);
        auto holder = std::make_shared<NativeContext>(context);
        contextOwner.release();
        const jlong handle = nativeHandles().insert(NativeHandleKind::Context, std::move(holder));
        if (handle == 0) {
            throwIllegalState(env, "native Whisper handle space is exhausted");
            return 0;
        }
        return handle;
    } catch (const std::bad_alloc &) {
        throwOutOfMemory(env);
        return 0;
    } catch (...) {
        throwIllegalState(env, "native Whisper model initialization failed");
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1free(
        JNIEnv *, jclass, jlong handle) {
    nativeHandles().release(handle, NativeHandleKind::Context);
}

JNIEXPORT jlong JNICALL
Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1new_1cancellation(
        JNIEnv *env, jclass) {
    try {
        auto state = std::make_shared<CancellationState>();
        const jlong handle = nativeHandles().insert(NativeHandleKind::Cancellation, std::move(state));
        if (handle != 0) return handle;
        throwIllegalState(env, "native Whisper handle space is exhausted");
        return 0;
    } catch (const std::bad_alloc &) {
        throwOutOfMemory(env);
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1cancel(
        JNIEnv *env, jclass, jlong handle) {
    const auto state = nativeHandles().acquire<CancellationState>(handle, NativeHandleKind::Cancellation);
    if (!state) {
        throwJava(env, "java/lang/IllegalArgumentException", "native cancellation handle is required");
        return;
    }
    state->cancelled.store(true, std::memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1free_1cancellation(
        JNIEnv *, jclass, jlong handle) {
    nativeHandles().release(handle, NativeHandleKind::Cancellation);
}

JNIEXPORT jobject JNICALL
Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1full(
        JNIEnv *env, jclass, jlong handle, jfloatArray samples, jstring language,
        jlong cancellationHandle, jboolean tokenTimestamps) {
    const auto holder = nativeHandles().acquire<NativeContext>(handle, NativeHandleKind::Context);
    if (!holder) {
        throwIllegalState(env, "Whisper model context is not initialized");
        return nullptr;
    }
    const auto cancellation = nativeHandles().acquire<CancellationState>(
            cancellationHandle, NativeHandleKind::Cancellation);
    if (samples == nullptr || language == nullptr || !cancellation) {
        throwJava(env, "java/lang/IllegalArgumentException", "samples, language, and cancellation are required");
        return nullptr;
    }
    try {
        const jsize sampleCount = env->GetArrayLength(samples);
        if (sampleCount <= 0 || sampleCount > 30 * 16000) {
            throwJava(env, "java/lang/IllegalArgumentException", "Whisper input must contain 1 to 480000 samples");
            return nullptr;
        }
        std::vector<float> pcm(static_cast<size_t>(sampleCount));
        env->GetFloatArrayRegion(samples, 0, sampleCount, pcm.data());
        if (env->ExceptionCheck()) return nullptr;

        UtfChars languageChars(env, language);
        if (languageChars.get() == nullptr) return nullptr;
        const std::string languageCode = whisperLanguage(languageChars.get());

        std::lock_guard<std::mutex> lock(holder->inferenceMutex);
        whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        params.language = languageCode == "auto" ? nullptr : languageCode.c_str();
        // A null language selects automatic language identification. The
        // detect_language flag runs detection-only and skips transcription.
        params.detect_language = false;
        params.no_context = true;
        params.print_progress = false;
        params.print_realtime = false;
        params.print_timestamps = false;
        params.no_timestamps = tokenTimestamps == JNI_FALSE;
        params.token_timestamps = tokenTimestamps == JNI_TRUE;
        params.abort_callback = abortIfCancelled;
        params.abort_callback_user_data = cancellation.get();
        const int result = whisper_full(holder->context, params, pcm.data(), sampleCount);
        if (result != 0) {
            throwIllegalState(env, "whisper.cpp transcription failed");
            return nullptr;
        }

        std::string transcript;
        std::vector<std::string> tokenTexts;
        std::vector<jlong> tokenStarts;
        std::vector<jlong> tokenEnds;
        std::vector<jfloat> tokenConfidences;
        const int segmentCount = whisper_full_n_segments(holder->context);
        for (int i = 0; i < segmentCount; ++i) {
            const char *segment = whisper_full_get_segment_text(holder->context, i);
            if (segment != nullptr) transcript.append(segment);
            if (tokenTimestamps == JNI_TRUE) {
                const int tokenCount = whisper_full_n_tokens(holder->context, i);
                for (int tokenIndex = 0; tokenIndex < tokenCount; ++tokenIndex) {
                    // whisper.cpp renders control tokens as e.g. [_TT_123]. They have
                    // no transcript span. The multilingual vocabulary puts all
                    // control IDs, including time markers, at or above EOT.
                    const auto id = whisper_full_get_token_id(holder->context, i, tokenIndex);
                    if (id >= whisper_token_eot(holder->context)) continue;
                    const char *token = whisper_full_get_token_text(holder->context, i, tokenIndex);
                    if (token == nullptr) continue;
                    std::string tokenText(token);
                    if (tokenText.size() >= 4 && tokenText.rfind("<|", 0) == 0
                            && tokenText.compare(tokenText.size() - 2, 2, "|>") == 0) continue;
                    tokenTexts.push_back(std::move(tokenText));
                    tokenStarts.push_back(static_cast<jlong>(whisper_full_get_token_t0(
                            holder->context, i, tokenIndex)));
                    tokenEnds.push_back(static_cast<jlong>(whisper_full_get_token_t1(
                            holder->context, i, tokenIndex)));
                    tokenConfidences.push_back(static_cast<jfloat>(whisper_full_get_token_p(
                            holder->context, i, tokenIndex)));
                }
            }
        }
        std::string detectedLanguage = "und";
        const char *languageName = whisper_lang_str(whisper_full_lang_id(holder->context));
        if (languageName != nullptr) detectedLanguage = languageName;
        return newResult(env, transcript, detectedLanguage, tokenTexts,
                tokenStarts, tokenEnds, tokenConfidences);
    } catch (const std::bad_alloc &) {
        throwOutOfMemory(env);
        return nullptr;
    } catch (...) {
        throwIllegalState(env, "native Whisper transcription failed");
        return nullptr;
    }
}

} // extern "C"
