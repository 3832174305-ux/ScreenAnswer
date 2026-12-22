package com.example.screenanswer

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A GGUF model stored in files/models/. Every model keeps its own file name. */
data class LocalModel(
    val fileName: String,
    val displayName: String,
    val size: Long,
    val quant: String,
    val addedAt: Long,
    val note: String,
    val selected: Boolean
) {
    fun sizeText(): String = ModelManager.formatSize(size)

    fun addedText(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(addedAt))
}

/**
 * Keeps every model in its own file inside files/models/ and stores its metadata in an index,
 * so importing or downloading a new model never overwrites an existing one.
 */
class ModelManager(private val context: Context) {
    private data class Entry(
        val fileName: String,
        var displayName: String,
        var size: Long,
        var quant: String,
        val addedAt: Long,
        var note: String
    )

    private val directory = File(context.filesDir, "models").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("llm_settings", Context.MODE_PRIVATE)

    fun models(): List<LocalModel> {
        sync()
        val selected = prefs.getString(KEY_SELECTED, null)
        return loadEntries()
            .map { entry ->
                LocalModel(
                    fileName = entry.fileName,
                    displayName = entry.displayName,
                    size = entry.size,
                    quant = entry.quant,
                    addedAt = entry.addedAt,
                    note = entry.note,
                    selected = entry.fileName == selected
                )
            }
            .sortedWith(compareByDescending<LocalModel> { it.selected }.thenByDescending { it.addedAt })
    }

    /** The model used for inference, or null when the user has not selected one. */
    fun selectedModel(): File? {
        val name = prefs.getString(KEY_SELECTED, null) ?: return null
        val file = File(directory, name)
        return if (file.isFile && file.length() >= MIN_MODEL_BYTES) file else null
    }

    fun totalBytes(): Long = models().sumOf { it.size }

    fun fileOf(fileName: String): File = File(directory, fileName)

    fun modelStatus(): String {
        val all = models()
        if (all.isEmpty()) {
            return "本地模型：未导入（本地规则仍可用）\n模型只在规则未命中时按需加载"
        }
        val total = all.sumOf { it.size }
        val current = all.firstOrNull { it.selected }
        return if (current == null) {
            "本地模型：${all.size} 个，共 ${formatSize(total)}\n尚未选择当前模型"
        } else {
            "当前模型：${current.displayName}\n" +
                "文件：${current.fileName} · ${current.quant} · ${formatSize(current.size)}\n" +
                "共 ${all.size} 个模型，占用 ${formatSize(total)}"
        }
    }

    fun importModel(uri: Uri, sourceName: String): LocalModel {
        sync()
        val cleaned = cleanFileName(sourceName)
        require(cleaned.endsWith(".gguf", true)) { "请选择 .gguf 模型文件" }
        val temp = File(directory, "import-${System.currentTimeMillis()}.part")
        temp.delete()
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("无法读取模型文件")
            input.use { source ->
                FileOutputStream(temp).use { output -> source.copyTo(output, BUFFER_SIZE) }
            }
            requireValidModel(temp)
            return publish(temp, cleaned)
        } catch (error: Exception) {
            temp.delete()
            throw error
        }
    }

    fun downloadModel(urlText: String, onProgress: (Long, Long) -> Unit): LocalModel {
        sync()
        val url = URL(urlText.trim())
        require(url.protocol == "https") { "模型下载只允许 HTTPS" }
        val cleaned = cleanFileName(decodeName(url.path.substringAfterLast('/').ifBlank { "model.gguf" }))
        require(cleaned.endsWith(".gguf", true)) { "下载地址必须以 .gguf 结尾" }
        val temp = File(directory, "download-${System.currentTimeMillis()}.part")
        temp.delete()

        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ScreenAnswer/1.4")
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("模型下载失败：HTTP ${connection.responseCode}")
            }
            val total = connection.contentLengthLong
            if (total > MAX_MODEL_BYTES) throw IllegalStateException("模型文件超过 2GB，未下载")

            val existing = findSameSize(cleaned, total)
            if (existing != null) {
                select(existing.fileName)
                return models().first { it.fileName == existing.fileName }
            }

            connection.inputStream.use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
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
                        if (now - lastUpdate > 400) {
                            onProgress(downloaded, total)
                            lastUpdate = now
                        }
                    }
                    output.fd.sync()
                    onProgress(downloaded, total)
                }
            }
            requireValidModel(temp)
            return publish(temp, cleaned)
        } catch (error: Exception) {
            temp.delete()
            throw error
        } finally {
            connection.disconnect()
        }
    }

    fun select(fileName: String) {
        require(File(directory, fileName).isFile) { "模型文件不存在" }
        prefs.edit().putString(KEY_SELECTED, fileName).apply()
    }

    fun clearSelection() {
        prefs.edit().remove(KEY_SELECTED).apply()
    }

    fun rename(fileName: String, displayName: String, note: String) {
        val entries = loadEntries()
        val entry = entries.firstOrNull { it.fileName == fileName } ?: return
        entry.displayName = displayName.trim().ifBlank { displayNameOf(fileName) }
        entry.note = note.trim()
        saveEntries(entries)
    }

    /** Deletes one model file. Callers must unload native memory first when it is in use. */
    fun delete(fileName: String) {
        val file = File(directory, fileName)
        if (file.exists()) {
            require(file.delete()) { "删除模型文件失败，可能仍被占用" }
        }
        val entries = loadEntries().toMutableList()
        entries.removeAll { it.fileName == fileName }
        saveEntries(entries)
        if (prefs.getString(KEY_SELECTED, null) == fileName) {
            prefs.edit().remove(KEY_SELECTED).apply()
        }
    }

    /** Removes every model except the selected one and returns (count, freed bytes). */
    fun deleteUnused(): Pair<Int, Long> {
        sync()
        val selected = prefs.getString(KEY_SELECTED, null)
        var count = 0
        var freed = 0L
        loadEntries().filter { it.fileName != selected }.forEach { entry ->
            val file = File(directory, entry.fileName)
            val size = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                count++
                freed += size
            }
        }
        if (count > 0) saveEntries(loadEntries().filter { it.fileName == selected })
        return count to freed
    }

    fun cleanupTempFiles(): Long {
        var freed = 0L
        directory.listFiles { file -> file.isFile && file.name.endsWith(".part") }?.forEach { part ->
            val size = part.length()
            if (runCatching { part.delete() }.getOrDefault(false)) freed += size
        }
        return freed
    }

    private fun publish(temp: File, preferredName: String): LocalModel {
        findSameSize(preferredName, temp.length())?.let { same ->
            temp.delete()
            select(same.fileName)
            return models().first { it.fileName == same.fileName }
        }
        val targetName = uniqueName(preferredName)
        val target = File(directory, targetName)
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = false)
            temp.delete()
        }
        val entry = Entry(
            fileName = targetName,
            displayName = displayNameOf(targetName),
            size = target.length(),
            quant = quantOf(targetName),
            addedAt = System.currentTimeMillis(),
            note = ""
        )
        val entries = loadEntries().toMutableList()
        entries.removeAll { it.fileName == targetName }
        entries.add(entry)
        saveEntries(entries)
        prefs.edit().putString(KEY_SELECTED, targetName).apply()
        return models().first { it.fileName == targetName }
    }

    private fun findSameSize(preferredName: String, size: Long): Entry? {
        if (size < MIN_MODEL_BYTES) return null
        return loadEntries().firstOrNull { entry ->
            entry.fileName.equals(preferredName, true) &&
                File(directory, entry.fileName).let { it.isFile && it.length() == size }
        }
    }

    private fun uniqueName(preferredName: String): String {
        if (!File(directory, preferredName).exists()) return preferredName
        val stem = preferredName.dropLast(5)
        var index = 2
        while (true) {
            val candidate = "$stem-$index.gguf"
            if (!File(directory, candidate).exists()) return candidate
            index++
        }
    }

    /** Registers already existing .gguf files (for example from 1.3.x) and drops stale entries. */
    private fun sync() {
        val entries = loadEntries()
        var changed = false
        val onDisk = directory.listFiles { file ->
            file.isFile && file.name.endsWith(".gguf", true)
        }?.associateBy { it.name } ?: emptyMap()

        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val file = onDisk[entry.fileName]
            if (file == null) {
                iterator.remove()
                changed = true
            } else if (file.length() != entry.size) {
                entry.size = file.length()
                changed = true
            }
        }

        val known = entries.map { it.fileName }.toSet()
        onDisk.values.filter { it.name !in known }.forEach { file ->
            entries.add(
                Entry(
                    fileName = file.name,
                    displayName = displayNameOf(file.name),
                    size = file.length(),
                    quant = quantOf(file.name),
                    addedAt = file.lastModified(),
                    note = ""
                )
            )
            changed = true
        }
        if (changed) saveEntries(entries)

        val selected = prefs.getString(KEY_SELECTED, null)
        if (selected != null && entries.none { it.fileName == selected }) {
            prefs.edit().remove(KEY_SELECTED).apply()
        }
    }

    private fun loadEntries(): MutableList<Entry> {
        val raw = prefs.getString(KEY_INDEX, null) ?: return mutableListOf()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val json = array.optJSONObject(index) ?: return@mapNotNull null
                val fileName = json.optString("file").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Entry(
                    fileName = fileName,
                    displayName = json.optString("name").ifBlank { displayNameOf(fileName) },
                    size = json.optLong("size"),
                    quant = json.optString("quant").ifBlank { quantOf(fileName) },
                    addedAt = json.optLong("added"),
                    note = json.optString("note")
                )
            }.toMutableList()
        } catch (error: Exception) {
            mutableListOf()
        }
    }

    private fun saveEntries(entries: List<Entry>) {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(JSONObject().apply {
                put("file", entry.fileName)
                put("name", entry.displayName)
                put("size", entry.size)
                put("quant", entry.quant)
                put("added", entry.addedAt)
                put("note", entry.note)
            })
        }
        prefs.edit().putString(KEY_INDEX, array.toString()).apply()
    }

    private fun requireValidModel(file: File) {
        require(file.length() >= MIN_MODEL_BYTES) { "模型文件过小或下载不完整" }
        require(file.length() < MAX_MODEL_BYTES) { "模型文件必须小于 2GB" }
        val magic = file.inputStream().use { input -> ByteArray(4).also { input.read(it) } }
        require(magic.contentEquals(GGUF_MAGIC)) {
            "文件头不是 GGUF，请选择完整模型文件"
        }
    }

    companion object {
        private const val KEY_SELECTED = "selected_model"
        private const val KEY_INDEX = "model_index"
        private const val MIN_MODEL_BYTES = 1024 * 1024
        private const val MAX_MODEL_BYTES = 2L * 1024 * 1024 * 1024
        private const val BUFFER_SIZE = 256 * 1024
        private val GGUF_MAGIC = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())
        private val QUANT_REGEX = Regex("(?i)(iq\\d+(_[a-z0-9]+)*|q\\d+(_[a-z0-9]+)*|bf16|f16|f32)")
        private val ILLEGAL_CHARS = Regex("[\\\\/:*?\"<>|\\s]+")

        const val DEFAULT_MODEL_URL =
            "https://github.com/3832174305-ux/ScreenAnswer/releases/download/v1.3.0/qwen2.5-1.5b-instruct-q4_k_m.gguf"

        fun formatSize(bytes: Long): String {
            val mib = bytes / 1024.0 / 1024.0
            return if (mib >= 1024) "%.2f GB".format(mib / 1024.0) else "%.0f MB".format(mib)
        }

        fun cleanFileName(name: String): String {
            val trimmed = name.substringAfterLast('/').substringAfterLast('\\').trim()
            val normalized = trimmed.replace(ILLEGAL_CHARS, "-").trim('-', '.')
            val safe = normalized.ifBlank { "model.gguf" }
            if (safe.endsWith(".gguf", true)) return safe
            return "$safe.gguf"
        }

        fun displayNameOf(fileName: String): String =
            fileName.removeSuffix(".gguf").removeSuffix(".GGUF").ifBlank { fileName }

        fun quantOf(fileName: String): String =
            QUANT_REGEX.find(fileName)?.value?.uppercase(Locale.ROOT) ?: "未知"

        private fun decodeName(name: String): String =
            runCatching { java.net.URLDecoder.decode(name, "UTF-8") }.getOrDefault(name)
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

    /** Performance mode keeps the GGUF model resident instead of releasing it when idle. */
    var perfMode: Boolean
        get() = prefs.getBoolean("perf_mode", false)
        set(value) = prefs.edit().putBoolean("perf_mode", value).apply()
}
