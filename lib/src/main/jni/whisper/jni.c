#include <jni.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <pthread.h>
#include <stdlib.h>
#include <stdatomic.h>
#include <sys/sysinfo.h>
#include <string.h>
#include <time.h>
#include "whisper.h"
#include "ggml.h"

#define UNUSED(x) (void)(x)
#define TAG "JNI"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,     TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,     TAG, __VA_ARGS__)

static inline int min(int a, int b) {
    return (a < b) ? a : b;
}

static inline int max(int a, int b) {
    return (a > b) ? a : b;
}

struct input_stream_context {
    size_t offset;
    JNIEnv * env;
    jobject thiz;
    jobject input_stream;

    jmethodID mid_available;
    jmethodID mid_read;
};

size_t inputStreamRead(void * ctx, void * output, size_t read_size) {
    struct input_stream_context* is = (struct input_stream_context*)ctx;

    jint avail_size = (*is->env)->CallIntMethod(is->env, is->input_stream, is->mid_available);
    jint size_to_copy = read_size < avail_size ? (jint)read_size : avail_size;

    jbyteArray byte_array = (*is->env)->NewByteArray(is->env, size_to_copy);

    jint n_read = (*is->env)->CallIntMethod(is->env, is->input_stream, is->mid_read, byte_array, 0, size_to_copy);

    if (size_to_copy != read_size || size_to_copy != n_read) {
        LOGI("Insufficient Read: Req=%zu, ToCopy=%d, Available=%d", read_size, size_to_copy, n_read);
    }

    jbyte* byte_array_elements = (*is->env)->GetByteArrayElements(is->env, byte_array, NULL);
    memcpy(output, byte_array_elements, size_to_copy);
    (*is->env)->ReleaseByteArrayElements(is->env, byte_array, byte_array_elements, JNI_ABORT);

    (*is->env)->DeleteLocalRef(is->env, byte_array);

    is->offset += size_to_copy;

    return size_to_copy;
}
bool inputStreamEof(void * ctx) {
    struct input_stream_context* is = (struct input_stream_context*)ctx;

    jint result = (*is->env)->CallIntMethod(is->env, is->input_stream, is->mid_available);
    return result <= 0;
}
void inputStreamClose(void * ctx) {

}

JNIEXPORT jlong JNICALL
Java_com_whispercppdemo_whisper_WhisperLib_00024Companion_initContextFromInputStream(
        JNIEnv *env, jobject thiz, jobject input_stream) {
    UNUSED(thiz);

    struct whisper_context *context = NULL;
    struct whisper_model_loader loader = {};
    struct input_stream_context inp_ctx = {};

    inp_ctx.offset = 0;
    inp_ctx.env = env;
    inp_ctx.thiz = thiz;
    inp_ctx.input_stream = input_stream;

    jclass cls = (*env)->GetObjectClass(env, input_stream);
    inp_ctx.mid_available = (*env)->GetMethodID(env, cls, "available", "()I");
    inp_ctx.mid_read = (*env)->GetMethodID(env, cls, "read", "([BII)I");

    loader.context = &inp_ctx;
    loader.read = inputStreamRead;
    loader.eof = inputStreamEof;
    loader.close = inputStreamClose;

    loader.eof(loader.context);

    context = whisper_init(&loader);
    return (jlong) context;
}

static size_t asset_read(void *ctx, void *output, size_t read_size) {
    return AAsset_read((AAsset *) ctx, output, read_size);
}

static bool asset_is_eof(void *ctx) {
    return AAsset_getRemainingLength64((AAsset *) ctx) <= 0;
}

static void asset_close(void *ctx) {
    AAsset_close((AAsset *) ctx);
}

static struct whisper_context *whisper_init_from_asset(
        JNIEnv *env,
        jobject assetManager,
        const char *asset_path
) {
    LOGI("Loading model from asset '%s'\n", asset_path);
    AAssetManager *asset_manager = AAssetManager_fromJava(env, assetManager);
    AAsset *asset = AAssetManager_open(asset_manager, asset_path, AASSET_MODE_STREAMING);
    if (!asset) {
        LOGW("Failed to open '%s'\n", asset_path);
        return NULL;
    }

    whisper_model_loader loader = {
            .context = asset,
            .read = &asset_read,
            .eof = &asset_is_eof,
            .close = &asset_close
    };

    return whisper_init_with_params(&loader, whisper_context_default_params());
}

JNIEXPORT jlong JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_initContextFromAsset(
        JNIEnv *env, jobject thiz, jobject assetManager, jstring asset_path_str) {
    UNUSED(thiz);
    struct whisper_context *context = NULL;
    const char *asset_path_chars = (*env)->GetStringUTFChars(env, asset_path_str, NULL);
    context = whisper_init_from_asset(env, assetManager, asset_path_chars);
    (*env)->ReleaseStringUTFChars(env, asset_path_str, asset_path_chars);
    return (jlong) context;
}

JNIEXPORT jlong JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_initContext(
        JNIEnv *env, jobject thiz, jstring model_path_str) {
    UNUSED(thiz);
    struct whisper_context *context = NULL;
    const char *model_path_chars = (*env)->GetStringUTFChars(env, model_path_str, NULL);
    context = whisper_init_from_file_with_params(model_path_chars, whisper_context_default_params());
    (*env)->ReleaseStringUTFChars(env, model_path_str, model_path_chars);
    return (jlong) context;
}

JNIEXPORT void JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_freeContext(
        JNIEnv *env, jobject thiz, jlong context_ptr) {
    UNUSED(env);
    UNUSED(thiz);
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    whisper_free(context);
}

// The direct buffer is held by the JNI call. Only this atomic is shared with
// the UI thread. Neither the UI nor an abort callback touches whisper_context.
typedef _Atomic(int64_t) decode_deadline;

JNIEXPORT void JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_setDeadline(
        JNIEnv *env, jobject thiz, jobject signal, jlong deadline_ns) {
    UNUSED(thiz);
    decode_deadline *deadline = (*env)->GetDirectBufferAddress(env, signal);
    atomic_store(deadline, deadline_ns);
}

static bool abort_decode(void *data) {
    const int64_t deadline = atomic_load((decode_deadline *) data);
    if (deadline == INT64_MAX) return false;
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return deadline == 0 || (int64_t) now.tv_sec * 1000000000 + now.tv_nsec >= deadline;
}

struct transcript_preview {
    int attempts;
    int fallbacks;
    bool started_window;
    JNIEnv *env;
    jobject listener;
    jmethodID on_update;
    pthread_t caller;
    int64_t last_update_ms;
    bool has_partial;
};

static void send_preview(struct transcript_preview *preview, const char *text, size_t length, bool final) {
    JNIEnv *env = preview->env;
    if ((*env)->ExceptionCheck(env)) {
        return;
    }
    jbyteArray bytes = (*env)->NewByteArray(env, (jsize) length);
    if (bytes == NULL) {
        return;
    }
    if (length > 0) {
        (*env)->SetByteArrayRegion(env, bytes, 0, (jsize) length, (const jbyte *) text);
    }
    (*env)->CallVoidMethod(env, preview->listener, preview->on_update, bytes, (jboolean) final);
    (*env)->DeleteLocalRef(env, bytes);
}

static void clear_partial(struct transcript_preview *preview) {
    if (preview->has_partial) {
        send_preview(preview, NULL, 0, false);
        preview->has_partial = false;
    }
    preview->last_update_ms = 0;
}

static bool begin_preview_window(struct whisper_context *ctx, struct whisper_state *state, void *user_data) {
    UNUSED(ctx);
    UNUSED(state);
    struct transcript_preview *preview = user_data;
    preview->started_window = false;
    clear_partial(preview);
    return true;
}

static void preview_tokens(struct whisper_context *ctx, struct whisper_state *state,
        const whisper_token_data *tokens, int count, float *logits, void *user_data) {
    UNUSED(state);
    UNUSED(logits);
    struct transcript_preview *preview = user_data;

    // Whisper also filters logits on decoder workers. Only the JNI caller has this JNIEnv.
    if (!pthread_equal(pthread_self(), preview->caller)) {
        return;
    }
    if (count == 0) {
        // Whisper filters the empty sequence once per temperature, before
        // forking greedy candidates. A fresh encoder window is not a retry.
        preview->attempts++;
        if (preview->started_window) preview->fallbacks++;
        preview->started_window = true;
        clear_partial(preview);
        return;
    }
    if (!preview->listener) return;

    const whisper_token end_of_text = whisper_token_eot(ctx);
    if (tokens[count - 1].id >= end_of_text) {
        return;
    }

    // Limit native allocations and UI updates to one token preview per 100 ms.
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    const int64_t now_ms = (int64_t) now.tv_sec * 1000 + now.tv_nsec / 1000000;
    if (now_ms - preview->last_update_ms < 100) {
        return;
    }

    size_t length = 0;
    for (int i = 0; i < count; i++) {
        if (tokens[i].id < end_of_text) {
            length += strlen(whisper_token_to_str(ctx, tokens[i].id));
        }
    }
    if (length == 0) {
        return;
    }
    char *text = malloc(length);
    if (text == NULL) {
        return;
    }
    size_t offset = 0;
    for (int i = 0; i < count; i++) {
        if (tokens[i].id < end_of_text) {
            const char *piece = whisper_token_to_str(ctx, tokens[i].id);
            const size_t size = strlen(piece);
            memcpy(text + offset, piece, size);
            offset += size;
        }
    }
    send_preview(preview, text, length, false);
    free(text);
    preview->has_partial = true;
    preview->last_update_ms = now_ms;
}

static void preview_new_segments(struct whisper_context *ctx, struct whisper_state *state,
        int n_new, void *user_data) {
    UNUSED(ctx);
    struct transcript_preview *preview = user_data;
    const int total = whisper_full_n_segments_from_state(state);
    for (int i = total - n_new; i < total; i++) {
        const char *text = whisper_full_get_segment_text_from_state(state, i);
        send_preview(preview, text, strlen(text), true);
    }
    preview->has_partial = false;
}

JNIEXPORT jint JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_fullTranscribe(
        JNIEnv *env, jobject thiz, jlong context_ptr, jint num_threads, jfloatArray audio_data,
        jobject listener, jboolean live, jbyteArray prompt,
        jobject signal, jboolean no_fallback, jintArray counts) {
    UNUSED(thiz);
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    const jsize audio_data_length = (*env)->GetArrayLength(env, audio_data);

    // The below adapted from the Objective-C iOS sample
    struct whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.print_realtime = !live;
    params.print_progress = false;
    params.print_timestamps = !live;
    params.print_special = false;
    params.translate = false;
    params.language = "en";
    params.n_threads = num_threads;
    params.offset_ms = 0;
    params.no_context = true;
    params.single_segment = live;
    params.no_timestamps = live;
    if (live) {
        // Each encoder position spans two mel frames. Leave room beyond the recorded audio.
        const int samples_per_position = WHISPER_HOP_LENGTH * 2;
        const int positions = (audio_data_length + samples_per_position - 1) / samples_per_position;
        params.audio_ctx = min(whisper_n_audio_ctx(context), max(256, positions + 50));
    }

    if (no_fallback) params.temperature_inc = 0.0f;
    if (signal) {
        params.abort_callback = abort_decode;
        params.abort_callback_user_data = (*env)->GetDirectBufferAddress(env, signal);
    }
    struct transcript_preview preview = {};
    if (listener || counts) {
        preview.caller = pthread_self();
        params.encoder_begin_callback = begin_preview_window;
        params.encoder_begin_callback_user_data = &preview;
        params.logits_filter_callback = preview_tokens;
        params.logits_filter_callback_user_data = &preview;
    }
    if (listener != NULL) {
        jclass listener_class = (*env)->GetObjectClass(env, listener);
        if (listener_class == NULL) {
            return -1;
        }
        preview.env = env;
        preview.listener = listener;
        preview.on_update = (*env)->GetMethodID(env, listener_class, "onUpdate", "([BZ)V");
        (*env)->DeleteLocalRef(env, listener_class);
        if (preview.on_update == NULL) {
            return -1;
        }
        params.new_segment_callback = preview_new_segments;
        params.new_segment_callback_user_data = &preview;
    }

    jfloat *audio_data_arr = (*env)->GetFloatArrayElements(env, audio_data, NULL);
    if (audio_data_arr == NULL) {
        return -1;
    }
    // Standard UTF-8, including the trailing NUL. Borrow only for this call.
    jbyte *prompt_bytes = prompt ? (*env)->GetByteArrayElements(env, prompt, NULL) : NULL;
    if (prompt != NULL && prompt_bytes == NULL) {
        (*env)->ReleaseFloatArrayElements(env, audio_data, audio_data_arr, JNI_ABORT);
        return -1;
    }
    params.initial_prompt = (const char *) prompt_bytes;
    whisper_reset_timings(context);

    LOGI("About to run whisper_full");
    const int status = signal && abort_decode(params.abort_callback_user_data)
            ? -1 : whisper_full(context, params, audio_data_arr, audio_data_length);
    if (counts) {
        const jint values[2] = { preview.attempts, preview.fallbacks };
        (*env)->SetIntArrayRegion(env, counts, 0, 2, values);
    }
    if (prompt_bytes != NULL) {
        (*env)->ReleaseByteArrayElements(env, prompt, prompt_bytes, JNI_ABORT);
    }
    if (status != 0) {
        LOGW("Failed to run the model: %d", status);
    } else {
        whisper_print_timings(context);
    }
    (*env)->ReleaseFloatArrayElements(env, audio_data, audio_data_arr, JNI_ABORT);
    return status;
}

JNIEXPORT jint JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_getTextSegmentCount(
        JNIEnv *env, jobject thiz, jlong context_ptr) {
    UNUSED(env);
    UNUSED(thiz);
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    return whisper_full_n_segments(context);
}

JNIEXPORT jstring JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_getTextSegment(
        JNIEnv *env, jobject thiz, jlong context_ptr, jint index) {
    UNUSED(thiz);
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    const char *text = whisper_full_get_segment_text(context, index);
    jstring string = (*env)->NewStringUTF(env, text);
    return string;
}

JNIEXPORT jlong JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_getTextSegmentT0(
        JNIEnv *env, jobject thiz, jlong context_ptr, jint index) {
    UNUSED(thiz);
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    return whisper_full_get_segment_t0(context, index);
}

JNIEXPORT jlong JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_getTextSegmentT1(
        JNIEnv *env, jobject thiz, jlong context_ptr, jint index) {
    UNUSED(thiz);
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    return whisper_full_get_segment_t1(context, index);
}

JNIEXPORT jstring JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_getSystemInfo(
        JNIEnv *env, jobject thiz
) {
    UNUSED(thiz);
    const char *sysinfo = whisper_print_system_info();
    jstring string = (*env)->NewStringUTF(env, sysinfo);
    return string;
}

JNIEXPORT jstring JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_benchMemcpy(JNIEnv *env, jobject thiz,
                                                                      jint n_threads) {
    UNUSED(thiz);
    const char *bench_ggml_memcpy = whisper_bench_memcpy_str(n_threads);
    jstring string = (*env)->NewStringUTF(env, bench_ggml_memcpy);
    return string;
}

JNIEXPORT jstring JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_benchGgmlMulMat(JNIEnv *env, jobject thiz,
                                                                          jint n_threads) {
    UNUSED(thiz);
    const char *bench_ggml_mul_mat = whisper_bench_ggml_mul_mat_str(n_threads);
    jstring string = (*env)->NewStringUTF(env, bench_ggml_mul_mat);
    return string;
}
