#include <jni.h>
#include <llama.h>

#include <algorithm>
#include <atomic>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace {
std::mutex g_mutex;          // serializes load / generate / unload
std::mutex g_state_mutex;    // protects the path snapshot only, never blocks inference
llama_model *g_model = nullptr;
std::string g_model_path;
std::string g_loaded_path;   // readable without waiting for a running generation
std::atomic<bool> g_cancel{false};

void throw_java(JNIEnv *env, const char *message) {
    jclass clazz = env->FindClass("java/lang/IllegalStateException");
    if (clazz != nullptr) env->ThrowNew(clazz, message);
}

std::string utf8(JNIEnv *env, jstring value) {
    const char *chars = env->GetStringUTFChars(value, nullptr);
    std::string result = chars == nullptr ? "" : std::string(chars);
    if (chars != nullptr) env->ReleaseStringUTFChars(value, chars);
    return result;
}

void unload_model() {
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
    g_model_path.clear();
    std::lock_guard<std::mutex> lock(g_state_mutex);
    g_loaded_path.clear();
}

int thread_count() {
    const unsigned int cores = std::thread::hardware_concurrency();
    if (cores == 0) return 4;
    return static_cast<int>(std::min<unsigned int>(6, std::max<unsigned int>(2, cores)));
}
} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_screenanswer_LlamaEngine_nativeLoad(
        JNIEnv *env, jobject, jstring path) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_cancel.store(false);
    const std::string model_path = utf8(env, path);
    if (model_path.empty()) {
        throw_java(env, "模型路径为空");
        return JNI_FALSE;
    }
    if (g_model != nullptr && model_path == g_model_path) return JNI_TRUE;

    unload_model();
    llama_backend_init();
    llama_model_params params = llama_model_default_params();
    params.n_gpu_layers = 0;
    g_model = llama_model_load_from_file(model_path.c_str(), params);
    if (g_model == nullptr) {
        throw_java(env, "无法加载 GGUF 模型，请检查文件完整性和内存");
        return JNI_FALSE;
    }
    g_model_path = model_path;
    {
        std::lock_guard<std::mutex> state_lock(g_state_mutex);
        g_loaded_path = model_path;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_screenanswer_LlamaEngine_nativeLoadedPath(JNIEnv *env, jobject) {
    std::lock_guard<std::mutex> lock(g_state_mutex);
    return env->NewStringUTF(g_loaded_path.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_screenanswer_LlamaEngine_nativeGenerate(
        JNIEnv *env, jobject, jstring prompt, jint max_tokens) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_model == nullptr) {
        throw_java(env, "模型尚未加载");
        return nullptr;
    }
    const std::string prompt_text = utf8(env, prompt);
    std::string input = prompt_text;
    const char *chat_template = llama_model_chat_template(g_model, nullptr);
    if (chat_template != nullptr) {
        const llama_chat_message message{"user", prompt_text.c_str()};
        const int required = llama_chat_apply_template(chat_template, &message, 1, true, nullptr, 0);
        if (required > 0) {
            std::vector<char> formatted(required + 1, '\0');
            const int written = llama_chat_apply_template(
                    chat_template, &message, 1, true, formatted.data(), formatted.size());
            if (written > 0) input.assign(formatted.data(), written);
        }
    }
    const llama_vocab *vocab = llama_model_get_vocab(g_model);
    if (vocab == nullptr) {
        throw_java(env, "模型词表不可用");
        return nullptr;
    }

    int count = -llama_tokenize(vocab, input.c_str(), input.size(), nullptr, 0, true, true);
    if (count <= 0 || count > 1500) {
        throw_java(env, "输入题目或候选内容过长");
        return nullptr;
    }
    std::vector<llama_token> tokens(count);
    if (llama_tokenize(vocab, input.c_str(), input.size(), tokens.data(), count, true, true) < 0) {
        throw_java(env, "题目分词失败");
        return nullptr;
    }

    llama_context_params context_params = llama_context_default_params();
    context_params.n_ctx = 2048;
    context_params.n_batch = 2048;
    context_params.n_ubatch = 512;
    context_params.n_threads = thread_count();
    context_params.n_threads_batch = thread_count();
    llama_context *context = llama_init_from_model(g_model, context_params);
    if (context == nullptr) {
        throw_java(env, "创建推理上下文失败，可能是内存不足");
        return nullptr;
    }

    llama_sampler *sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (sampler == nullptr) {
        llama_free(context);
        throw_java(env, "创建采样器失败");
        return nullptr;
    }
    llama_sampler_chain_add(sampler, llama_sampler_init_greedy());

    std::string output;
    bool failed = false;
    llama_batch batch = llama_batch_get_one(tokens.data(), count);
    const int limit = max_tokens > 0 ? max_tokens : 256;

    for (int generated = 0; generated < limit && !g_cancel.load(); ++generated) {
        if (llama_decode(context, batch) != 0) {
            failed = true;
            break;
        }
        llama_batch_free(batch);
        const llama_token token = llama_sampler_sample(sampler, context, -1);
        if (llama_vocab_is_eog(vocab, token)) {
            batch = llama_batch_get_one(tokens.data(), 0);
            break;
        }
        char piece[256];
        const int size = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, true);
        if (size < 0) {
            failed = true;
            batch = llama_batch_get_one(tokens.data(), 0);
            break;
        }
        output.append(piece, size);
        if (output.size() > 12000) {
            batch = llama_batch_get_one(tokens.data(), 0);
            break;
        }

        llama_token next = token;
        batch = llama_batch_get_one(&next, 1);
    }

    llama_batch_free(batch);
    llama_sampler_free(sampler);
    llama_free(context);
    if (g_cancel.load()) {
        throw_java(env, "推理已取消");
        return nullptr;
    }
    if (failed) {
        throw_java(env, "本地推理失败");
        return nullptr;
    }
    return env->NewStringUTF(output.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_screenanswer_LlamaEngine_nativeCancel(JNIEnv *, jobject) {
    g_cancel.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_screenanswer_LlamaEngine_nativeClose(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    unload_model();
}
