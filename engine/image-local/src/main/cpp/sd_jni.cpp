// JNI bridge to stable-diffusion.cpp (master-1052-f5df5f8). One context = one loaded model.
// Images cross JNI as packed RGB bytes (3 channels) or 1-channel masks. sd.cpp's progress and
// preview callbacks are process-global, so one generation runs at a time (the app's
// PriorityScheduler already guarantees this); the active Kotlin listener is stored globally.
#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <cstring>
#include <mutex>
#include <string>

#include "stable-diffusion.h"

#define TAG "pb_sd"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

JavaVM *g_vm = nullptr;
std::mutex g_listener_mu;
jobject g_listener = nullptr;     // global ref to the active Kotlin listener
jmethodID g_on_progress = nullptr;
jmethodID g_on_preview = nullptr;

struct Ctx {
    sd_ctx_t *sd = nullptr;
    std::mutex mu;
};

JNIEnv *env_for_callback(bool *attached) {
    JNIEnv *env = nullptr;
    *attached = false;
    if (g_vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
        *attached = true;
    }
    return env;
}

void log_cb(enum sd_log_level_t level, const char *text, void *) {
    if (level >= SD_LOG_WARN) __android_log_print(ANDROID_LOG_WARN, TAG, "%s", text);
}

void progress_cb(int step, int steps, float, void *) {
    std::lock_guard<std::mutex> lock(g_listener_mu);
    if (!g_listener) return;
    bool attached;
    JNIEnv *env = env_for_callback(&attached);
    if (!env) return;
    env->CallVoidMethod(g_listener, g_on_progress, step, steps);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_vm->DetachCurrentThread();
}

void preview_cb(int, int frame_count, sd_image_t *frames, bool, void *) {
    if (frame_count < 1 || !frames || !frames[0].data) return;
    std::lock_guard<std::mutex> lock(g_listener_mu);
    if (!g_listener) return;
    bool attached;
    JNIEnv *env = env_for_callback(&attached);
    if (!env) return;
    const sd_image_t &img = frames[0];
    jsize len = static_cast<jsize>(img.width * img.height * img.channel);
    jbyteArray arr = env->NewByteArray(len);
    env->SetByteArrayRegion(arr, 0, len, reinterpret_cast<const jbyte *>(img.data));
    env->CallVoidMethod(g_listener, g_on_preview, arr, static_cast<jint>(img.width), static_cast<jint>(img.height), static_cast<jint>(img.channel));
    env->DeleteLocalRef(arr);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_vm->DetachCurrentThread();
}

void throw_java(JNIEnv *env, const char *msg) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), msg);
}

std::string jstr(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

/** Copies a Java byte[] into a malloc'd sd_image_t (sd.cpp's result/free conventions use malloc). */
sd_image_t image_from(JNIEnv *env, jbyteArray data, jint w, jint h, jint channels) {
    sd_image_t img{0, 0, 0, nullptr};
    if (!data) return img;
    jsize len = env->GetArrayLength(data);
    if (len != w * h * channels) return img;
    img.width = static_cast<uint32_t>(w);
    img.height = static_cast<uint32_t>(h);
    img.channel = static_cast<uint32_t>(channels);
    img.data = static_cast<uint8_t *>(malloc(len));
    env->GetByteArrayRegion(data, 0, len, reinterpret_cast<jbyte *>(img.data));
    return img;
}

/** Returns Object[]{byte[] rgb, int[]{w,h,c}} for the first result, then frees the result. */
jobjectArray to_java(JNIEnv *env, sd_image_generation_result_t *res) {
    if (!res || res->count < 1 || !res->items[0].image.data) {
        free_sd_image_generation_result(res);
        return nullptr;
    }
    const sd_image_t &img = res->items[0].image;
    jsize len = static_cast<jsize>(img.width * img.height * img.channel);
    jbyteArray pixels = env->NewByteArray(len);
    env->SetByteArrayRegion(pixels, 0, len, reinterpret_cast<const jbyte *>(img.data));
    jintArray dims = env->NewIntArray(3);
    jint d[3] = {static_cast<jint>(img.width), static_cast<jint>(img.height), static_cast<jint>(img.channel)};
    env->SetIntArrayRegion(dims, 0, 3, d);
    jobjectArray out = env->NewObjectArray(2, env->FindClass("java/lang/Object"), nullptr);
    env->SetObjectArrayElement(out, 0, pixels);
    env->SetObjectArrayElement(out, 1, dims);
    free_sd_image_generation_result(res);
    return out;
}

void set_listener(JNIEnv *env, jobject listener) {
    std::lock_guard<std::mutex> lock(g_listener_mu);
    if (g_listener) env->DeleteGlobalRef(g_listener);
    g_listener = listener ? env->NewGlobalRef(listener) : nullptr;
    if (listener && !g_on_progress) {
        jclass cls = env->GetObjectClass(listener);
        g_on_progress = env->GetMethodID(cls, "onProgress", "(II)V");
        g_on_preview = env->GetMethodID(cls, "onPreview", "([BIII)V");
    }
}

}  // namespace

extern "C" {

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *) {
    g_vm = vm;
    sd_set_log_callback(log_cb, nullptr);
    sd_set_progress_callback(progress_cb, nullptr);
    return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL
Java_com_techbysh_phonebuddy_engine_imagelocal_SdNative_nativeCreate(JNIEnv *env, jobject, jstring jmodel, jstring jtaesd, jint threads) {
    std::string model = jstr(env, jmodel);
    std::string taesd = jstr(env, jtaesd);
    sd_ctx_params_t p;
    sd_ctx_params_init(&p);
    p.model_path = model.c_str();
    p.taesd_path = taesd.empty() ? nullptr : taesd.c_str();
    p.n_threads = threads;
    p.enable_mmap = true;
    sd_ctx_t *sd = new_sd_ctx(&p);
    if (!sd) { throw_java(env, "stable-diffusion.cpp could not load the model"); return 0; }
    if (!sd_ctx_supports_image_generation(sd)) {
        free_sd_ctx(sd);
        throw_java(env, "Model does not support image generation");
        return 0;
    }
    auto *c = new Ctx();
    c->sd = sd;
    LOGI("loaded %s (%s) threads=%d", model.c_str(), sd_get_model_version_name(sd), threads);
    return reinterpret_cast<jlong>(c);
}

JNIEXPORT void JNICALL
Java_com_techbysh_phonebuddy_engine_imagelocal_SdNative_nativeFree(JNIEnv *, jobject, jlong h) {
    auto *c = reinterpret_cast<Ctx *>(h);
    if (!c) return;
    sd_cancel_generation(c->sd, SD_CANCEL_ALL);
    std::lock_guard<std::mutex> lock(c->mu);
    free_sd_ctx(c->sd);
    delete c;
}

JNIEXPORT void JNICALL
Java_com_techbysh_phonebuddy_engine_imagelocal_SdNative_nativeCancel(JNIEnv *, jobject, jlong h) {
    auto *c = reinterpret_cast<Ctx *>(h);
    if (c) sd_cancel_generation(c->sd, SD_CANCEL_ALL);
}

/**
 * txt2img when init is null; img2img with init; masked img2img (inpaint) with init+mask.
 * Returns Object[]{byte[] pixels, int[]{w,h,channels}}, or throws.
 */
JNIEXPORT jobjectArray JNICALL
Java_com_techbysh_phonebuddy_engine_imagelocal_SdNative_nativeGenerate(
        JNIEnv *env, jobject, jlong h, jstring jprompt, jstring jneg, jint width, jint height, jint steps,
        jfloat cfg, jint sampler, jlong seed, jfloat strength,
        jbyteArray init, jbyteArray mask, jint previewInterval, jobject listener) {
    auto *c = reinterpret_cast<Ctx *>(h);
    std::lock_guard<std::mutex> lock(c->mu);
    sd_cancel_generation(c->sd, SD_CANCEL_RESET);
    std::string prompt = jstr(env, jprompt);
    std::string neg = jstr(env, jneg);

    sd_img_gen_params_t p;
    sd_img_gen_params_init(&p);
    p.prompt = prompt.c_str();
    p.negative_prompt = neg.c_str();
    p.width = width;
    p.height = height;
    p.seed = seed;
    p.strength = strength;
    p.batch_count = 1;
    p.sample_params.sample_steps = steps;
    p.sample_params.guidance.txt_cfg = cfg;
    if (sampler >= 0 && sampler < SAMPLE_METHOD_COUNT) p.sample_params.sample_method = static_cast<sample_method_t>(sampler);
    p.init_image = image_from(env, init, width, height, 3);
    p.mask_image = image_from(env, mask, width, height, 1);

    set_listener(env, listener);
    sd_set_preview_callback(previewInterval > 0 ? preview_cb : nullptr, previewInterval > 0 ? PREVIEW_PROJ : PREVIEW_NONE,
                            previewInterval, true, false, nullptr);
    sd_image_generation_result_t *res = nullptr;
    bool ok = generate_image(c->sd, &p, &res);
    sd_set_preview_callback(nullptr, PREVIEW_NONE, 0, true, false, nullptr);
    set_listener(env, nullptr);
    free(p.init_image.data);
    free(p.mask_image.data);
    if (!ok) {
        free_sd_image_generation_result(res);
        throw_java(env, "Image generation failed or was cancelled");
        return nullptr;
    }
    jobjectArray out = to_java(env, res);
    if (!out) throw_java(env, "Image generation produced no image");
    return out;
}

JNIEXPORT jlong JNICALL
Java_com_techbysh_phonebuddy_engine_imagelocal_SdNative_nativeUpscalerCreate(JNIEnv *env, jobject, jstring jpath, jint threads, jint tile) {
    std::string path = jstr(env, jpath);
    upscaler_ctx_t *u = new_upscaler_ctx(path.c_str(), false, threads, tile, nullptr, nullptr);
    if (!u) { throw_java(env, "Could not load the upscaler model"); return 0; }
    return reinterpret_cast<jlong>(u);
}

JNIEXPORT void JNICALL
Java_com_techbysh_phonebuddy_engine_imagelocal_SdNative_nativeUpscalerFree(JNIEnv *, jobject, jlong h) {
    if (h) free_upscaler_ctx(reinterpret_cast<upscaler_ctx_t *>(h));
}

JNIEXPORT jobjectArray JNICALL
Java_com_techbysh_phonebuddy_engine_imagelocal_SdNative_nativeUpscale(JNIEnv *env, jobject, jlong h, jbyteArray rgb, jint w, jint hgt, jint factor) {
    sd_image_t in = image_from(env, rgb, w, hgt, 3);
    if (!in.data) { throw_java(env, "Bad input image"); return nullptr; }
    sd_image_generation_result_t *res = nullptr;
    bool ok = upscale(reinterpret_cast<upscaler_ctx_t *>(h), in, static_cast<uint32_t>(factor), &res);
    free(in.data);
    if (!ok) {
        free_sd_image_generation_result(res);
        throw_java(env, "Upscale failed");
        return nullptr;
    }
    return to_java(env, res);
}

}  // extern "C"
