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
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var bank: QuestionBank
    private lateinit var headerView: View
    private lateinit var statusView: TextView
    private lateinit var searchView: EditText
    private lateinit var answerEngine: AnswerEngine
    private lateinit var modelManager: ModelManager
    private lateinit var appSettings: AppSettings
    private lateinit var adapter: BankAdapter
    private lateinit var rvRoot: RecyclerView
    private lateinit var selectionBar: LinearLayout
    private lateinit var selectedCountView: TextView
    private lateinit var typeFilterBar: LinearLayout
    private lateinit var sourceFilterBar: LinearLayout
    private lateinit var categoryFilterBar: LinearLayout
    private val selectedQuestions = linkedSetOf<Question>()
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

        headerView = layoutInflater.inflate(R.layout.item_bank_header, null, false)
        statusView = headerView.findViewById(R.id.tv_status)
        searchView = headerView.findViewById(R.id.et_search)
        typeFilterBar = headerView.findViewById(R.id.ll_type_filter)
        sourceFilterBar = headerView.findViewById(R.id.ll_source_filter)
        categoryFilterBar = headerView.findViewById(R.id.ll_category_filter)
        selectionBar = findViewById(R.id.bar_selection)
        selectedCountView = findViewById(R.id.tv_selected)

        headerView.findViewById<Button>(R.id.btn_start).setOnClickListener { startCaptureFlow() }
        headerView.findViewById<Button>(R.id.btn_import).setOnClickListener { pickImport() }
        headerView.findViewById<Button>(R.id.btn_clear).setOnClickListener { confirmClear() }
        headerView.findViewById<Button>(R.id.btn_gallery).setOnClickListener { pickImage() }
        headerView.findViewById<Button>(R.id.btn_paste).setOnClickListener { showPasteDialog() }
        headerView.findViewById<Button>(R.id.btn_model_manage).setOnClickListener {
            startActivity(Intent(this, ModelManagerActivity::class.java))
        }
        headerView.findViewById<Button>(R.id.btn_api_settings).setOnClickListener { showApiSettings() }

        rvRoot = findViewById(R.id.rv_root)
        adapter = BankAdapter(headerView, listListener)
        rvRoot.layoutManager = LinearLayoutManager(this)
        rvRoot.adapter = adapter

        findViewById<TextView>(R.id.btn_sel_cancel).setOnClickListener { exitSelection() }
        findViewById<TextView>(R.id.btn_sel_delete).setOnClickListener { confirmBatchDelete() }
        findViewById<TextView>(R.id.btn_sel_move).setOnClickListener { showMoveCategoryDialog() }

        renderModelStatus()

        searchView.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                rebuildRows()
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
        headerView.findViewById<TextView>(R.id.tv_model).text = buildString {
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
        renderFilters()
        rebuildRows()
    }

    private fun renderStatus() {
        statusView.text = if (bank.isEmpty()) {
            "题库为空\n请先导入 CSV / TXT 题库，未导入前不会给出任何答案。"
        } else {
            val sources = bank.sources()
            val categories = sources.sumOf { it.categories.size }
            "题库：${bank.size()} 题 · ${sources.size} 个来源 · $categories 个分类\n" +
                "点分组展开/收起；长按题目可多选（批量移动 / 删除），长按分组可删除整个来源。"
        }
    }

    private fun ensureDefaultExpansion() {
        if (bank.isEmpty() || expandedSources.isNotEmpty()) return
        val first = bank.sources().firstOrNull() ?: return
        expandedSources.add(first.name)
        first.categories.firstOrNull()?.let { expandedCategories.add(catKey(first.name, it.name)) }
    }

    private fun catKey(source: String, category: String) = "$source\u0000$category"

    private fun renderFilters() {
        fillChips(
            typeFilterBar,
            listOf(
                ChipSpec("全部", typeFilter == null) { typeFilter = null; renderFilters(); rebuildRows() },
                ChipSpec("单选", typeFilter == "single") { typeFilter = "single"; renderFilters(); rebuildRows() },
                ChipSpec("多选", typeFilter == "multiple") { typeFilter = "multiple"; renderFilters(); rebuildRows() },
                ChipSpec("填空", typeFilter == "blank") { typeFilter = "blank"; renderFilters(); rebuildRows() }
            )
        )
        fillChips(
            sourceFilterBar,
            listOf(
                ChipSpec("全部", sourceFilter == null) {
                    sourceFilter = null
                    categoryFilter = null
                    renderFilters()
                    rebuildRows()
                }
            ) + bank.sources().map { source ->
                ChipSpec(shorten(source.name), sourceFilter == source.name) {
                    sourceFilter = source.name
                    categoryFilter = null
                    renderFilters()
                    rebuildRows()
                }
            }
        )
        fillChips(
            categoryFilterBar,
            listOf(
                ChipSpec("全部", categoryFilter == null) { categoryFilter = null; renderFilters(); rebuildRows() }
            ) + bank.allCategories().map { category ->
                ChipSpec(shorten(category), categoryFilter == category) {
                    categoryFilter = category
                    renderFilters()
                    rebuildRows()
                }
            }
        )
    }

    private data class ChipSpec(val label: String, val selected: Boolean, val onClick: () -> Unit)

    private fun fillChips(container: LinearLayout, specs: List<ChipSpec>) {
        container.removeAllViews()
        specs.forEach { spec -> container.addView(chipView(spec)) }
    }

    private fun chipView(spec: ChipSpec): TextView = TextView(this).apply {
        text = spec.label
        textSize = 12f
        setTextColor(Color.parseColor(if (spec.selected) "#FFFFFF" else "#444444"))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(Color.parseColor(if (spec.selected) "#137333" else "#FFFFFF"))
            setStroke(dp(1), Color.parseColor("#E3E5E8"))
        }
        setPadding(dp(12), dp(6), dp(12), dp(6))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(6) }
        setOnClickListener { spec.onClick() }
    }

    private fun shorten(name: String, limit: Int = 10): String =
        if (name.length <= limit) name else name.take(limit) + "…"

    private fun rebuildRows() {
        val query = searchView.text.toString().trim()
        val filtered = bank.filter(query, sourceFilter, typeFilter, categoryFilter)
        val rows = mutableListOf<BankRow>(BankRow.Header)
        if (bank.isEmpty()) {
            rows.add(BankRow.EmptyRow("题库为空，请先导入 CSV / TXT 题库"))
            finishRows(rows)
            return
        }
        if (filtered.isEmpty()) {
            rows.add(BankRow.EmptyRow("没有匹配的题目"))
            finishRows(rows)
            return
        }
        val searching = query.isNotEmpty() || typeFilter != null || categoryFilter != null
        val bySource = filtered.groupBy { it.second.source.ifBlank { "未分组题库" } }
        bank.sources().forEach { source ->
            val entries = bySource[source.name] ?: return@forEach
            val expanded = searching || expandedSources.contains(source.name)
            rows.add(BankRow.SourceRow(source, expanded))
            if (!expanded) return@forEach
            val byCategory = entries.groupBy {
                it.second.category.ifBlank { BankAdapter.typeName(it.second.type) }
            }
            source.categories.forEach { category ->
                val items = byCategory[category.name] ?: return@forEach
                val key = catKey(source.name, category.name)
                val categoryExpanded = searching || expandedCategories.contains(key)
                rows.add(BankRow.CategoryRow(source.name, category.name, items.size, categoryExpanded))
                if (!categoryExpanded) return@forEach
                val limit = if (searching) Int.MAX_VALUE else (categoryVisible[key] ?: PAGE_SIZE)
                items.take(limit).forEach { (number, question) ->
                    rows.add(
                        BankRow.QuestionRow(
                            number,
                            question,
                            question in selectedQuestions,
                            selectedQuestions.isNotEmpty()
                        )
                    )
                }
                if (items.size > limit) {
                    rows.add(BankRow.MoreRow(source.name, category.name, items.size - limit))
                }
            }
        }
        finishRows(rows)
    }

    private fun finishRows(rows: List<BankRow>) {
        adapter.submit(rows)
        updateSelectionBar()
        val target = pendingScrollSource
        if (target != null) {
            pendingScrollSource = null
            val index = rows.indexOfFirst { it is BankRow.SourceRow && it.source.name == target }
            if (index >= 0) {
                rvRoot.post {
                    (rvRoot.layoutManager as? LinearLayoutManager)
                        ?.scrollToPositionWithOffset(index, 0)
                }
            }
        }
    }

    private fun updateSelectionBar() {
        val active = selectedQuestions.isNotEmpty()
        selectionBar.visibility = if (active) View.VISIBLE else View.GONE
        selectedCountView.text = "已选 ${selectedQuestions.size} 题"
    }

    private val listListener = object : BankAdapter.Listener {
        override fun onToggleSource(source: String) {
            if (!expandedSources.remove(source)) {
                expandedSources.add(source)
                val first = bank.sources()
                    .firstOrNull { it.name == source }
                    ?.categories?.firstOrNull()?.name
                if (first != null &&
                    expandedCategories.none { it.startsWith("$source\u0000") }
                ) {
                    expandedCategories.add(catKey(source, first))
                }
            }
            rebuildRows()
        }

        override fun onToggleCategory(source: String, category: String) {
            val key = catKey(source, category)
            if (!expandedCategories.remove(key)) expandedCategories.add(key)
            rebuildRows()
        }

        override fun onLoadMore(source: String, category: String) {
            val key = catKey(source, category)
            categoryVisible[key] = (categoryVisible[key] ?: PAGE_SIZE) + PAGE_SIZE
            rebuildRows()
        }

        override fun onSourceLongPress(source: BankSource) {
            AlertDialog.Builder(this@MainActivity)
                .setTitle(source.name)
                .setItems(
                    arrayOf(
                        if (expandedSources.contains(source.name)) "收起该来源" else "展开该来源",
                        "删除该来源（${source.count} 题）"
                    )
                ) { _, which ->
                    if (which == 0) {
                        onToggleSource(source.name)
                    } else {
                        confirmDeleteSource(source)
                    }
                }
                .show()
        }

        override fun onCategoryLongPress(source: String, category: String) {
            val count = bank.countBySourceAndCategory(source, category)
            AlertDialog.Builder(this@MainActivity)
                .setTitle(category)
                .setItems(arrayOf(if (expandedCategories.contains(catKey(source, category))) "收起该分类" else "展开该分类", "清空该分类（$count 题）")) { _, which ->
                    if (which == 0) {
                        onToggleCategory(source, category)
                    } else {
                        confirmClearCategory(source, category, count)
                    }
                }
                .show()
        }

        override fun onQuestionTap(question: Question) {
            if (question in selectedQuestions) selectedQuestions.remove(question)
            else selectedQuestions.add(question)
            rebuildRows()
        }

        override fun onQuestionLongPress(question: Question) {
            if (question !in selectedQuestions) selectedQuestions.add(question)
            rebuildRows()
        }

        override fun onEditAnswer(question: Question) {
            editAnswer(question)
        }

        override fun onDeleteQuestion(question: Question) {
            confirmDelete(question)
        }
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
                selectedQuestions.clear()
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
                selectedQuestions.clear()
                renderAll()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun exitSelection() {
        selectedQuestions.clear()
        rebuildRows()
    }

    private fun confirmBatchDelete() {
        val count = selectedQuestions.size
        if (count == 0) return
        AlertDialog.Builder(this)
            .setTitle("批量删除")
            .setMessage("将删除选中的 $count 道题，且不可恢复。")
            .setPositiveButton("删除") { _, _ ->
                val removed = bank.deleteAll(selectedQuestions)
                selectedQuestions.clear()
                renderAll()
                toast("已删除 $removed 题")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showMoveCategoryDialog() {
        if (selectedQuestions.isEmpty()) return
        val existing = bank.allCategories()
        val items = (existing + "新建分类…").toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("移动 ${selectedQuestions.size} 题到分类")
            .setItems(items) { _, which ->
                if (which < existing.size) {
                    applyMove(existing[which])
                } else {
                    promptNewCategory()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun promptNewCategory() {
        val input = EditText(this).apply {
            hint = "例如：第一章 马克思主义基本原理"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("新建分类")
            .setView(box)
            .setPositiveButton("移动") { _, _ ->
                applyMove(input.text.toString())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyMove(category: String) {
        val moved = bank.moveAll(selectedQuestions, category)
        selectedQuestions.clear()
        renderAll()
        toast(if (moved > 0) "已移动 $moved 题到「$category」" else "分类名为空，未移动")
    }

    private fun confirmDelete(question: Question) {
        AlertDialog.Builder(this)
            .setTitle("删除题目")
            .setMessage(question.question)
            .setPositiveButton("删除") { _, _ ->
                bank.delete(question)
                selectedQuestions.remove(question)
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
                    rebuildRows()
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
    }
}
