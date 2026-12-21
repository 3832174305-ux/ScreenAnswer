package com.example.screenanswer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions

class MainActivity : Activity() {

    private lateinit var bank: QuestionBank
    private lateinit var statusView: TextView
    private var recognizer: TextRecognizer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bank = QuestionBank(this)
        statusView = findViewById(R.id.tv_status)

        findViewById<Button>(R.id.btn_start).setOnClickListener { startCaptureFlow() }
        findViewById<Button>(R.id.btn_gallery).setOnClickListener { pickImage() }
        findViewById<Button>(R.id.btn_paste).setOnClickListener { showPasteDialog() }
        findViewById<Button>(R.id.btn_import).setOnClickListener { pickCsv() }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 20)
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("请先授予悬浮窗权限")
            openOverlaySettings()
        }
        refreshStatus()
    }

    override fun onDestroy() {
        recognizer?.close()
        recognizer = null
        super.onDestroy()
    }

    private fun ocrClient(): TextRecognizer =
        recognizer ?: TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            .also { recognizer = it }

    private fun refreshStatus() {
        statusView.text = "内置题库：${bank.size()} 道\n答案修改与导入题库均保存在本机，永久生效。\nOCR 模型已打包在 APK 内，完全离线运行。"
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
                    statusView.text = "悬浮球运行中：返回其他 App，点击红色“题”按钮即可截屏查题。"
                    toast("悬浮球已启动")
                } else {
                    toast("未授权屏幕共享")
                }
            }

            REQUEST_GALLERY -> {
                if (resultCode == RESULT_OK && data?.data != null) {
                    recognizeImage(data.data!!)
                }
            }

            REQUEST_CSV -> {
                if (resultCode == RESULT_OK && data?.data != null) {
                    importCsv(data.data!!)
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

    private fun pickImage() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(Intent.createChooser(intent, "选择截图"), REQUEST_GALLERY)
    }

    private fun recognizeImage(uri: Uri) {
        toast("识别中…")
        val image = try {
            InputImage.fromFilePath(this, uri)
        } catch (e: Exception) {
            toast("读取图片失败")
            return
        }
        ocrClient().process(image)
            .addOnSuccessListener { result ->
                val text = result.text
                if (text.isBlank()) toast("未识别到文字") else showResultDialog(text)
            }
            .addOnFailureListener { toast("识别失败：${it.message}") }
    }

    private fun showPasteDialog() {
        val input = EditText(this).apply {
            hint = "粘贴题目文字，可包含选项"
            gravity = Gravity.TOP or Gravity.START
            minLines = 4
            setTextColor(Color.BLACK)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(160)))
        }
        input.requestFocus()
        AlertDialog.Builder(this)
            .setTitle("粘贴文字查题")
            .setView(box)
            .setPositiveButton("查题") { _, _ ->
                val text = input.text.toString()
                if (text.isBlank()) toast("请输入题目文字") else showResultDialog(text)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showResultDialog(ocrText: String) {
        val match = bank.match(ocrText)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }

        if (match == null) {
            body.addView(TextView(this).apply {
                text = "未找到足够相似的题目。\n\n识别文字：\n${ocrText.take(300)}"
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

        val question = match.question
        val answer = bank.answerOf(question)
        body.addView(TextView(this).apply {
            text = question.question
            textSize = 18f
            setTextColor(Color.BLACK)
            setLineSpacing(dp(4).toFloat(), 1f)
        })
        question.options.forEachIndexed { index, option ->
            val letter = ('A' + index).toString()
            val correct = answer.contains(letter)
            body.addView(TextView(this).apply {
                text = "$letter. $option"
                textSize = 16f
                setPadding(dp(10), dp(8), dp(10), dp(8))
                if (correct) {
                    setTextColor(Color.parseColor("#137333"))
                    setBackgroundColor(Color.parseColor("#E6F4EA"))
                } else {
                    setTextColor(Color.parseColor("#333333"))
                }
            })
        }
        body.addView(TextView(this).apply {
            text = "答案：$answer"
            textSize = 17f
            setTextColor(Color.parseColor("#137333"))
            setPadding(0, dp(10), 0, 0)
        })

        AlertDialog.Builder(this)
            .setTitle("匹配度 ${(match.score * 100).toInt()}% · ${typeName(question.type)}")
            .setView(scroll(body))
            .setPositiveButton("修改答案") { _, _ -> showEditAnswerDialog(question, answer) }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showEditAnswerDialog(question: Question, answer: String) {
        val input = EditText(this).apply {
            setText(answer)
            setSelection(answer.length)
            hint = "单选/多选填字母，填空填答案文字"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(TextView(this@MainActivity).apply {
                text = "修改后永久保存在本机，并覆盖 CSV 导入与内置答案。"
                textSize = 13f
                setTextColor(Color.parseColor("#777777"))
                setPadding(0, 0, 0, dp(8))
            })
            addView(input, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle("修改正确答案")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                if (bank.setAnswer(question.question, input.text.toString())) {
                    toast("答案已更新，永久生效")
                } else {
                    toast("答案无效或题目不存在")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pickCsv() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQUEST_CSV)
    }

    private fun importCsv(uri: Uri) {
        val text = try {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        } catch (e: Exception) {
            null
        }
        if (text == null) {
            toast("读取 CSV 失败")
            return
        }
        val count = bank.importCsv(text)
        refreshStatus()
        toast("导入完成：$count 行")
    }

    private fun scroll(child: LinearLayout): ScrollView = ScrollView(this).apply {
        addView(child)
    }

    private fun typeName(type: String): String = when (type) {
        "single" -> "单选题"
        "multiple" -> "多选题"
        else -> "填空题"
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val REQUEST_PROJECTION = 10
        private const val REQUEST_GALLERY = 11
        private const val REQUEST_CSV = 12
    }
}
