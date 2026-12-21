package com.example.screenanswer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var bank: QuestionBank
    private lateinit var statusView: TextView
    private lateinit var emptyView: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var searchView: EditText
    private lateinit var answerEngine: AnswerEngine
    private lateinit var modelManager: ModelManager
    private lateinit var appSettings: AppSettings
    private val modelExecutor = Executors.newSingleThreadExecutor()
    private var recognizer: TextRecognizer? = null
    private var queryDialog: AlertDialog? = null
    @Volatile private var activeQueryRequestId = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bank = QuestionBank(this)
        answerEngine = AnswerEngine(this, bank)
        modelManager = ModelManager(this)
        appSettings = AppSettings(this)
        statusView = findViewById(R.id.tv_status)
        emptyView = findViewById(R.id.tv_empty)
        listContainer = findViewById(R.id.list_container)
        searchView = findViewById(R.id.et_search)

        findViewById<Button>(R.id.btn_start).setOnClickListener { startCaptureFlow() }
        findViewById<Button>(R.id.btn_import).setOnClickListener { pickImport() }
        findViewById<Button>(R.id.btn_clear).setOnClickListener { confirmClear() }
        findViewById<Button>(R.id.btn_gallery).setOnClickListener { pickImage() }
        findViewById<Button>(R.id.btn_paste).setOnClickListener { showPasteDialog() }
        findViewById<Button>(R.id.btn_model_import).setOnClickListener { pickModel() }
        findViewById<Button>(R.id.btn_model_download).setOnClickListener { showModelDownloadDialog() }
        findViewById<Button>(R.id.btn_model_delete).setOnClickListener { deleteModel() }
        findViewById<Button>(R.id.btn_api_settings).setOnClickListener { showApiSettings() }
        renderModelStatus()

        searchView.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                renderList()
            }
        })

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 20)
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("请先授予悬浮窗权限")
            openOverlaySettings()
        }
        renderAll()
    }

    override fun onDestroy() {
        activeQueryRequestId = ""
        queryDialog?.dismiss()
        queryDialog = null
        answerEngine.close()
        modelExecutor.shutdownNow()
        recognizer?.close()
        recognizer = null
        super.onDestroy()
    }

    private fun ocrClient(): TextRecognizer =
        recognizer ?: TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            .also { recognizer = it }

    private fun renderModelStatus() {
        findViewById<TextView>(R.id.tv_model).text = modelManager.modelStatus() +
            "\n建议内存：1.5B Q4 至少 3GB，4GB 以上更稳妥。"
    }

    private fun pickModel() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(Intent.createChooser(intent, "选择 GGUF 模型"), REQUEST_MODEL)
    }

    private fun showModelDownloadDialog() {
        val input = EditText(this).apply {
            setText(ModelManager.DEFAULT_MODEL_URL)
            setSelection(text.length)
            hint = "https://.../model.gguf"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(TextView(this@MainActivity).apply {
                text = "默认 Qwen2.5-1.5B-Instruct Q4_K_M，约 1.04GB。下载只在此手动操作后发起。"
                setTextSize(12f)
                setPadding(0, 0, 0, dp(8))
            })
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("下载本地模型")
            .setView(box)
            .setPositiveButton("开始下载") { _, _ ->
                val url = input.text.toString()
                findViewById<TextView>(R.id.tv_model).text = "准备下载模型…"
                modelExecutor.execute {
                    try {
                        val file = modelManager.downloadModel(url) { downloaded, total ->
                            runOnUiThread {
                                val progress = if (total > 0) {
                                    "${(downloaded * 100 / total).toInt()}%"
                                } else {
                                    ModelManager.formatSize(downloaded)
                                }
                                findViewById<TextView>(R.id.tv_model).text = "模型下载中：$progress"
                            }
                        }
                        runOnUiThread {
                            renderModelStatus()
                            toast("模型已导入：${file.name}")
                        }
                    } catch (error: Exception) {
                        runOnUiThread {
                            renderModelStatus()
                            toast(error.message ?: "模型下载失败")
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun importModel(uri: Uri) {
        val name = queryDisplayName(uri) ?: "local-model.gguf"
        modelExecutor.execute {
            try {
                val file = modelManager.importModel(uri, name)
                runOnUiThread {
                    renderModelStatus()
                    toast("模型已导入：${file.name}")
                }
            } catch (error: Exception) {
                runOnUiThread { toast(error.message ?: "模型导入失败") }
            }
        }
    }

    private fun deleteModel() {
        if (modelManager.selectedModel() == null) return
        AlertDialog.Builder(this)
            .setTitle("删除本地模型")
            .setMessage("只删除模型文件，不影响题库和修改过的答案。")
            .setPositiveButton("删除") { _, _ ->
                modelManager.clearSelectedModel()
                renderModelStatus()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showApiSettings() {
        val enabled = CheckBox(this).apply {
            text = "本地推理失败后允许调用 OpenAI 兼容 API（默认关闭）"
            isChecked = appSettings.apiEnabled
        }
        val baseUrl = EditText(this).apply {
            hint = "API Base URL"
            setText(appSettings.apiBaseUrl)
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        val key = EditText(this).apply {
            hint = "API Key（可留空）"
            setText(appSettings.apiKey)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val model = EditText(this).apply {
            hint = "模型名，例如 gpt-4o-mini"
            setText(appSettings.apiModel)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(enabled)
            addView(baseUrl)
            addView(key)
            addView(model)
        }
        AlertDialog.Builder(this)
            .setTitle("可选 API 设置")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                appSettings.apiEnabled = enabled.isChecked
                appSettings.apiBaseUrl = baseUrl.text.toString()
                appSettings.apiKey = key.text.toString()
                appSettings.apiModel = model.text.toString()
                toast(if (enabled.isChecked) "已开启 API 兜底" else "已关闭 API，保持本地推理")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renderAll() {
        if (bank.isEmpty()) {
            statusView.text = "题库为空\n请先导入 CSV / TXT 题库，未导入前不会给出任何答案。"
        } else {
            val time = if (bank.importedAt() > 0) {
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(bank.importedAt()))
            } else {
                "未知"
            }
            val name = bank.fileName().ifBlank { "已导入的题库" }
            statusView.text = "当前题库：${bank.size()} 道\n文件：$name\n导入时间：$time"
        }
        emptyView.visibility = if (bank.isEmpty()) View.VISIBLE else View.GONE
        renderList()
    }

    private fun renderList() {
        listContainer.removeAllViews()
        if (bank.isEmpty()) return
        val query = searchView.text.toString().trim()
        val source = bank.all()
        var shown = 0
        source.forEachIndexed { index, question ->
            if (query.isNotEmpty() &&
                !question.question.contains(query, true) &&
                !question.answer.contains(query, true) &&
                !question.options.any { it.contains(query, true) }
            ) {
                return@forEachIndexed
            }
            shown++
            listContainer.addView(buildRow(index + 1, question))
        }
        if (shown == 0) {
            listContainer.addView(TextView(this).apply {
                text = "没有匹配的题目"
                setTextColor(Color.parseColor("#999999"))
                setTextSize(13f)
                gravity = Gravity.CENTER
                setPadding(0, dp(20), 0, dp(20))
            })
        }
    }

    private fun buildRow(number: Int, question: Question): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 12)
            setPadding(dp(14), dp(12), dp(14), dp(10))
        }
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        params.bottomMargin = dp(8)
        row.layoutParams = params

        row.addView(TextView(this).apply {
            text = "$number. [${typeName(question.type)}]"
            setTextColor(Color.parseColor("#888888"))
            setTextSize(12f)
        })
        row.addView(TextView(this).apply {
            text = question.question
            setTextColor(Color.parseColor("#111111"))
            setTextSize(15f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(5), 0, dp(4))
        })
        question.options.forEachIndexed { index, option ->
            val letter = ('A' + index).toString()
            row.addView(TextView(this).apply {
                text = "$letter. $option"
                setTextSize(14f)
                setTextColor(
                    if (question.answer.contains(letter)) {
                        Color.parseColor("#137333")
                    } else {
                        Color.parseColor("#444444")
                    }
                )
                setPadding(0, dp(2), 0, dp(2))
            })
        }
        row.addView(TextView(this).apply {
            text = "答案：${question.answer}"
            setTextColor(Color.parseColor("#137333"))
            setTextSize(14f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(7), 0, 0)
        })
        if (question.keywords.isNotEmpty()) {
            row.addView(TextView(this).apply {
                text = "考点：${question.keywords.joinToString("、")}"
                setTextColor(Color.parseColor("#888888"))
                setTextSize(12f)
                setPadding(0, dp(4), 0, 0)
            })
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(6), 0, 0)
        }
        actions.addView(TextView(this).apply {
            text = "改答案"
            setTextSize(13f)
            setTextColor(Color.parseColor("#137333"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener { editAnswer(question) }
        })
        actions.addView(TextView(this).apply {
            text = "删除"
            setTextSize(13f)
            setTextColor(Color.parseColor("#C5221F"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener { confirmDelete(question) }
        })
        row.addView(actions)
        return row
    }

    private fun confirmDelete(question: Question) {
        AlertDialog.Builder(this)
            .setTitle("删除题目")
            .setMessage(question.question)
            .setPositiveButton("删除") { _, _ ->
                bank.delete(question)
                renderAll()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmClear() {
        if (bank.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("清空题库")
            .setMessage("将删除全部 ${bank.size()} 道题，且不可恢复。")
            .setPositiveButton("清空") { _, _ ->
                bank.clear()
                renderAll()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun editAnswer(question: Question) {
        val input = EditText(this).apply {
            setText(question.answer)
            setSelection(question.answer.length)
            hint = "单选/多选填字母，填空填文字"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("修改答案")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                if (bank.setAnswer(question, input.text.toString())) {
                    renderAll()
                } else {
                    toast("答案无效")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startCaptureFlow() {
        if (!Settings.canDrawOverlays(this)) {
            toast("需要悬浮窗权限才能显示悬浮球")
            openOverlaySettings()
            return
        }
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_PROJECTION)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQUEST_PROJECTION -> {
                if (resultCode == RESULT_OK && data != null) {
                    val intent = Intent(this, CaptureService::class.java).apply {
                        action = CaptureService.ACTION_START
                        putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                        putExtra(CaptureService.EXTRA_DATA, data)
                    }
                    startForegroundService(intent)
                    statusView.text = "题库：${bank.size()} 道\n悬浮按钮运行中，点击右侧相机按钮刷新答案。"
                } else {
                    toast("未授权屏幕共享")
                }
            }

            REQUEST_GALLERY -> {
                if (resultCode == RESULT_OK && data?.data != null) {
                    recognizeImage(data.data!!)
                }
            }

            REQUEST_IMPORT -> {
                if (resultCode == RESULT_OK && data?.data != null) {
                    importFile(data.data!!)
                }
            }

            REQUEST_MODEL -> {
                if (resultCode == RESULT_OK && data?.data != null) {
                    importModel(data.data!!)
                }
            }
        }
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun pickImport() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "application/octet-stream")
            )
        }
        startActivityForResult(Intent.createChooser(intent, "选择题库文件"), REQUEST_IMPORT)
    }

    private fun importFile(uri: Uri) {
        val name = queryDisplayName(uri) ?: "题库文件"
        val text = try {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        } catch (e: Exception) {
            null
        }
        if (text == null) {
            toast("读取题库失败")
            return
        }
        val result = bank.importText(text, name)
        renderAll()
        AlertDialog.Builder(this)
            .setTitle("导入完成")
            .setMessage(
                "成功：${result.success} 题\n跳过：${result.skipped} 行\n当前题库：${result.total} 题"
            )
            .setPositiveButton("好", null)
            .show()
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
    }

    private fun pickImage() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(Intent.createChooser(intent, "选择截图"), REQUEST_GALLERY)
    }

    private fun recognizeImage(uri: Uri) {
        val image = try {
            InputImage.fromFilePath(this, uri)
        } catch (e: Exception) {
            toast("读取图片失败")
            return
        }
        ocrClient().process(image)
            .addOnSuccessListener { result ->
                val text = result.text
                if (text.isBlank()) toast("未识别到文字") else startQuery(text)
            }
            .addOnFailureListener { toast("识别失败") }
    }

    private fun showPasteDialog() {
        val input = EditText(this).apply {
            hint = "粘贴题目文字，可包含选项"
            gravity = Gravity.TOP or Gravity.START
            minLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(160)))
        }
        AlertDialog.Builder(this)
            .setTitle("粘贴文字查题")
            .setView(box)
            .setPositiveButton("查题") { _, _ ->
                val text = input.text.toString()
                if (text.isBlank()) toast("请输入题目文字") else startQuery(text)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startQuery(ocrText: String) {
        if (bank.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("题库为空")
                .setMessage("请先在 App 内导入题库。")
                .setPositiveButton("去导入") { _, _ -> pickImport() }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        queryDialog?.dismiss()
        val progress = AlertDialog.Builder(this)
            .setTitle("查题中")
            .setMessage("正在进行本地规则匹配…")
            .setNegativeButton("取消") { _, _ ->
                activeQueryRequestId = ""
                answerEngine.cancel()
                statusView.text = "已取消本次查题，旧结果已清空。"
            }
            .create()
        progress.setOnCancelListener {
            activeQueryRequestId = ""
            answerEngine.cancel()
            statusView.text = "已取消本次查题，旧结果已清空。"
        }
        queryDialog = progress
        progress.show()
        activeQueryRequestId = answerEngine.analyze(ocrText, object : AnswerEngine.Callback {
            override fun onStage(requestId: String, stage: String) {
                if (requestId != activeQueryRequestId) return
                statusView.text = "查题中：$stage\nrequestId：$requestId"
                if (progress.isShowing) progress.setMessage("$stage\nrequestId：$requestId")
            }

            override fun onResult(requestId: String, result: AnalysisResult) {
                if (requestId != activeQueryRequestId) return
                activeQueryRequestId = ""
                progress.dismiss()
                if (queryDialog === progress) queryDialog = null
                showResultDialog(result)
            }
        })
    }

    private fun showResultDialog(analysis: AnalysisResult) {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }

        if (analysis.status == MatchStatus.NONE || analysis.status == MatchStatus.EMPTY) {
            body.addView(TextView(this).apply {
                text = buildString {
                    append("未匹配到题库，请重拍或手动输入。")
                    if (analysis.detail.isNotBlank()) append("\n\n").append(analysis.detail)
                    if (analysis.debug.isNotBlank()) append("\n\n").append(analysis.debug)
                }
                textSize = 15f
                setTextColor(Color.parseColor("#444444"))
                setLineSpacing(dp(4).toFloat(), 1f)
            })
            AlertDialog.Builder(this)
                .setTitle("查题结果")
                .setView(scroll(body))
                .setPositiveButton("关闭", null)
                .show()
            return
        }

        if (analysis.status == MatchStatus.UNCERTAIN) {
            body.addView(TextView(this).apply {
                text = "匹配不确定，请核对以下候选："
                textSize = 15f
                setTextColor(Color.parseColor("#C5221F"))
                setPadding(0, 0, 0, dp(8))
            })
            analysis.candidates.forEach { candidate ->
                body.addView(TextView(this).apply {
                    text = "#${candidate.number} ${candidate.question.question}\n得分 ${(candidate.score * 100).toInt()}%"
                    textSize = 14f
                    setTextColor(Color.parseColor("#444444"))
                    setLineSpacing(dp(3).toFloat(), 1f)
                    setPadding(0, dp(6), 0, dp(6))
                })
            }
            if (analysis.detail.isNotBlank()) {
                body.addView(TextView(this).apply {
                    text = analysis.detail
                    textSize = 13f
                    setTextColor(Color.parseColor("#555555"))
                    setPadding(0, dp(8), 0, 0)
                })
            }
            if (analysis.debug.isNotBlank()) {
                body.addView(TextView(this).apply {
                    text = analysis.debug
                    textSize = 12f
                    setTextColor(Color.parseColor("#888888"))
                    setPadding(0, dp(6), 0, 0)
                })
            }
            AlertDialog.Builder(this)
                .setTitle("匹配不确定")
                .setView(scroll(body))
                .setPositiveButton("关闭", null)
                .show()
            return
        }

        val question = analysis.matched ?: return
        body.addView(TextView(this).apply {
            text = question.question
            textSize = 18f
            setTextColor(Color.BLACK)
            setLineSpacing(dp(4).toFloat(), 1f)
        })
        body.addView(TextView(this).apply {
            text = "答案：${analysis.answer}"
            textSize = 17f
            setTextColor(Color.parseColor("#137333"))
            setPadding(0, dp(10), 0, 0)
        })
        if (analysis.detail.isNotBlank()) {
            body.addView(TextView(this).apply {
                text = analysis.detail
                textSize = 13f
                setTextColor(Color.parseColor("#555555"))
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(0, dp(10), 0, 0)
            })
        }

        AlertDialog.Builder(this)
            .setTitle(
                "匹配度 ${((analysis.candidates.firstOrNull()?.score ?: 0.0) * 100).toInt()}% · " +
                    typeName(question.type)
            )
            .setView(scroll(body))
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun scroll(child: LinearLayout): ScrollView = ScrollView(this).apply {
        addView(child)
    }

    private fun typeName(type: String): String = when (type) {
        "single" -> "单选题"
        "multiple" -> "多选题"
        else -> "填空题"
    }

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
        private const val REQUEST_PROJECTION = 10
        private const val REQUEST_GALLERY = 11
        private const val REQUEST_IMPORT = 12
        private const val REQUEST_MODEL = 13
    }
}
