package com.example.screenanswer

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Process-wide view of the single native llama.cpp context shared by every engine. */
object LlmRuntime {
    private val generating = AtomicBoolean(false)

    @Volatile
    private var generatingPath: String? = null

    val isGenerating: Boolean get() = generating.get()

    fun isGenerating(path: String): Boolean =
        generating.get() && generatingPath == path

    internal fun enter(path: String) {
        generatingPath = path
        generating.set(true)
    }

    internal fun exit() {
        generating.set(false)
        generatingPath = null
    }

    /** Aborts a running generation and frees the native model so files can be switched/deleted. */
    fun unloadAll() {
        runCatching {
            val engine = LlamaEngine()
            engine.cancel()
            engine.close()
        }
    }
}

/** Small JNI facade around llama.cpp. The native side keeps at most one model loaded. */
class LlamaEngine {
    private external fun nativeLoad(path: String): Boolean
    private external fun nativeGenerate(prompt: String, maxTokens: Int): String
    private external fun nativeCancel()
    private external fun nativeClose()
    private external fun nativeLoadedPath(): String

    /** Absolute path of the model currently held in native memory, or null when unloaded. */
    fun loadedPath(): String? = runCatching {
        nativeLoadedPath().ifBlank { null }
    }.getOrNull()

    @Synchronized
    fun generate(model: File, prompt: String, maxTokens: Int = 256): String {
        if (!model.isFile || model.length() < 1024 * 1024) {
            throw IllegalStateException("GGUF 模型文件不存在或不完整")
        }
        LlmRuntime.enter(model.absolutePath)
        try {
            check(nativeLoad(model.absolutePath)) { "模型加载失败" }
            val output = nativeGenerate(prompt, maxTokens).trim()
            require(output.isNotEmpty()) { "模型没有返回内容" }
            return output
        } finally {
            LlmRuntime.exit()
        }
    }

    fun cancel() = nativeCancel()

    fun close() = nativeClose()

    companion object {
        init {
            System.loadLibrary("screenanswer_llm")
        }
    }
}
