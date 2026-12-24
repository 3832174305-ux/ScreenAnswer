package com.example.screenanswer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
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
import android.widget.HorizontalScrollView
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

class MainActivity : Activity() {

    private lateinit var bank: QuestionBank
    private lateinit var statusView: TextView
    private lateinit var emptyView: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var searchView: EditText
    private lateinit var answerEngine: AnswerEngine
    private lateinit var modelManager: ModelManager
    private lateinit var appSettings: AppSettings
    private val expandedSources = linkedSetOf<String>()
    private val expandedCategories = linkedSetOf<String>()
    private val categoryVisible = HashMap<String, Int>()
    private var typeFilter: String? = null
    private var sourceFilter: String? = null
    private var categoryFilter: String? = null
    private var pendingScrollSource: String? = null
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
        findViewById<Button>(R.id.btn_model_manage).setOnClickListener {
            startActivity(Intent(this, ModelManagerActivity::class.java))
        }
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
        recognizer?.close()
        recognizer = null
        super.onDestroy()
    }

    private fun ocrClient(): TextRecognizer =
        recognizer ?: TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            .also { recognizer = it }

    override fun onResume() {
        super.onResume()
        renderModelStatus()
    }

    private fun renderModelStatus() {
        val mode = if (appSettings.perfMode) {
            "性能模式：开启（模型常驻内存）"
        } else {
            "按需加载：规则未命中时加载，闲置 90 秒自动释放"
        }
        findViewById<TextView>(R.id.tv_model).text = buildString {
            append(modelManager.modelStatus())
            append("\n").append(mode)
            append("\n建议内存：1.5B Q4 至少 3GB，4GB 以上更稳妥。")
        }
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
        ensureDefaultExpansion()
        renderStatus()
        renderList()
    }

    private fun renderStatus() {
        statusView.text = if (bank.isEmpty()) {
            "题库为空\n请先导入 CSV / TXT 题库，未导入前不会给出任何答案。"
        } else {
            val sources = bank.sources()
            val categories = sources.sumOf { it.categories.size }
            "题库：${bank.size()} 题 · ${sources.size} 个来源 · $categories 个分类\n" +
                "点分组展开/收起，长按分组可删除整个来源。"
        }
    }

    private fun ensureDefaultExpansion() {
        if (bank.isEmpty() || expandedSources.isNotEmpty()) return
        val first = bank.sources().firstOrNull() ?: return
        expandedSources.add(first.name)
        first.categories.firstOrNull()?.let { expandedCategories.add(catKey(first.name, it.name)) }
    }

    private fun catKey(source: String, category: String) = "$source\u0000$category"

    private fun renderList() {
        listContainer.removeAllViews()
        emptyView.visibility = if (bank.isEmpty()) View.VISIBLE else View.GONE
        if (bank.isEmpty()) return

        listContainer.addView(buildFilterBar())
        val query = searchView.text.toString().trim()
        val filtered = bank.filter(query, sourceFilter, typeFilter, categoryFilter)
        if (filtered.isEmpty()) {
            listContainer.addView(hintText("没有匹配的题目"))
            return
        }

        val searching = query.isNotEmpty() || typeFilter != null || categoryFilter != null
        val bySource = filtered.groupBy { it.second.source.ifBlank { "未分组题库" } }
        bank.sources().forEach { source ->
            val entries = bySource[source.name] ?: return@forEach
            val expanded = searching || expandedSources.contains(source.name)
            listContainer.addView(buildSourceHeader(source, expanded))
            if (!expanded) return@forEach
            val byCategory = entries.groupBy {
                it.second.category.ifBlank { typeName(it.second.type) }
            }
            source.categories.forEach { category ->
                val items = byCategory[category.name] ?: return@forEach
                val key = catKey(source.name, category.name)
                val categoryExpanded = searching || expandedCategories.contains(key)
                listContainer.addView(
                    buildCategoryHeader(source.name, category.name, items.size, categoryExpanded)
                )
                if (!categoryExpanded) return@forEach
                val limit = if (searching) SEARCH_LIMIT else (categoryVisible[key] ?: PAGE_SIZE)
                items.take(limit).forEach { (number, question) ->
                    listContainer.addView(buildQuestionCard(number, question))
                }
                if (items.size > limit) {
                    listContainer.addView(
                        buildMoreRow(source.name, category.name, items.size - limit)
                    )
                }
            }
        }

        val target = pendingScrollSource
        if (target != null) {
            pendingScrollSource = null
            val header = listContainer.findViewWithTag<View>("source:$target")
            header?.post {
                header.requestRectangleOnScreen(
                    Rect(0, 0, header.width, header.height), false
                )
            }
        }
    }

    private fun buildFilterBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = marginParams(bottom = 4)
        }
        val sourceItems = listOf(
            FilterItem("全部", sourceFilter == null) {
                sourceFilter = null
                categoryFilter = null
                renderList()
            }
        ) + bank.sources().map { source ->
            FilterItem(shorten(source.name), sourceFilter == source.name) {
                sourceFilter = source.name
                categoryFilter = null
                renderList()
            }
        }
        bar.addView(filterRow("来源", sourceItems))
        bar.addView(
            filterRow(
                "题型",
                listOf(
                    FilterItem("全部", typeFilter == null) { typeFilter = null; renderList() },
                    FilterItem("单选", typeFilter == "single") { typeFilter = "single"; renderList() },
                    FilterItem("多选", typeFilter == "multiple") { typeFilter = "multiple"; renderList() },
                    FilterItem("填空", typeFilter == "blank") { typeFilter = "blank"; renderList() }
                )
            )
        )
        val categoryItems = listOf(
            FilterItem("全部", categoryFilter == null) {
                categoryFilter = null
                renderList()
            }
        ) + bank.allCategories().map { category ->
            FilterItem(shorten(category), categoryFilter == category) {
                categoryFilter = category
                renderList()
            }
        }
        bar.addView(filterRow("分类", categoryItems))
        return bar
    }

    private data class FilterItem(val label: String, val selected: Boolean, val onClick: () -> Unit)

    private fun filterRow(label: String, items: List<FilterItem>): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 11f
            setTextColor(Color.parseColor("#888888"))
            width = dp(30)
        })
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        items.forEach { item -> chips.addView(chipView(item)) }
        scroll.addView(chips, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        row.addView(scroll)
        return row
    }

    private fun chipView(item: FilterItem): TextView = TextView(this).apply {
        text = item.label
        textSize = 12f
        setTextColor(Color.parseColor(if (item.selected) "#FFFFFF" else "#444444"))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(13).toFloat()
            setColor(Color.parseColor(if (item.selected) "#137333" else "#FFFFFF"))
            setStroke(dp(1), Color.parseColor("#E3E5E8"))
        }
        setPadding(dp(11), dp(5), dp(11), dp(5))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(6) }
        setOnClickListener { item.onClick() }
    }

    private fun buildSourceHeader(source: BankSource, expanded: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.WHITE, 12)
            setPadding(dp(14), dp(11), dp(12), dp(11))
            layoutParams = marginParams(top = 6, bottom = 6)
            tag = "source:${source.name}"
            setOnClickListener { toggleSource(source.name) }
            setOnLongClickListener { showSourceMenu(source); true }
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = source.name
            setTextColor(Color.parseColor("#111111"))
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        texts.addView(TextView(this).apply {
            text = buildString {
                append("${source.count} 题 · ${source.categories.size} 个分类")
                if (source.importedAt > 0) append(" · ${formatTime(source.importedAt)}")
            }
            setTextColor(Color.parseColor("#888888"))
            textSize = 12f
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(texts)
        row.addView(TextView(this).apply {
            text = if (expanded) "▾" else "▸"
            setTextColor(Color.parseColor("#999999"))
            textSize = 16f
            setPadding(dp(8), 0, 0, 0)
        })
        return row
    }

    private fun buildCategoryHeader(
        source: String,
        category: String,
        count: Int,
        expanded: Boolean
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.parseColor("#EFF1F4"), 8)
            setPadding(dp(22), dp(8), dp(12), dp(8))
            layoutParams = marginParams(bottom = 6)
            setOnClickListener { toggleCategory(source, category) }
            setOnLongClickListener { showCategoryMenu(source, category, count); true }
        }
        row.addView(TextView(this).apply {
            text = category
            setTextColor(Color.parseColor("#333333"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(this).apply {
            text = "$count 题"
            setTextColor(Color.parseColor("#888888"))
            textSize = 12f
        })
        row.addView(TextView(this).apply {
            text = if (expanded) "▾" else "▸"
            setTextColor(Color.parseColor("#999999"))
            textSize = 13f
            setPadding(dp(6), 0, 0, 0)
        })
        return row
    }

    private fun buildQuestionCard(number: Int, question: Question): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 12)
            setPadding(dp(14), dp(12), dp(14), dp(10))
            layoutParams = marginParams(bottom = 8)
        }
        row.addView(TextView(this).apply {
            text = "#$number · ${typeName(question.type)} · " +
                "${question.source.ifBlank { "未分组" }} / ${question.category.ifBlank { "未分类" }}"
            setTextColor(Color.parseColor("#888888"))
            textSize = 11f
        })
        row.addView(TextView(this).apply {
            text = question.question
            setTextColor(Color.parseColor("#111111"))
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(5), 0, dp(4))
        })
        question.options.forEachIndexed { index, option ->
            val letter = ('A' + index).toString()
            row.addView(TextView(this).apply {
                text = "$letter. $option"
                textSize = 14f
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
            text = if (question.type == "blank") {
                "答案：${question.answer}"
            } else {
                val detail = question.answer.toList().joinToString("  ") { letter ->
                    val text = question.options.getOrNull(letter - 'A').orEmpty()
                    if (text.isBlank()) letter.toString() else "$letter. $text"
                }
                "答案：${question.answer}  $detail"
            }
            setTextColor(Color.parseColor("#137333"))
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(7), 0, 0)
        })
        val tagText = (question.tags.ifEmpty { question.keywords }).joinToString("、")
        if (tagText.isNotBlank()) {
            row.addView(TextView(this).apply {
                text = "标签：$tagText"
                setTextColor(Color.parseColor("#999999"))
                textSize = 11f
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
            textSize = 13f
            setTextColor(Color.parseColor("#137333"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener { editAnswer(question) }
        })
        actions.addView(TextView(this).apply {
            text = "删除"
            textSize = 13f
            setTextColor(Color.parseColor("#C5221F"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener { confirmDelete(question) }
        })
        row.addView(actions)
        return row
    }

    private fun buildMoreRow(source: String, category: String, remaining: Int): View =
        TextView(this).apply {
            text = "还有 $remaining 题，点击加载更多"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#137333"))
            background = rounded(Color.WHITE, 10)
            setPadding(0, dp(10), 0, dp(10))
            layoutParams = marginParams(bottom = 8)
            setOnClickListener {
                val key = catKey(source, category)
                categoryVisible[key] = (categoryVisible[key] ?: PAGE_SIZE) + PAGE_SIZE
                renderList()
            }
        }

    private fun hintText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#999999"))
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(0, dp(20), 0, dp(20))
    }

    private fun marginParams(top: Int = 0, bottom: Int = 8): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }

    private fun toggleSource(source: String) {
        if (!expandedSources.remove(source)) {
            expandedSources.add(source)
            val first = bank.sources()
                .firstOrNull { it.name == source }
                ?.categories?.firstOrNull()?.name
            if (first != null && expandedCategories.none { it.startsWith("$source\u0000") }) {
                expandedCategories.add(catKey(source, first))
            }
        }
        renderList()
    }

    private fun toggleCategory(source: String, category: String) {
        val key = catKey(source, category)
        if (!expandedCategories.remove(key)) expandedCategories.add(key)
        renderList()
    }

    private fun showSourceMenu(source: BankSource) {
        AlertDialog.Builder(this)
            .setTitle(source.name)
            .setItems(
                arrayOf(
                    if (expandedSources.contains(source.name)) "收起该来源" else "展开该来源",
                    "删除该来源（${source.count} 题）"
                )
            ) { _, which ->
                if (which == 0) {
                    toggleSource(source.name)
                } else {
                    confirmDeleteSource(source)
                }
            }
            .show()
    }

    private fun showCategoryMenu(source: String, category: String, count: Int) {
        AlertDialog.Builder(this)
            .setTitle(category)
            .setItems(
                arrayOf(
                    if (expandedCategories.contains(catKey(source, category))) "收起该分类" else "展开该分类",
                    "清空该分类（$count 题）"
                )
            ) { _, which ->
                if (which == 0) {
                    toggleCategory(source, category)
                } else {
                    confirmClearCategory(source, category, count)
                }
            }
            .show()
    }

    private fun confirmDeleteSource(source: BankSource) {
        AlertDialog.Builder(this)
            .setTitle("删除来源文档")
            .setMessage("将删除「${source.name}」下的 ${source.count} 道题，且不可恢复。")
            .setPositiveButton("删除") { _, _ ->
                bank.clearSource(source.name)
                expandedSources.remove(source.name)
                expandedCategories.removeAll { it.startsWith("${source.name}\u0000") }
                if (sourceFilter == source.name) sourceFilter = null
                renderAll()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmClearCategory(source: String, category: String, count: Int) {
        AlertDialog.Builder(this)
            .setTitle("清空分类")
            .setMessage("将删除「$category」下的 $count 道题，且不可恢复。")
            .setPositiveButton("清空") { _, _ ->
                bank.clearCategory(source, category)
                renderAll()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun shorten(name: String, limit: Int = 8): String =
        if (name.length <= limit) name else name.take(limit) + "…"

    private fun formatTime(time: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(time))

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
        sourceFilter = null
        categoryFilter = null
        typeFilter = null
        searchView.setText("")
        if (result.success > 0) {
            expandedSources.add(result.source)
            bank.sources().firstOrNull { it.name == result.source }
                ?.categories?.firstOrNull()
                ?.let { expandedCategories.add(catKey(result.source, it.name)) }
            pendingScrollSource = result.source
        }
        renderAll()
        AlertDialog.Builder(this)
            .setTitle("导入完成")
            .setMessage(
                buildString {
                    append("来源文件：${result.source}\n")
                    append("成功：${result.success} 题\n")
                    append("跳过：${result.skipped} 行\n")
                    append("分类数量：${result.categories} 个\n")
                    append("当前总题数：${result.total} 题")
                }
            )
            .setPositiveButton("定位到该分组") { _, _ ->
                if (result.success > 0) {
                    pendingScrollSource = result.source
                    renderList()
                }
            }
            .setNegativeButton("好", null)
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
                text = "匹配不确定，请核对以下候选题（含原选项与原答案）："
                textSize = 15f
                setTextColor(Color.parseColor("#C5221F"))
                setPadding(0, 0, 0, dp(4))
            })
            analysis.candidates.take(2).forEach { candidate ->
                body.addView(candidateView(candidate, analysis.screenOptions))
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

    private fun candidateView(candidate: Candidate, screenOptions: Map<String, String>): TextView =
        TextView(this).apply {
            text = AnswerFormat.candidateBlock(candidate, screenOptions)
            textSize = 13f
            setTextColor(Color.parseColor("#333333"))
            setLineSpacing(dp(3).toFloat(), 1f)
            setBackgroundColor(Color.parseColor("#F5F6F8"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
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
        private const val PAGE_SIZE = 20
        private const val SEARCH_LIMIT = 60
    }
}
