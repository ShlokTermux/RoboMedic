#include <jni.h>
#include <android/log.h>
#include <string>
#include <vector>
#include <mutex>
#include <cstring>
#include <type_traits>

#include "llama.h"

#define LOG_TAG "LlamaJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

llama_model* g_model = nullptr;
llama_context* g_ctx = nullptr;
const llama_vocab* g_vocab = nullptr;
int32_t g_system_tokens_count = 0;
std::mutex g_mutex;

// SFINAE helpers to remain compatible across llama.cpp API revisions
template <typename T, typename = void>
struct has_flash_attn_bool : std::false_type {};
template <typename T>
struct has_flash_attn_bool<T, std::void_t<decltype(std::declval<T>().flash_attn)>> : std::true_type {};

template <typename T, typename = void>
struct has_flash_attn_type : std::false_type {};
template <typename T>
struct has_flash_attn_type<T, std::void_t<decltype(std::declval<T>().flash_attn_type)>> : std::true_type {};

template <typename Ctx>
auto clear_kv_tail_impl(Ctx* ctx, int32_t pos_start, int)
    -> decltype(llama_memory_seq_rm(llama_get_memory(ctx), 0, pos_start, -1), void()) {
    llama_memory_seq_rm(llama_get_memory(ctx), 0, pos_start, -1);
}

template <typename Ctx>
auto clear_kv_tail_impl(Ctx* ctx, int32_t pos_start, long)
    -> decltype(llama_kv_cache_seq_rm(ctx, 0, pos_start, -1), void()) {
    llama_kv_cache_seq_rm(ctx, 0, pos_start, -1);
}

void clear_kv_tail(llama_context* ctx, int32_t pos_start) {
    clear_kv_tail_impl(ctx, pos_start, 0);
}

std::vector<llama_token> tokenize_text(const llama_vocab* vocab, const std::string& text, bool add_special, bool parse_special) {
    int32_t n_tokens = -llama_tokenize(vocab, text.c_str(), static_cast<int32_t>(text.size()), nullptr, 0, add_special, parse_special);
    if (n_tokens <= 0) {
        return {};
    }
    std::vector<llama_token> tokens(n_tokens);
    int32_t res = llama_tokenize(vocab, text.c_str(), static_cast<int32_t>(text.size()), tokens.data(), n_tokens, add_special, parse_special);
    if (res < 0) {
        return {};
    }
    return tokens;
}

std::string token_to_piece(const llama_vocab* vocab, llama_token token) {
    char buf[256];
    int32_t n = llama_token_to_piece(vocab, token, buf, sizeof(buf), 0, true);
    if (n < 0) {
        std::vector<char> large_buf(-n);
        n = llama_token_to_piece(vocab, token, large_buf.data(), static_cast<int32_t>(large_buf.size()), 0, true);
        if (n > 0) {
            return std::string(large_buf.data(), n);
        }
        return "";
    }
    return std::string(buf, n);
}

bool decode_tokens(llama_context* ctx, const std::vector<llama_token>& tokens, int32_t start_pos) {
    if (tokens.empty()) return true;
    llama_batch batch = llama_batch_init(static_cast<int32_t>(tokens.size()), 0, 1);
    for (size_t i = 0; i < tokens.size(); ++i) {
        batch.token[i] = tokens[i];
        batch.pos[i] = start_pos + static_cast<int32_t>(i);
        batch.n_seq_id[i] = 1;
        batch.seq_id[i][0] = 0;
        batch.logits[i] = (i == tokens.size() - 1) ? 1 : 0;
    }
    batch.n_tokens = static_cast<int32_t>(tokens.size());
    int32_t rc = llama_decode(ctx, batch);
    llama_batch_free(batch);
    return rc == 0;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_msj_proj_one_ai_LlamaEngine_nativeLoadModel(
        JNIEnv* env,
        jobject /* thiz */,
        jstring j_model_path,
        jstring j_system_prompt,
        jint n_ctx,
        jint n_threads,
        jboolean flash_attn) {
    std::lock_guard<std::mutex> lock(g_mutex);

    if (g_ctx != nullptr) {
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }

    const char* model_path = env->GetStringUTFChars(j_model_path, nullptr);
    const char* sys_prompt_cstr = env->GetStringUTFChars(j_system_prompt, nullptr);
    std::string sys_prompt = sys_prompt_cstr ? sys_prompt_cstr : "";

    llama_backend_init();

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0; // CPU execution on Snapdragon 845

    g_model = llama_model_load_from_file(model_path, mparams);
    env->ReleaseStringUTFChars(j_model_path, model_path);
    env->ReleaseStringUTFChars(j_system_prompt, sys_prompt_cstr);

    if (!g_model) {
        LOGE("Failed to load GGUF model");
        return JNI_FALSE;
    }

    g_vocab = llama_model_get_vocab(g_model);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(n_ctx > 0 ? n_ctx : 1024);
    cparams.n_batch = 512;
    cparams.n_threads = n_threads > 0 ? n_threads : 4;
    cparams.n_threads_batch = cparams.n_threads;

    if constexpr (has_flash_attn_bool<llama_context_params>::value) {
        cparams.flash_attn = (flash_attn == JNI_TRUE);
    } else if constexpr (has_flash_attn_type<llama_context_params>::value) {
        cparams.flash_attn_type = (flash_attn == JNI_TRUE)
            ? LLAMA_FLASH_ATTN_TYPE_ENABLED
            : LLAMA_FLASH_ATTN_TYPE_DISABLED;
    }

    g_ctx = llama_init_from_model(g_model, cparams);
    if (!g_ctx) {
        LOGE("Failed to create llama_context");
        llama_model_free(g_model);
        g_model = nullptr;
        return JNI_FALSE;
    }

    // Pre-populate KV cache with system prompt prefix (/no_think enforced)
    std::string formatted_system = "<|im_start|>system\n/no_think\n" + sys_prompt + "<|im_end|>\n";
    std::vector<llama_token> sys_tokens = tokenize_text(g_vocab, formatted_system, true, true);
    if (!decode_tokens(g_ctx, sys_tokens, 0)) {
        LOGE("Failed to decode system prompt prefix");
        g_system_tokens_count = 0;
    } else {
        g_system_tokens_count = static_cast<int32_t>(sys_tokens.size());
    }

    LOGI("Qwen3 loaded successfully. System prefix tokens=%d", g_system_tokens_count);
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_msj_proj_one_ai_LlamaEngine_nativeGenerate(
        JNIEnv* env,
        jobject /* thiz */,
        jstring j_user_prompt,
        jint n_predict,
        jfloat temperature,
        jfloat top_p,
        jint top_k,
        jfloat min_p,
        jfloat repeat_penalty,
        jint repeat_last_n) {
    std::lock_guard<std::mutex> lock(g_mutex);

    if (!g_ctx || !g_model || !g_vocab) {
        return env->NewStringUTF("");
    }

    // Keep only system prompt KV cache prefix (stateless, fast, non-repetitive)
    clear_kv_tail(g_ctx, g_system_tokens_count);

    const char* user_cstr = env->GetStringUTFChars(j_user_prompt, nullptr);
    std::string user_prompt = user_cstr ? user_cstr : "";
    env->ReleaseStringUTFChars(j_user_prompt, user_cstr);

    // ChatML with Qwen3 non-thinking assistant prefill (<think>\n\n</think>\n\n)
    std::string turn_prompt =
        "<|im_start|>user\n/no_think\n" + user_prompt +
        "<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n";

    std::vector<llama_token> turn_tokens = tokenize_text(g_vocab, turn_prompt, false, true);
    if (turn_tokens.empty()) {
        return env->NewStringUTF("");
    }

    int32_t cur_pos = g_system_tokens_count;
    if (!decode_tokens(g_ctx, turn_tokens, cur_pos)) {
        LOGE("Failed to decode turn prompt");
        return env->NewStringUTF("");
    }
    cur_pos += static_cast<int32_t>(turn_tokens.size());

    // Official Qwen3 non-thinking sampler chain (never greedy temp=0)
    auto sparams = llama_sampler_chain_default_params();
    llama_sampler* smpl = llama_sampler_chain_init(sparams);

    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(
        repeat_last_n > 0 ? repeat_last_n : 64,
        repeat_penalty,
        0.0f,
        0.0f
    ));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(top_k > 0 ? top_k : 20));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p, 1));
    if (min_p > 0.0f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_min_p(min_p, 1));
    }
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature > 0.0f ? temperature : 0.7f));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    std::string output;
    int32_t max_tokens = n_predict > 0 ? n_predict : 48;

    for (int32_t i = 0; i < max_tokens; ++i) {
        llama_token new_token = llama_sampler_sample(smpl, g_ctx, -1);
        llama_sampler_accept(smpl, new_token);

        if (llama_vocab_is_eog(g_vocab, new_token)) {
            break;
        }

        std::string piece = token_to_piece(g_vocab, new_token);
        if (piece == "<|im_end|>" || piece == "<|endoftext|>") {
            break;
        }
        output += piece;

        std::vector<llama_token> next_vec = { new_token };
        if (!decode_tokens(g_ctx, next_vec, cur_pos)) {
            break;
        }
        cur_pos += 1;
    }

    llama_sampler_free(smpl);
    clear_kv_tail(g_ctx, g_system_tokens_count);

    return env->NewStringUTF(output.c_str());
}

JNIEXPORT void JNICALL
Java_com_msj_proj_one_ai_LlamaEngine_nativeUnload(JNIEnv* /* env */, jobject /* thiz */) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_ctx != nullptr) {
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
    g_vocab = nullptr;
    g_system_tokens_count = 0;
    llama_backend_free();
}

} // extern "C"
