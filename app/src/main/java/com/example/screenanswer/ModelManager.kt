package com.example.screenanswer

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class ModelManager(private val context: Context) {
    private val directory = File(context.filesDir, "models").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("llm_settings", Context.MODE_PRIVATE)

    fun selectedModel(): File? {
        val selected = prefs.getString("selected_model", null)
        if (selected != null) {
            val file = File(directory, selected)
            if (file.isFile && file.length() > 1024 * 1024) return file
        }
        return directory.listFiles { file ->
            file.isFile && file.name.endsWith(".gguf", true) && file.length() > 1024 * 1024
        }?.maxByOrNull { it.lastModified() }
    }

    fun modelStatus(): String {
        val model = selectedModel()
        return if (model == null) {
            "未导入本地模型（本地规则仍可用）"
        } else {
            "本地模型：${model.name}\n大小：${formatSize(model.length())}\n路径：${model.parentFile?.name}/${model.name}"
        }
    }

    fun importModel(uri: Uri, displayName: String): File {
        val name = displayName.substringAfterLast('/').ifBlank { "local-model.gguf" }
        require(name.endsWith(".gguf", true)) { "请选择 .gguf 模型文件" }
        val target = File(directory, name)
        val temp = File(directory, "$name.part")
        temp.delete()
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(temp).use { output -> input.copyTo(output) }
        } ?: throw IllegalStateException("无法读取模型文件")
        try {
            requireValidModel(temp)
        } catch (error: Exception) {
            temp.delete()
            throw error
        }
        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
        prefs.edit().putString("selected_model", target.name).apply()
        return target
    }

    fun downloadModel(urlText: String, onProgress: (Long, Long) -> Unit): File {
        val url = URL(urlText.trim())
        require(url.protocol == "https") { "模型下载只允许 HTTPS" }
        val name = url.path.substringAfterLast('/').ifBlank { "qwen-model.gguf" }
        require(name.endsWith(".gguf", true)) { "下载地址必须以 .gguf 结尾" }
        val target = File(directory, name)
        val temp = File(directory, "$name.part")
        temp.delete()

        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ScreenAnswer/1.3")
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("模型下载失败：HTTP ${connection.responseCode}")
            }
            val total = connection.contentLengthLong
            require(total < MAX_MODEL_BYTES) { "模型文件超过 2GB，未下载" }
            connection.inputStream.use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var downloaded = 0L
                    var lastUpdate = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        downloaded += count
                        if (total > 0 && downloaded > total + 1024 * 1024) {
                            throw IllegalStateException("模型下载大小异常")
                        }
                        if (downloaded >= MAX_MODEL_BYTES) {
                            throw IllegalStateException("模型文件超过 2GB，已停止下载")
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastUpdate > 500) {
                            onProgress(downloaded, total)
                            lastUpdate = now
                        }
                    }
                    output.fd.sync()
                }
            }
            requireValidModel(temp)
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            prefs.edit().putString("selected_model", target.name).apply()
            return target
        } catch (error: Exception) {
            temp.delete()
            throw error
        } finally {
            connection.disconnect()
        }
    }

    fun clearSelectedModel() {
        selectedModel()?.delete()
        prefs.edit().remove("selected_model").apply()
    }

    private fun requireValidModel(file: File) {
        require(file.length() >= 1024 * 1024) { "模型文件过小或下载不完整" }
        require(file.length() < MAX_MODEL_BYTES) { "模型文件必须小于 2GB" }
        val magic = file.inputStream().use { input -> ByteArray(4).also { input.read(it) } }
        require(magic.contentEquals(byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte()))) {
            "文件头不是 GGUF，请选择完整模型文件"
        }
    }

    companion object {
        private const val MAX_MODEL_BYTES = 2L * 1024 * 1024 * 1024
        const val DEFAULT_MODEL_URL =
            "https://github.com/3832174305-ux/ScreenAnswer/releases/download/v1.3.0/qwen2.5-1.5b-instruct-q4_k_m.gguf"

        fun formatSize(bytes: Long): String {
            val mib = bytes / 1024.0 / 1024.0
            return if (mib >= 1024) "%.2f GB".format(mib / 1024.0) else "%.0f MB".format(mib)
        }
    }
}

class AppSettings(context: Context) {
    private val prefs = context.getSharedPreferences("answer_settings", Context.MODE_PRIVATE)

    var apiEnabled: Boolean
        get() = prefs.getBoolean("api_enabled", false)
        set(value) = prefs.edit().putBoolean("api_enabled", value).apply()

    var apiBaseUrl: String
        get() = prefs.getString("api_base_url", "https://api.openai.com/v1") ?: ""
        set(value) = prefs.edit().putString("api_base_url", value.trim()).apply()

    var apiKey: String
        get() = prefs.getString("api_key", "") ?: ""
        set(value) = prefs.edit().putString("api_key", value.trim()).apply()

    var apiModel: String
        get() = prefs.getString("api_model", "gpt-4o-mini") ?: ""
        set(value) = prefs.edit().putString("api_model", value.trim()).apply()
}
