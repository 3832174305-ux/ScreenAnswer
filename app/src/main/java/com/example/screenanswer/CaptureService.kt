package com.example.screenanswer

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min

class CaptureService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var projectionManager: MediaProjectionManager
    private lateinit var bank: QuestionBank

    private var projection: MediaProjection? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var ballView: View? = null
    private var resultView: View? = null
    private var editView: View? = null
    private var recognizer: TextRecognizer? = null

    private var lastMatch: Match? = null
    private var lastText: String = ""

    private val capturing = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        bank = QuestionBank(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("缺少悬浮窗权限")
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundCompat()

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA) as? Intent
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            toast("屏幕共享授权无效")
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection == null) startProjection(resultCode, data)
        showBall()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        dismissResult()
        dismissEdit()
        removeBall()
        releaseCapture()
        val current = projection
        projection = null
        runCatching { current?.stop() }
        recognizer?.close()
        recognizer = null
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val channelId = "screen_capture"
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(channelId) == null) {
            manager.createNotificationChannel(
                NotificationChannel(channelId, "截屏识题", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pending = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification: Notification = Notification.Builder(this, channelId)
            .setContentTitle("悬浮窗查题运行中")
            .setContentText("点击屏幕边缘的“题”悬浮球开始识题")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        val mediaProjection = try {
            projectionManager.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            toast("获取屏幕共享失败")
            stopSelf()
            return
        }
        if (mediaProjection == null) {
            toast("获取屏幕共享失败")
            stopSelf()
            return
        }
        projection = mediaProjection
        mediaProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (projection != null) {
                    projection = null
                    removeBall()
                    dismissResult()
                    dismissEdit()
                    stopSelf()
                }
            }
        }, main)
    }

    private fun showBall() {
        if (ballView != null) return
        val size = dp(56)
        val screen = screenSize()
        val ball = TextView(this).apply {
            text = "题"
            setTextColor(Color.WHITE)
            setTextSize(22f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E53935"))
                setStroke(dp(2), Color.WHITE)
            }
            elevation = dp(6).toFloat()
        }
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screen.x - size - dp(10)
            y = screen.y / 2
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var downAt = 0L

        ball.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    downAt = SystemClock.elapsedRealtime()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) dragging = true
                    if (dragging) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        windowManager.updateViewLayout(view, params)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    val quick = SystemClock.elapsedRealtime() - downAt < 350
                    if (!dragging && quick) {
                        captureAndRecognize()
                    } else {
                        snapToEdge(params, size)
                    }
                    true
                }

                else -> false
            }
        }

        windowManager.addView(ball, params)
        ballView = ball
    }

    private fun snapToEdge(params: WindowManager.LayoutParams, size: Int) {
        val screen = screenSize()
        val half = size / 2
        params.x = if (params.x + size / 2 < screen.x / 2) -half else screen.x - half
        params.y = params.y.coerceIn(0, screen.y - size)
        windowManager.updateViewLayout(ballView, params)
    }

    private fun removeBall() {
        val ball = ballView ?: return
        ballView = null
        runCatching { windowManager.removeView(ball) }
    }

    private fun captureAndRecognize() {
        val mediaProjection = projection
        if (mediaProjection == null) {
            toast("屏幕共享已失效，请重新启动")
            return
        }
        if (!capturing.compareAndSet(false, true)) return
        dismissResult()

        val screen = screenSize()
        val width = screen.x
        val height = screen.y
        val density = resources.displayMetrics.densityDpi

        val reader = try {
            ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        } catch (e: Exception) {
            capturing.set(false)
            toast("初始化截屏失败")
            return
        }
        imageReader = reader

        val timeout = Runnable {
            if (capturing.compareAndSet(true, false)) {
                releaseCapture()
                toast("截屏超时，请重试")
            }
        }
        main.postDelayed(timeout, 4000)

        reader.setOnImageAvailableListener({ source ->
            val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
            if (!capturing.compareAndSet(true, false)) {
                image.close()
                return@setOnImageAvailableListener
            }
            main.removeCallbacks(timeout)
            val bitmap = runCatching { imageToBitmap(image, width, height) }.getOrNull()
            image.close()
            releaseCapture()
            if (bitmap != null) {
                recognize(bitmap)
            } else {
                toast("截屏失败")
            }
        }, main)

        try {
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "screen-answer-capture",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                main
            )
        } catch (e: Exception) {
            capturing.set(false)
            main.removeCallbacks(timeout)
            releaseCapture()
            toast("创建屏幕镜像失败")
        }
    }

    private fun imageToBitmap(
        image: android.media.Image,
        width: Int,
        height: Int
    ): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width
        val padded = Bitmap.createBitmap(
            width + rowPadding / pixelStride,
            height,
            Bitmap.Config.ARGB_8888
        )
        padded.copyPixelsFromBuffer(buffer)
        val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
        if (cropped !== padded) padded.recycle()
        return cropped
    }

    private fun releaseCapture() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
    }

    private fun recognize(bitmap: Bitmap) {
        toast("识别中…")
        val client = recognizer
            ?: TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                .also { recognizer = it }
        client.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { result ->
                bitmap.recycle()
                val text = result.text
                if (text.isBlank()) {
                    toast("未识别到文字")
                    return@addOnSuccessListener
                }
                lastText = text
                lastMatch = bank.match(text)
                showResult(lastMatch, text)
            }
            .addOnFailureListener {
                bitmap.recycle()
                toast("识别失败：${it.message}")
            }
    }

    private fun showResult(match: Match?, ocrText: String) {
        dismissResult()
        lastMatch = match
        lastText = ocrText

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.WHITE)
            }
        }

        content.addView(TextView(this).apply {
            text = if (match == null) "未找到匹配题目" else "匹配成功 · ${(match.score * 100).toInt()}%"
            setTextSize(14f)
            setTextColor(if (match == null) Color.parseColor("#C5221F") else Color.parseColor("#137333"))
        })

        if (match != null) {
            val question = match.question
            val answer = bank.answerOf(question)
            content.addView(TextView(this).apply {
                text = question.question
                setTextSize(18f)
                setTextColor(Color.BLACK)
                setPadding(0, dp(10), 0, dp(10))
            })
            question.options.forEachIndexed { index, option ->
                val letter = ('A' + index).toString()
                val correct = answer.contains(letter)
                content.addView(TextView(this).apply {
                    text = "$letter. $option"
                    setTextSize(16f)
                    setPadding(dp(8), dp(7), dp(8), dp(7))
                    if (correct) {
                        setTextColor(Color.parseColor("#137333"))
                        setBackgroundColor(Color.parseColor("#E6F4EA"))
                    } else {
                        setTextColor(Color.parseColor("#333333"))
                    }
                })
            }
            content.addView(TextView(this).apply {
                text = "答案：$answer"
                setTextSize(18f)
                setTextColor(Color.parseColor("#137333"))
                setPadding(0, dp(12), 0, dp(4))
            })
        } else {
            content.addView(TextView(this).apply {
                text = "识别文字：\n${ocrText.take(160)}"
                setTextSize(13f)
                setTextColor(Color.parseColor("#666666"))
                setPadding(0, dp(8), 0, dp(4))
            })
        }

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        if (match != null) {
            buttons.addView(Button(this).apply {
                text = "修改答案"
                backgroundTintList = ColorStateList.valueOf(Color.parseColor("#137333"))
                setTextColor(Color.WHITE)
                setOnClickListener { showEditAnswer(match.question, bank.answerOf(match.question)) }
            }, LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
        }
        buttons.addView(Button(this).apply {
            text = "关闭"
            setOnClickListener { dismissResult() }
        }, LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(buttons)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }
        val width = min(screenSize().x - dp(32), dp(560))
        val params = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }
        runCatching { windowManager.addView(scroll, params) }
        resultView = scroll
    }

    private fun dismissResult() {
        val view = resultView ?: return
        resultView = null
        runCatching { windowManager.removeView(view) }
    }

    private fun showEditAnswer(question: Question, currentAnswer: String) {
        dismissEdit()
        val screenWidth = min(screenSize().x - dp(40), dp(520))
        val input = EditText(this).apply {
            setText(currentAnswer)
            setSelection(currentAnswer.length)
            hint = "单选/多选填字母（如 AC），填空填文字"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(false)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.WHITE)
            }
        }
        root.addView(TextView(this).apply {
            text = "修改正确答案"
            setTextSize(18f)
            setTextColor(Color.BLACK)
        })
        root.addView(TextView(this).apply {
            text = "修改后永久保存在本机，并覆盖导入与内置答案。"
            setTextSize(12f)
            setTextColor(Color.parseColor("#777777"))
            setPadding(0, dp(6), 0, dp(10))
        })
        root.addView(input)
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        buttons.addView(Button(this).apply {
            text = "取消"
            setOnClickListener { dismissEdit() }
        })
        buttons.addView(Button(this).apply {
            text = "保存"
            backgroundTintList = ColorStateList.valueOf(Color.parseColor("#137333"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                if (bank.setAnswer(question.question, input.text.toString())) {
                    toast("答案已更新")
                    dismissEdit()
                    lastMatch?.let { showResult(it, lastText) }
                } else {
                    toast("答案无效")
                }
            }
        })
        root.addView(buttons)

        val params = WindowManager.LayoutParams(
            screenWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.4f
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        runCatching { windowManager.addView(root, params) }
        editView = root
        input.requestFocus()
    }

    private fun dismissEdit() {
        val view = editView ?: return
        editView = null
        runCatching { windowManager.removeView(view) }
    }

    private fun screenSize(): Point {
        return if (Build.VERSION.SDK_INT >= 30) {
            val bounds = windowManager.currentWindowMetrics.bounds
            Point(bounds.width(), bounds.height())
        } else {
            val metrics = resources.displayMetrics
            Point(metrics.widthPixels, metrics.heightPixels)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val ACTION_START = "com.example.screenanswer.action.START"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_DATA = "extra_data"
        private const val NOTIFICATION_ID = 1
    }
}
