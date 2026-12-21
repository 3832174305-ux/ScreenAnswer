package com.example.screenanswer

import java.io.File

/** Small JNI facade around llama.cpp. The model is loaded once per path. */
class LlamaEngine {
    private external fun nativeLoad(path: String): Boolean
    private external fun nativeGenerate(prompt: String, maxTokens: Int): String
    private external fun nativeCancel()
    private external fun nativeClose()

    @Synchronized
    fun generate(model: File, prompt: String, maxTokens: Int = 256): String {
        if (!model.isFile || model.length() < 1024 * 1024) {
            throw IllegalStateException("GGUF 模型文件不存在或不完整")
        }
        check(nativeLoad(model.absolutePath)) { "模型加载失败" }
        return nativeGenerate(prompt, maxTokens).trim()
    }

    fun cancel() = nativeCancel()

    fun close() = nativeClose()

    companion object {
        init {
            System.loadLibrary("screenanswer_llm")
        }
    }
}
