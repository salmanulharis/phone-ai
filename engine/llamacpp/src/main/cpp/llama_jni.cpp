// JNI bridge to llama.cpp (tag b12138). One Session = one model + context (+ optional mtmd
// projector for vision). Generation is blocking and streams UTF-8-complete byte chunks to a
// Kotlin callback; cancellation is a flag checked between tokens.
#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <chrono>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#define TAG "pb_llama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

struct Session {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    mtmd_context *mtmd = nullptr;
    const llama_vocab *vocab = nullptr;
    std::vector<llama_token> cached;  // tokens currently in the KV cache (seq 0)
    std::atomic<bool> cancel{false};
    std::mutex mu;
    int n_batch = 512;
    bool embeddings = false;
};

std::once_flag g_backend_once;

void log_cb(ggml_log_level level, const char *text, void *) {
    if (level >= GGML_LOG_LEVEL_WARN) __android_log_print(ANDROID_LOG_WARN, TAG, "%s", text);
}

std::string jstr(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

/** Bytes UTF-8-wise complete prefix length of buf (incomplete trailing sequence held back). */
size_t utf8_complete_prefix(const std::string &buf) {
    size_t n = buf.size();
    if (n == 0) return 0;
    size_t i = n;
    // Walk back over at most 3 continuation bytes to the lead byte.
    int back = 0;
    while (i > 0 && back < 4 && (static_cast<unsigned char>(buf[i - 1]) & 0xC0) == 0x80) { i--; back++; }
    if (i == 0) return n;
    unsigned char lead = static_cast<unsigned char>(buf[i - 1]);
    size_t need = (lead & 0x80) == 0 ? 1 : (lead & 0xE0) == 0xC0 ? 2 : (lead & 0xF0) == 0xE0 ? 3 : (lead & 0xF8) == 0xF0 ? 4 : 1;
    size_t have = n - (i - 1);
    return have >= need ? n : i - 1;
}

std::vector<llama_token> tokenize(const llama_vocab *vocab, const std::string &text, bool add_special) {
    int n = -llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), nullptr, 0, add_special, true);
    std::vector<llama_token> toks(n);
    if (llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), toks.data(), n, add_special, true) < 0) toks.clear();
    return toks;
}

int decode_tokens(Session *s, llama_token *toks, int n) {
    for (int i = 0; i < n; i += s->n_batch) {
        if (s->cancel.load()) return -2;
        int len = std::min(s->n_batch, n - i);
        if (llama_decode(s->ctx, llama_batch_get_one(toks + i, len)) != 0) return -1;
    }
    return 0;
}

void throw_java(JNIEnv *env, const char *msg) {
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    env->ThrowNew(cls, msg);
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_techbysh_phonebuddy_engine_llamacpp_LlamaNative_nativeLoad(
        JNIEnv *env, jobject, jstring jpath, jstring jmmproj, jint n_ctx, jint n_threads, jboolean embeddings) {
    std::call_once(g_backend_once, [] {
        llama_log_set(log_cb, nullptr);
        llama_backend_init();
    });
    std::string path = jstr(env, jpath);
    auto mp = llama_model_default_params();
    llama_model *model = llama_model_load_from_file(path.c_str(), mp);
    if (!model) { throw_java(env, "llama.cpp could not load the model file"); return 0; }

    auto cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) n_ctx;
    cp.n_threads = n_threads;
    cp.n_threads_batch = n_threads;
    cp.embeddings = embeddings;
    if (embeddings) {  // non-causal encoders need the whole input in one ubatch
        cp.n_batch = (uint32_t) n_ctx;
        cp.n_ubatch = (uint32_t) n_ctx;
    }
    llama_context *ctx = llama_init_from_model(model, cp);
    if (!ctx) { llama_model_free(model); throw_java(env, "llama.cpp could not create a context"); return 0; }

    auto *s = new Session();
    s->model = model;
    s->ctx = ctx;
    s->vocab = llama_model_get_vocab(model);
    s->n_batch = (int) llama_n_batch(ctx);
    s->embeddings = embeddings;

    std::string mmproj = jstr(env, jmmproj);
    if (!mmproj.empty()) {
        auto mpar = mtmd_context_params_default();
        mpar.use_gpu = false;
        mpar.n_threads = n_threads;
        mpar.print_timings = false;
        s->mtmd = mtmd_init_from_file(mmproj.c_str(), model, mpar);
        if (!s->mtmd) LOGW("mmproj failed to load; vision disabled");
    }
    LOGI("loaded %s ctx=%d threads=%d vision=%d emb=%d", path.c_str(), n_ctx, n_threads, s->mtmd != nullptr, (int) embeddings);
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT void JNICALL
Java_com_techbysh_phonebuddy_engine_llamacpp_LlamaNative_nativeFree(JNIEnv *, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return;
    s->cancel.store(true);
    std::lock_guard<std::mutex> lock(s->mu);
    if (s->mtmd) mtmd_free(s->mtmd);
    llama_free(s->ctx);
    llama_model_free(s->model);
    delete s;
}

JNIEXPORT jboolean JNICALL
Java_com_techbysh_phonebuddy_engine_llamacpp_LlamaNative_nativeHasVision(JNIEnv *, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    return s && s->mtmd && mtmd_support_vision(s->mtmd);
}

JNIEXPORT void JNICALL
Java_com_techbysh_phonebuddy_engine_llamacpp_LlamaNative_nativeCancel(JNIEnv *, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (s) s->cancel.store(true);
}

/** Applies the model's built-in chat template. Returns null if the model has none. */
JNIEXPORT jstring JNICALL
Java_com_techbysh_phonebuddy_engine_llamacpp_LlamaNative_nativeFormatChat(
        JNIEnv *env, jobject, jlong h, jobjectArray jroles, jobjectArray jcontents) {
    auto *s = reinterpret_cast<Session *>(h);
    const char *tmpl = llama_model_chat_template(s->model, nullptr);
    if (!tmpl) return nullptr;
    jsize n = env->GetArrayLength(jroles);
    std::vector<std::string> roles(n), contents(n);
    std::vector<llama_chat_message> msgs(n);
    for (jsize i = 0; i < n; i++) {
        roles[i] = jstr(env, (jstring) env->GetObjectArrayElement(jroles, i));
        contents[i] = jstr(env, (jstring) env->GetObjectArrayElement(jcontents, i));
    }
    for (jsize i = 0; i < n; i++) msgs[i] = {roles[i].c_str(), contents[i].c_str()};
    std::vector<char> buf(4096);
    int len = llama_chat_apply_template(tmpl, msgs.data(), n, true, buf.data(), (int32_t) buf.size());
    if (len > (int) buf.size()) {
        buf.resize(len);
        len = llama_chat_apply_template(tmpl, msgs.data(), n, true, buf.data(), (int32_t) buf.size());
    }
    if (len < 0) return nullptr;
    jbyteArray bytes = env->NewByteArray(len);
    env->SetByteArrayRegion(bytes, 0, len, reinterpret_cast<const jbyte *>(buf.data()));
    jclass strCls = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(strCls, "<init>", "([BLjava/lang/String;)V");
    return (jstring) env->NewObject(strCls, ctor, bytes, env->NewStringUTF("UTF-8"));
}

/**
 * Generates a reply for [jprompt] (already templated). Images (encoded PNG/JPEG) require a
 * loaded mmproj and one media marker per image in the prompt. A non-empty GBNF [jgrammar]
 * (root rule "root") constrains every sampled token, so the output always matches it.
 * Returns long[5]: promptTokens, genTokens, prefillMicros, decodeMicros, reusedTokens.
 */
JNIEXPORT jlongArray JNICALL
Java_com_techbysh_phonebuddy_engine_llamacpp_LlamaNative_nativeGenerate(
        JNIEnv *env, jobject, jlong h, jstring jprompt, jobjectArray jimages,
        jint max_tokens, jfloat temp, jfloat top_p, jint top_k, jint seed, jstring jgrammar, jobject callback) {
    auto *s = reinterpret_cast<Session *>(h);
    std::lock_guard<std::mutex> lock(s->mu);
    s->cancel.store(false);
    std::string prompt = jstr(env, jprompt);
    std::string grammar = jstr(env, jgrammar);
    llama_sampler *grammar_smpl = nullptr;
    if (!grammar.empty()) {
        // Parse before touching the KV cache so a bad grammar fails fast and leaves state intact.
        grammar_smpl = llama_sampler_init_grammar(s->vocab, grammar.c_str(), "root");
        if (!grammar_smpl) { throw_java(env, "Invalid grammar"); return nullptr; }
    }
    jclass cbCls = env->GetObjectClass(callback);
    jmethodID onBytes = env->GetMethodID(cbCls, "onBytes", "([B)Z");

    struct SamplerGuard {
        llama_sampler *&p;
        ~SamplerGuard() { if (p) llama_sampler_free(p); }
    } grammar_guard{grammar_smpl};

    auto t0 = std::chrono::steady_clock::now();
    llama_memory_t mem = llama_get_memory(s->ctx);
    llama_pos n_past = 0;
    long prompt_tokens = 0, reused = 0;
    jsize n_images = jimages ? env->GetArrayLength(jimages) : 0;

    if (n_images > 0) {
        if (!s->mtmd) { throw_java(env, "This model has no vision projector"); return nullptr; }
        llama_memory_clear(mem, true);
        s->cached.clear();
        std::vector<mtmd_bitmap *> bitmaps;
        auto opt = mtmd_helper_init_opt_default();
        for (jsize i = 0; i < n_images; i++) {
            auto arr = (jbyteArray) env->GetObjectArrayElement(jimages, i);
            jsize len = env->GetArrayLength(arr);
            std::vector<unsigned char> data(len);
            env->GetByteArrayRegion(arr, 0, len, reinterpret_cast<jbyte *>(data.data()));
            auto w = mtmd_helper_bitmap_init_from_buf(s->mtmd, data.data(), data.size(), false, opt);
            if (!w.bitmap) { for (auto b : bitmaps) mtmd_bitmap_free(b); throw_java(env, "Could not decode image"); return nullptr; }
            bitmaps.push_back(w.bitmap);
        }
        mtmd_input_text text{prompt.c_str(), prompt.size(), true, true};
        mtmd_input_chunks *chunks = mtmd_input_chunks_init();
        int32_t rc = mtmd_tokenize(s->mtmd, chunks, &text, (const mtmd_bitmap **) bitmaps.data(), bitmaps.size());
        for (auto b : bitmaps) mtmd_bitmap_free(b);
        if (rc != 0) { mtmd_input_chunks_free(chunks); throw_java(env, "Image/prompt tokenization failed"); return nullptr; }
        prompt_tokens = (long) mtmd_helper_get_n_tokens(chunks);
        llama_pos new_past = 0;
        rc = mtmd_helper_eval_chunks(s->mtmd, s->ctx, chunks, 0, 0, s->n_batch, true, &new_past);
        mtmd_input_chunks_free(chunks);
        if (rc != 0) { throw_java(env, "Image evaluation failed"); return nullptr; }
        n_past = new_past;
    } else {
        std::vector<llama_token> toks = tokenize(s->vocab, prompt, true);
        if (toks.empty()) { throw_java(env, "Tokenization failed"); return nullptr; }
        prompt_tokens = (long) toks.size();
        if ((int) toks.size() + max_tokens > (int) llama_n_ctx(s->ctx)) {
            throw_java(env, "Conversation exceeds this model's context window");
            return nullptr;
        }
        // Reuse the longest common prefix already in the KV cache (keep >= 1 token to decode).
        size_t common = 0;
        while (common < s->cached.size() && common < toks.size() - 1 && s->cached[common] == toks[common]) common++;
        if (!llama_memory_seq_rm(mem, 0, (llama_pos) common, -1)) {
            llama_memory_clear(mem, true);
            common = 0;
        }
        reused = (long) common;
        s->cached.assign(toks.begin(), toks.begin() + (long) common);
        int rc = decode_tokens(s, toks.data() + common, (int) (toks.size() - common));
        if (rc != 0) {
            llama_memory_clear(mem, true);
            s->cached.clear();
            if (rc == -2) { throw_java(env, "Cancelled"); return nullptr; }
            throw_java(env, "Prompt decode failed");
            return nullptr;
        }
        s->cached = toks;
        n_past = (llama_pos) toks.size();
    }
    auto t1 = std::chrono::steady_clock::now();

    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (grammar_smpl) {
        // The chain takes ownership; grammar first so later samplers only see allowed tokens.
        llama_sampler_chain_add(smpl, grammar_smpl);
        grammar_smpl = nullptr;
    }
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(top_k));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist((uint32_t) seed));

    long generated = 0;
    std::string pending;
    char piece[256];
    bool stopped = false;
    for (; generated < max_tokens && !stopped; generated++) {
        if (s->cancel.load()) break;
        llama_token tok = llama_sampler_sample(smpl, s->ctx, -1);
        if (llama_vocab_is_eog(s->vocab, tok)) break;
        int n = llama_token_to_piece(s->vocab, tok, piece, sizeof(piece), 0, false);
        if (n > 0) pending.append(piece, n);
        size_t ok = utf8_complete_prefix(pending);
        if (ok > 0) {
            jbyteArray arr = env->NewByteArray((jsize) ok);
            env->SetByteArrayRegion(arr, 0, (jsize) ok, reinterpret_cast<const jbyte *>(pending.data()));
            jboolean cont = env->CallBooleanMethod(callback, onBytes, arr);
            env->DeleteLocalRef(arr);
            pending.erase(0, ok);
            if (env->ExceptionCheck() || !cont) stopped = true;
        }
        if (n_past + 1 >= (llama_pos) llama_n_ctx(s->ctx)) { generated++; break; }
        if (llama_decode(s->ctx, llama_batch_get_one(&tok, 1)) != 0) { generated++; break; }
        n_past++;
        if (n_images == 0) s->cached.push_back(tok);
    }
    llama_sampler_free(smpl);
    if (n_images > 0) s->cached.clear();  // KV holds image embeddings; never prefix-match against it
    auto t2 = std::chrono::steady_clock::now();
    if (env->ExceptionCheck()) return nullptr;

    jlong out[5] = {
        prompt_tokens, generated,
        std::chrono::duration_cast<std::chrono::microseconds>(t1 - t0).count(),
        std::chrono::duration_cast<std::chrono::microseconds>(t2 - t1).count(),
        reused,
    };
    jlongArray res = env->NewLongArray(5);
    env->SetLongArrayRegion(res, 0, 5, out);
    return res;
}

/** Pooled sentence embedding (model's pooling type; mean over tokens if it has none). */
JNIEXPORT jfloatArray JNICALL
Java_com_techbysh_phonebuddy_engine_llamacpp_LlamaNative_nativeEmbed(JNIEnv *env, jobject, jlong h, jstring jtext) {
    auto *s = reinterpret_cast<Session *>(h);
    std::lock_guard<std::mutex> lock(s->mu);
    if (!s->embeddings) { throw_java(env, "Session was not opened for embeddings"); return nullptr; }
    std::vector<llama_token> toks = tokenize(s->vocab, jstr(env, jtext), true);
    int max = (int) llama_n_ctx(s->ctx);
    if ((int) toks.size() > max) toks.resize(max);
    if (toks.empty()) { throw_java(env, "Empty input"); return nullptr; }
    llama_memory_clear(llama_get_memory(s->ctx), true);

    llama_batch batch = llama_batch_init((int32_t) toks.size(), 0, 1);
    for (size_t i = 0; i < toks.size(); i++) {
        batch.token[i] = toks[i];
        batch.pos[i] = (llama_pos) i;
        batch.n_seq_id[i] = 1;
        batch.seq_id[i][0] = 0;
        batch.logits[i] = 1;
    }
    batch.n_tokens = (int32_t) toks.size();
    int rc = llama_decode(s->ctx, batch);
    if (rc != 0) { llama_batch_free(batch); throw_java(env, "Embedding decode failed"); return nullptr; }

    int dim = llama_model_n_embd(s->model);
    std::vector<float> out(dim, 0.f);
    const float *pooled = llama_pooling_type(s->ctx) != LLAMA_POOLING_TYPE_NONE ? llama_get_embeddings_seq(s->ctx, 0) : nullptr;
    if (pooled) {
        std::memcpy(out.data(), pooled, sizeof(float) * dim);
    } else {
        for (size_t i = 0; i < toks.size(); i++) {
            const float *e = llama_get_embeddings_ith(s->ctx, (int32_t) i);
            if (!e) continue;
            for (int d = 0; d < dim; d++) out[d] += e[d] / (float) toks.size();
        }
    }
    llama_batch_free(batch);
    jfloatArray res = env->NewFloatArray(dim);
    env->SetFloatArrayRegion(res, 0, dim, out.data());
    return res;
}

/** The model's built-in chat template source, or null. */
JNIEXPORT jstring JNICALL
Java_com_techbysh_phonebuddy_engine_llamacpp_LlamaNative_nativeChatTemplate(JNIEnv *env, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    const char *tmpl = llama_model_chat_template(s->model, nullptr);
    return tmpl ? env->NewStringUTF(tmpl) : nullptr;
}

JNIEXPORT jstring JNICALL
Java_com_techbysh_phonebuddy_engine_llamacpp_LlamaNative_nativeMediaMarker(JNIEnv *env, jobject) {
    return env->NewStringUTF(mtmd_default_marker());
}

}  // extern "C"
