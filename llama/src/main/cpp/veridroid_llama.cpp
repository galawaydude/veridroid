/**
 * Custom Android JNI runtime for VeriDroid over upstream ggml-org/llama.cpp.
 *
 * Replaces upstream's demo `ai_chat.cpp` with four agent-critical features:
 *   1. Per-session `jlong` native handles (zero process-global singletons)
 *   2. Dynamic per-step GBNF grammar sampler (`llama_sampler_init_grammar`)
 *   3. Longest-common-prefix KV-cache reuse (`llama_memory_seq_rm`) so static prompt
 *      + task + plan are never re-prefilled across steps
 *   4. Chunked cancellable prefill (64-token chunks + atomic abort callback -> <1s cancel)
 *
 * Memory hygiene: always mmap=true, mlock=false so Android can evict read-only weights cleanly.
 * NOTE: Verify exact `llama_memory_seq_rm` / `llama_set_abort_callback` signatures against
 * `include/llama.h` at the pinned `llama.cpp` tag when cloning the submodule.
 */

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#define LOG_TAG "VeriDroidLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#if VERIDROID_HAS_LLAMA
#include "ggml-backend.h"
#include "llama.h"
#endif

namespace {

constexpr int32_t PREFILL_CHUNK_TOKENS = 64;

struct VeriDroidSession {
#if VERIDROID_HAS_LLAMA
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    std::vector<llama_token> cached_tokens;
#endif
    int32_t n_ctx = 4096;
    int32_t n_threads = 4;
    std::atomic<bool> cancel_requested{false};
};

#if VERIDROID_HAS_LLAMA
bool abort_callback(void * user_data) {
    auto * session = static_cast<VeriDroidSession *>(user_data);
    return session && session->cancel_requested.load(std::memory_order_relaxed);
}

std::vector<llama_token> tokenize_prompt(const llama_vocab * vocab, const std::string & text) {
    int32_t cap = static_cast<int32_t>(text.size()) + 16;
    std::vector<llama_token> tokens(cap);
    int32_t n = llama_tokenize(
        vocab,
        text.c_str(),
        static_cast<int32_t>(text.size()),
        tokens.data(),
        cap,
        true,   // add_special (BOS)
        true    // parse_special (ChatML markers)
    );
    if (n < 0) {
        tokens.resize(-n);
        n = llama_tokenize(
            vocab,
            text.c_str(),
            static_cast<int32_t>(text.size()),
            tokens.data(),
            static_cast<int32_t>(tokens.size()),
            true,
            true
        );
    }
    tokens.resize(std::max(0, n));
    return tokens;
}

size_t longest_common_prefix(const std::vector<llama_token> & a, const std::vector<llama_token> & b) {
    size_t n = std::min(a.size(), b.size());
    size_t i = 0;
    while (i < n && a[i] == b[i]) {
        ++i;
    }
    return i;
}
#endif

std::string jstring_to_std(JNIEnv * env, jstring js) {
    if (!js) return "";
    const char * chars = env->GetStringUTFChars(js, nullptr);
    std::string out(chars ? chars : "");
    if (chars) env->ReleaseStringUTFChars(js, chars);
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_dev_veridroid_llama_LlamaEngine_nativeLoadModel(
    JNIEnv * env,
    jobject /* thiz */,
    jstring jModelPath,
    jstring jNativeLibDir,
    jint nCtx,
    jint nThreads
) {
    auto * session = new VeriDroidSession();
    session->n_ctx = nCtx > 0 ? nCtx : 4096;
    session->n_threads = std::clamp<int32_t>(nThreads, 1, 6);

#if VERIDROID_HAS_LLAMA
    static std::atomic<bool> backend_initialized{false};
    if (!backend_initialized.exchange(true)) {
        std::string lib_dir = jstring_to_std(env, jNativeLibDir);
        if (!lib_dir.empty()) {
            ggml_backend_load_all_from_path(lib_dir.c_str());
            LOGI("Loaded ggml backends from: %s", lib_dir.c_str());
        } else {
            ggml_backend_load_all();
        }
        llama_backend_init();
    }

    std::string path = jstring_to_std(env, jModelPath);
    llama_model_params mparams = llama_model_default_params();
    mparams.load_mode = LLAMA_LOAD_MODE_MMAP; // Keep pages evictable on Android (never mlock)
    mparams.n_gpu_layers = 0;                 // CPU backend default per spec

    session->model = llama_model_load_from_file(path.c_str(), mparams);
    if (!session->model) {
        LOGE("Failed to load GGUF model: %s", path.c_str());
        delete session;
        return 0;
    }
    session->vocab = llama_model_get_vocab(session->model);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(session->n_ctx);
    cparams.n_batch = 256;
    cparams.n_threads = session->n_threads;
    cparams.n_threads_batch = session->n_threads;

    session->ctx = llama_init_from_model(session->model, cparams);
    if (!session->ctx) {
        LOGE("Failed to allocate llama_context (n_ctx=%d)", session->n_ctx);
        llama_model_free(session->model);
        delete session;
        return 0;
    }

    llama_set_abort_callback(session->ctx, abort_callback, session);
    LOGI("Loaded GGUF model (%s), ctx=%d, threads=%d", path.c_str(), session->n_ctx, session->n_threads);
#else
    LOGI("Stub nativeLoadModel (llama.cpp submodule not checked out yet)");
#endif

    return reinterpret_cast<jlong>(session);
}

JNIEXPORT void JNICALL
Java_dev_veridroid_llama_LlamaEngine_nativeSetThreads(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handle,
    jint nThreads
) {
    auto * session = reinterpret_cast<VeriDroidSession *>(handle);
    if (!session) return;
    session->n_threads = std::clamp<int32_t>(nThreads, 1, 6);
#if VERIDROID_HAS_LLAMA
    if (session->ctx) {
        llama_set_n_threads(session->ctx, session->n_threads, session->n_threads);
    }
#endif
}

JNIEXPORT void JNICALL
Java_dev_veridroid_llama_LlamaEngine_nativeCancel(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto * session = reinterpret_cast<VeriDroidSession *>(handle);
    if (session) {
        session->cancel_requested.store(true, std::memory_order_relaxed);
    }
}

JNIEXPORT jstring JNICALL
Java_dev_veridroid_llama_LlamaEngine_nativeComplete(
    JNIEnv * env,
    jobject /* thiz */,
    jlong handle,
    jstring jPrompt,
    jstring jGrammar,
    jint maxTokens
) {
    auto * session = reinterpret_cast<VeriDroidSession *>(handle);
    if (!session) {
        return env->NewStringUTF("0|0|0|0|0|{\"t\":\"no session\",\"a\":\"done\",\"ok\":false,\"msg\":\"model not loaded\",\"risk\":\"low\"}");
    }
    session->cancel_requested.store(false, std::memory_order_relaxed);

#if !VERIDROID_HAS_LLAMA
    (void)jPrompt;
    (void)jGrammar;
    (void)maxTokens;
    return env->NewStringUTF("0|0|0|0|0|{\"t\":\"stub runtime\",\"a\":\"done\",\"ok\":false,\"msg\":\"llama.cpp submodule missing\",\"risk\":\"low\"}");
#else
    const std::string prompt = jstring_to_std(env, jPrompt);
    const std::string grammar = jstring_to_std(env, jGrammar);
    const int32_t gen_limit = std::clamp<int32_t>(maxTokens, 16, 256);

    const auto t_prefill_start = std::chrono::steady_clock::now();
    std::vector<llama_token> tokens = tokenize_prompt(session->vocab, prompt);
    if (static_cast<int32_t>(tokens.size()) + gen_limit >= session->n_ctx) {
        LOGE("Prompt too long (%zu tokens) for n_ctx=%d", tokens.size(), session->n_ctx);
        return env->NewStringUTF("0|0|0|0|0|{\"t\":\"context overflow\",\"a\":\"done\",\"ok\":false,\"msg\":\"prompt exceeds context\",\"risk\":\"low\"}");
    }

    // 1. KV-prefix reuse: trim divergent tail and decode only the volatile suffix
    size_t lcp = longest_common_prefix(session->cached_tokens, tokens);
    // Keep at least 1 token to decode so logits exist for the final prompt position
    if (lcp == tokens.size() && lcp > 0) {
        lcp -= 1;
    }
    llama_memory_t mem = llama_get_memory(session->ctx);
    llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(lcp), -1);

    // 2. Chunked cancellable prefill (64 tokens per batch -> <1s cancel responsiveness)
    llama_batch_ext * batch = llama_batch_ext_init(session->ctx);
    if (!batch) {
        return env->NewStringUTF("0|0|0|0|0|{\"t\":\"batch init failed\",\"a\":\"done\",\"ok\":false,\"msg\":\"llama_batch_ext_init failed\",\"risk\":\"low\"}");
    }

    for (size_t pos = lcp; pos < tokens.size(); pos += PREFILL_CHUNK_TOKENS) {
        if (session->cancel_requested.load(std::memory_order_relaxed)) {
            llama_batch_ext_free(batch);
            session->cached_tokens.assign(tokens.begin(), tokens.begin() + static_cast<ptrdiff_t>(pos));
            return env->NewStringUTF("0|0|0|0|0|{\"t\":\"cancelled\",\"a\":\"wait\",\"ms\":500,\"risk\":\"low\"}");
        }
        const size_t chunk_end = std::min(pos + PREFILL_CHUNK_TOKENS, tokens.size());
        llama_batch_ext_clear(batch);
        for (size_t i = pos; i < chunk_end; ++i) {
            const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[i]);
            const llama_pos tok_pos = static_cast<llama_pos>(i);
            llama_batch_ext_set_pos(batch, idx, &tok_pos);
            llama_batch_ext_set_output_logits(batch, idx, (i + 1 == tokens.size()));
        }
        if (llama_process(session->ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            llama_batch_ext_free(batch);
            session->cached_tokens.clear();
            return env->NewStringUTF("0|0|0|0|0|{\"t\":\"prefill failed\",\"a\":\"done\",\"ok\":false,\"msg\":\"llama_process prefill error\",\"risk\":\"low\"}");
        }
    }
    const auto t_prefill_end = std::chrono::steady_clock::now();

    // 3. Build sampler chain with per-step GBNF grammar + deterministic greedy decode
    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler * smpl = llama_sampler_chain_init(sparams);
    if (!grammar.empty()) {
        llama_sampler * g_smpl = llama_sampler_init_grammar(session->vocab, grammar.c_str(), "root");
        if (g_smpl) {
            llama_sampler_chain_add(smpl, g_smpl);
        }
    }
    llama_sampler_chain_add(smpl, llama_sampler_init_greedy());

    std::string generated;
    int32_t n_gen = 0;
    llama_pos cur_pos = static_cast<llama_pos>(tokens.size());
    std::vector<llama_token> full_seq = tokens;
    int32_t brace_depth = 0;
    bool saw_open_brace = false;
    bool in_string = false;
    bool escape_next = false;

    for (int32_t step = 0; step < gen_limit; ++step) {
        if (session->cancel_requested.load(std::memory_order_relaxed)) {
            break;
        }
        llama_token tok = llama_sampler_sample(smpl, session->ctx, -1);
        llama_sampler_accept(smpl, tok);

        if (llama_vocab_is_eog(session->vocab, tok)) {
            break;
        }

        char piece[256];
        int32_t n_chars = llama_token_to_piece(session->vocab, tok, piece, sizeof(piece), 0, false);
        if (n_chars > 0) {
            generated.append(piece, static_cast<size_t>(n_chars));
            for (int32_t ci = 0; ci < n_chars; ++ci) {
                char c = piece[ci];
                if (escape_next) {
                    escape_next = false;
                } else if (c == '\\' && in_string) {
                    escape_next = true;
                } else if (c == '"') {
                    in_string = !in_string;
                } else if (!in_string) {
                    if (c == '{') {
                        brace_depth++;
                        saw_open_brace = true;
                    } else if (c == '}') {
                        brace_depth--;
                    }
                }
            }
        }
        full_seq.push_back(tok);
        n_gen++;

        // Stop immediately once the root JSON object closes (no wasted trailing decode tokens!)
        if ((saw_open_brace && brace_depth <= 0) || (!generated.empty() && generated.back() == '\n')) {
            break;
        }

        llama_batch_ext_clear(batch);
        const int32_t idx = llama_batch_ext_add_token(batch, 0, tok);
        llama_batch_ext_set_pos(batch, idx, &cur_pos);
        llama_batch_ext_set_output_logits(batch, idx, true);
        cur_pos++;
        if (llama_process(session->ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            break;
        }
    }

    const auto t_decode_end = std::chrono::steady_clock::now();
    llama_sampler_free(smpl);
    llama_batch_ext_free(batch);
    session->cached_tokens = std::move(full_seq);

    const auto prefill_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_prefill_end - t_prefill_start).count();
    const auto decode_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_decode_end - t_prefill_end).count();

    // Wire format: prefillMs|decodeMs|promptTokens|cachedPrefixTokens|generatedTokens|rawJson
    std::string wire =
        std::to_string(prefill_ms) + "|" +
        std::to_string(decode_ms) + "|" +
        std::to_string(tokens.size()) + "|" +
        std::to_string(lcp) + "|" +
        std::to_string(n_gen) + "|" +
        generated;

    return env->NewStringUTF(wire.c_str());
#endif
}

JNIEXPORT void JNICALL
Java_dev_veridroid_llama_LlamaEngine_nativeFree(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto * session = reinterpret_cast<VeriDroidSession *>(handle);
    if (!session) return;
#if VERIDROID_HAS_LLAMA
    if (session->ctx) llama_free(session->ctx);
    if (session->model) llama_model_free(session->model);
#endif
    delete session;
}

} // extern "C"
