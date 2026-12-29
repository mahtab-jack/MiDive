#include <jni.h>
#include <android/log.h>
#include <string>
#include <cstring>
#include "whisper.h"

#define TAG "MiDiveWhisper"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_midive_agent_voice_WhisperLocalClient_nativeInitContext(
        JNIEnv *env,
        jobject /* thiz */,
        jstring modelPathStr) {
    if (modelPathStr == nullptr) return 0;
    const char *modelPath = env->GetStringUTFChars(modelPathStr, nullptr);
    if (modelPath == nullptr) return 0;

    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    whisper_context *ctx = whisper_init_from_file_with_params(modelPath, cparams);
    env->ReleaseStringUTFChars(modelPathStr, modelPath);

    if (ctx == nullptr) {
        LOGE("Failed to initialize whisper context");
        return 0;
    }
    LOGI("whisper.cpp context initialized");
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_com_midive_agent_voice_WhisperLocalClient_nativeFreeContext(
        JNIEnv * /* env */,
        jobject /* thiz */,
        jlong ctxPtr) {
    if (ctxPtr == 0) return;
    auto *ctx = reinterpret_cast<whisper_context *>(ctxPtr);
    whisper_free(ctx);
    LOGI("whisper.cpp context freed");
}

JNIEXPORT jstring JNICALL
Java_com_midive_agent_voice_WhisperLocalClient_nativeTranscribe(
        JNIEnv *env,
        jobject /* thiz */,
        jlong ctxPtr,
        jfloatArray audioSamples,
        jstring languageStr,
        jstring initialPromptStr,
        jint numThreads) {
    if (ctxPtr == 0 || audioSamples == nullptr) {
        return env->NewStringUTF("");
    }

    auto *ctx = reinterpret_cast<whisper_context *>(ctxPtr);
    jsize nSamples = env->GetArrayLength(audioSamples);
    if (nSamples <= 0) {
        return env->NewStringUTF("");
    }

    jfloat *samples = env->GetFloatArrayElements(audioSamples, nullptr);
    if (samples == nullptr) {
        return env->NewStringUTF("");
    }

    const char *langCStr = languageStr ? env->GetStringUTFChars(languageStr, nullptr) : nullptr;
    const char *promptCStr = initialPromptStr ? env->GetStringUTFChars(initialPromptStr, nullptr) : nullptr;

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = (numThreads > 0) ? numThreads : 4;
    params.translate = false;
    params.no_context = true;
    params.single_segment = false;
    params.no_timestamps = true;
    params.print_progress = false;
    params.print_special = false;
    params.print_realtime = false;
    params.print_timestamps = false;
    params.suppress_blank = true;

    if (langCStr != nullptr && strlen(langCStr) > 0 && strcmp(langCStr, "auto") != 0) {
        params.language = langCStr;
        params.detect_language = false;
    } else {
        params.language = "auto";
        params.detect_language = false;
    }

    if (promptCStr != nullptr && strlen(promptCStr) > 0) {
        params.initial_prompt = promptCStr;
    }

    int rc = whisper_full(ctx, params, samples, nSamples);

    std::string result;
    if (rc == 0) {
        int nSegments = whisper_full_n_segments(ctx);
        for (int i = 0; i < nSegments; ++i) {
            const char *seg = whisper_full_get_segment_text(ctx, i);
            if (seg != nullptr) {
                result += seg;
            }
        }
    } else {
        LOGE("whisper_full failed with code %d", rc);
    }

    env->ReleaseFloatArrayElements(audioSamples, samples, JNI_ABORT);
    if (langCStr != nullptr) env->ReleaseStringUTFChars(languageStr, langCStr);
    if (promptCStr != nullptr) env->ReleaseStringUTFChars(initialPromptStr, promptCStr);

    return env->NewStringUTF(result.c_str());
}

} // extern "C"
