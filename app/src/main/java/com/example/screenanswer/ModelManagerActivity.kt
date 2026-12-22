package com.example.screenanswer

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/** Lists every local GGUF model and lets the user switch, rename or delete them. */
class ModelManagerActivity : Activity() {

    private lateinit var modelManager: ModelManager
    private lateinit var appSettings: AppSettings
    private lateinit var totalView: TextView
    private lateinit var emptyView: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var perfMode: CheckBox
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_model_manager)

        modelManager = ModelManager(this)
        appSettings = AppSettings(this)
        totalView = findViewById(R.id.tv_model_total)
        emptyView = findViewById(R.id.tv_model_empty)
        listContainer = findViewById(R.id.model_list)
        perfMode = findViewById(R.id.cb_perf_mode)

        perfMode.isChecked = appSettings.perfMode
        perfMode.setOnCheckedChangeListener { _, checked ->
            appSettings.perfMode = checked
            toast(if (checked) "性能模式：模型常驻内存" else "已改为按需加载，闲置后释放模型")
            render()
        }

        findViewById<Button>(R.id.btn_import_model).setOnClickListener { pickModel() }
        findViewById<Button>(R.id.btn_download_model).setOnClickListener { showDownloadDialog() }
        findViewById<Button>(R.id.btn_clean_unused).setOnClickListener { confirmCleanUnused() }

        render()
        executor.execute {
            modelManager.cleanupTempFiles()
            main.post { render() }
        }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun render() {
        val models = modelManager.models()
        val total = models.sumOf { it.size }
        val current = models.firstOrNull { it.selected }
        totalView.text = buildString {
            append("共 ${models.size} 个模型，占用 ${ModelManager.formatSize(total)}\n")
            if (current == null) {
                append("尚未选择当前模型（本地规则匹配仍可用）")
            } else {
                append("当前模型：").append(current.displayName)
            }
            if (LlmRuntime.isGenerating) append("\n正在推理中，切换/删除会在推理结束后生效")
        }
        emptyView.visibility = if (models.isEmpty()) View.VISIBLE else View.GONE
        listContainer.removeAllViews()
        models.forEach { model -> listContainer.addView(buildRow(model)) }
    }

    private fun buildRow(model: LocalModel): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 12)
            setPadding(dp(14), dp(12), dp(14), dp(8))
        }
        row.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = model.displayName
            setTextColor(Color.parseColor("#111111"))
            setTextSize(16f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (model.selected) {
            header.addView(TextView(this).apply {
                text = "当前使用"
                setTextColor(Color.parseColor("#137333"))
                setTextSize(12f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
        }
        row.addView(header)

        row.addView(TextView(this).apply {
            text = model.fileName
            setTextColor(Color.parseColor("#888888"))
            setTextSize(12f)
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(TextView(this).apply {
            text = "${model.quant} · ${model.sizeText()} · ${model.addedText()}"
            setTextColor(Color.parseColor("#666666"))
            setTextSize(12f)
            setPadding(0, dp(2), 0, 0)
        })
        if (model.note.isNotBlank()) {
            row.addView(TextView(this).apply {
                text = "备注：${model.note}"
                setTextColor(Color.parseColor("#666666"))
                setTextSize(12f)
                setPadding(0, dp(2), 0, 0)
            })
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(4), 0, 0)
        }
        actions.addView(actionText(
            if (model.selected) "当前使用中" else "切换为当前模型",
            if (model.selected) "#AAAAAA" else "#137333"
        ) { if (!model.selected) switchTo(model) })
        actions.addView(actionText("删除", "#C5221F") { confirmDelete(model) })
        actions.addView(actionText("重命名/备注", "#1A73E8") { rename(model) })
        row.addView(actions)
        return row
    }

    private fun actionText(label: String, color: String, action: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextSize(13f)
            setTextColor(Color.parseColor(color))
            setPadding(dp(8), dp(8), dp(8), dp(6))
            setOnClickListener { action() }
        }

    private fun switchTo(model: LocalModel) {
        if (LlmRuntime.isGenerating) {
            toast("正在推理，请稍后再切换模型")
            return
        }
        totalView.text = "正在释放旧模型…"
        executor.execute {
            releaseNativeModel()
            val ok = runCatching { modelManager.select(model.fileName) }
            main.post {
                render()
                toast(
                    if (ok.isSuccess) "已切换为 ${model.displayName}，下次查题时按需加载"
                    else ok.exceptionOrNull()?.message ?: "切换失败"
                )
            }
        }
    }

    private fun confirmDelete(model: LocalModel) {
        if (LlmRuntime.isGenerating(modelManager.fileOf(model.fileName).absolutePath)) {
            toast("该模型正在推理中，暂不能删除")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除模型")
            .setMessage(
                "将先卸载 native 内存，再删除 ${model.displayName}（${model.sizeText()}）。\n" +
                    "只删除模型文件，不影响题库和你修改过的答案。"
            )
            .setPositiveButton("删除") { _, _ ->
                totalView.text = "正在卸载并删除…"
                executor.execute {
                    releaseNativeModel()
                    val result = runCatching { modelManager.delete(model.fileName) }
                    main.post {
                        render()
                        toast(
                            if (result.isSuccess) "已删除 ${model.displayName}"
                            else result.exceptionOrNull()?.message ?: "删除失败"
                        )
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun rename(model: LocalModel) {
        val nameInput = EditText(this).apply {
            setText(model.displayName)
            setSelection(text.length)
            hint = "显示名称"
        }
        val noteInput = EditText(this).apply {
            setText(model.note)
            setSelection(text.length)
            hint = "备注（可选，例如：速度快 / 准确率高）"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(nameInput)
            addView(noteInput)
        }
        AlertDialog.Builder(this)
            .setTitle("重命名 / 备注")
            .setMessage("只修改显示名和备注，模型文件名保持不变。")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                modelManager.rename(model.fileName, nameInput.text.toString(), noteInput.text.toString())
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmCleanUnused() {
        val models = modelManager.models()
        val unused = models.filter { !it.selected }
        if (unused.isEmpty()) {
            toast("没有可清理的未使用模型")
            return
        }
        val freed = unused.sumOf { it.size }
        val keep = models.firstOrNull { it.selected }
        AlertDialog.Builder(this)
            .setTitle("清理未使用模型")
            .setMessage(
                "将删除 ${unused.size} 个未使用模型，释放约 ${ModelManager.formatSize(freed)}。" +
                    if (keep != null) "\n保留当前模型：${keep.displayName}" else ""
            )
            .setPositiveButton("清理") { _, _ ->
                executor.execute {
                    val result = runCatching { modelManager.deleteUnused() }
                    main.post {
                        render()
                        result.getOrNull()?.let { (count, bytes) ->
                            toast("已清理 $count 个模型，释放 ${ModelManager.formatSize(bytes)}")
                        } ?: toast(result.exceptionOrNull()?.message ?: "清理失败")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pickModel() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(Intent.createChooser(intent, "选择 GGUF 模型"), REQUEST_MODEL)
    }

    private fun importModel(uri: Uri) {
        val name = queryDisplayName(uri) ?: "local-model.gguf"
        totalView.text = "正在导入模型…（大文件需要一点时间）"
        executor.execute {
            val result = runCatching { modelManager.importModel(uri, name) }
            main.post {
                render()
                result.getOrNull()?.let { model ->
                    toast("已导入 ${model.displayName}（${model.sizeText()}），并设为当前模型")
                } ?: toast(result.exceptionOrNull()?.message ?: "模型导入失败")
            }
        }
    }

    private fun showDownloadDialog() {
        val input = EditText(this).apply {
            setText(ModelManager.DEFAULT_MODEL_URL)
            setSelection(text.length)
            hint = "https://.../model.gguf"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        val hintView = TextView(this).apply {
            text = "默认 Qwen2.5-1.5B-Instruct Q4_K_M，约 1.04GB。\n下载先写入临时文件，完成后再重命名，失败不会影响已有模型。"
            setTextSize(12f)
            setTextColor(Color.parseColor("#666666"))
            setPadding(0, 0, 0, dp(8))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(hintView)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("从 URL 下载模型")
            .setView(box)
            .setPositiveButton("开始下载", null)
            .setNegativeButton("关闭", null)
            .create()

        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positive.setOnClickListener {
                val url = input.text.toString()
                positive.isEnabled = false
                hintView.text = "准备下载…"
                executor.execute {
                    val result = runCatching {
                        modelManager.downloadModel(url) { downloaded, total ->
                            val text = if (total > 0) {
                                "${ModelManager.formatSize(downloaded)} / ${ModelManager.formatSize(total)}（${downloaded * 100 / total}%）"
                            } else {
                                ModelManager.formatSize(downloaded)
                            }
                            main.post { hintView.text = "下载中：$text" }
                        }
                    }
                    main.post {
                        positive.isEnabled = true
                        render()
                        result.getOrNull()?.let { model ->
                            hintView.text = "下载完成：${model.displayName}（${model.sizeText()}）"
                            toast("模型已下载并设为当前模型")
                        } ?: run {
                            hintView.text = "下载失败：${result.exceptionOrNull()?.message ?: "未知错误"}\n临时文件已清理，已有模型不受影响"
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    /** Frees the native model before the file is switched or deleted. */
    private fun releaseNativeModel() {
        runCatching {
            sendBroadcast(Intent(CaptureService.ACTION_RELEASE_MODEL).setPackage(packageName))
        }
        LlmRuntime.unloadAll()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_MODEL && resultCode == RESULT_OK && data?.data != null) {
            importModel(data.data!!)
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val REQUEST_MODEL = 31
    }
}
