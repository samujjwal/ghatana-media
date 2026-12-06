#include <jni.h>
#include <whisper.h>

#include <cstdint>
#include <algorithm>
#include <cctype>
#include <limits>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <vector>

namespace {

struct NativeContext {
    explicit NativeContext(whisper_context *value) : context(value) {}

    whisper_context *context;
    std::mutex inferenceMutex;
};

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

NativeContext *nativeContext(jlong handle) {
    return reinterpret_cast<NativeContext *>(static_cast<intptr_t>(handle));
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
    try {
        UtfChars pathChars(env, path);
        if (pathChars.get() == nullptr) return 0;
        whisper_context *context = whisper_init_from_file_with_params(
                pathChars.get(), whisper_context_default_params());
        if (context == nullptr) return 0;
        NativeContext *holder = new (std::nothrow) NativeContext(context);
        if (holder == nullptr) {
            whisper_free(context);
            throwOutOfMemory(env);
            return 0;
        }
        return static_cast<jlong>(reinterpret_cast<intptr_t>(holder));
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
    NativeContext *holder = nativeContext(handle);
    if (holder == nullptr) return;
    whisper_free(holder->context);
    delete holder;
}

JNIEXPORT jstring JNICALL
Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1full(
        JNIEnv *env, jclass, jlong handle, jfloatArray samples, jstring language) {
    NativeContext *holder = nativeContext(handle);
    if (holder == nullptr) {
        throwIllegalState(env, "Whisper model context is not initialized");
        return nullptr;
    }
    if (samples == nullptr || language == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "samples and language are required");
        return nullptr;
    }
    try {
        const jsize sampleCount = env->GetArrayLength(samples);
        if (sampleCount == 0) return env->NewStringUTF("");
        std::vector<float> pcm(static_cast<size_t>(sampleCount));
        env->GetFloatArrayRegion(samples, 0, sampleCount, pcm.data());
        if (env->ExceptionCheck()) return nullptr;

        UtfChars languageChars(env, language);
        if (languageChars.get() == nullptr) return nullptr;
        const std::string languageCode = whisperLanguage(languageChars.get());

        std::lock_guard<std::mutex> lock(holder->inferenceMutex);
        whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        params.language = languageCode == "auto" ? nullptr : languageCode.c_str();
        params.detect_language = languageCode == "auto";
        params.no_context = true;
        params.print_progress = false;
        params.print_realtime = false;
        params.print_timestamps = false;
        params.no_timestamps = true;
        const int result = whisper_full(holder->context, params, pcm.data(), sampleCount);
        if (result != 0) {
            throwIllegalState(env, "whisper.cpp transcription failed");
            return nullptr;
        }

        std::string transcript;
        const int segmentCount = whisper_full_n_segments(holder->context);
        for (int i = 0; i < segmentCount; ++i) {
            const char *segment = whisper_full_get_segment_text(holder->context, i);
            if (segment != nullptr) transcript.append(segment);
        }
        return toJavaString(env, transcript);
    } catch (const std::bad_alloc &) {
        throwOutOfMemory(env);
        return nullptr;
    } catch (...) {
        throwIllegalState(env, "native Whisper transcription failed");
        return nullptr;
    }
}

} // extern "C"
