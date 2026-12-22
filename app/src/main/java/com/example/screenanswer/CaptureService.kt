package com.example.screenanswer

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class CaptureService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var projectionManager: MediaProjectionManager
    private lateinit var bank: QuestionBank
    private lateinit var answerEngine: AnswerEngine

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureWidth = 0
    private var captureHeight = 0

    private var ballView: CameraBallView? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var panelView: FrameLayout? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var panelBody: View? = null
    private var panelAnswer: TextView? = null
    private var panelAnalysis: TextView? = null
    private var panelCancel: TextView? = null
    private var panelShown = false
    private var panelCollapsed = false
    private var expandedHeight = 0

    private var recognizer: TextRecognizer? = null
    @Volatile private var activeRequestId: String = ""

    private val busy = AtomicBoolean(false)
    @Volatile
    private var awaitingFrame = false
    @Volatile
    private var destroyed = false
    @Volatile
    private var captureTimeout: Runnable? = null
    private val main = Handler(Looper.getMainLooper())
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    /** Model management asks the service to drop the native model before switching/deleting files. */
    private val modelReleaseReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val handler = captureHandler ?: return
            handler.post {
                activeRequestId = ""
                answerEngine.releaseModel()
                main.post {
                    finishBusy()
                    if (panelShown) {
                        showPanelMessage("模型已更新", "新的本地模型将在下次查题时按需加载")
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        bank = QuestionBank(this)
        answerEngine = AnswerEngine(this, bank)
        captureThread = HandlerThread("screen-capture").also { it.start() }
        captureHandler = Handler(captureThread!!.looper)
        val filter = IntentFilter(ACTION_RELEASE_MODEL)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(modelReleaseReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(modelReleaseReceiver, filter)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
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
            stopSelf()
            return START_NOT_STICKY
        }

        // MediaProjection 只能创建一次，后续点击复用同一个会话
        if (projection == null) {
            if (!startProjection(resultCode, data)) {
                stopSelf()
                return START_NOT_STICKY
            }
            setupCaptureSession()
        } else if (imageReader == null) {
            setupCaptureSession()
        }

        showBall()
        if (panelView == null) createPanel()
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (projection != null && !busy.get()) {
            setupCaptureSession()
            clampBall()
            clampPanel()
        }
    }

    override fun onDestroy() {
        destroyed = true
        activeRequestId = ""
        runCatching { unregisterReceiver(modelReleaseReceiver) }
        answerEngine.close()
        main.removeCallbacksAndMessages(null)
        awaitingFrame = false
        busy.set(false)
        releaseCaptureSession()
        val current = projection
        projection = null
        runCatching { current?.stop() }
        removeBall()
        removePanel()
        recognizer?.close()
        recognizer = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "屏幕识别", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pending = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("屏幕识别")
            .setContentText("点按悬浮按钮识题")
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

    private fun startProjection(resultCode: Int, data: Intent): Boolean {
        val mediaProjection = try {
            projectionManager.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            null
        }
        if (mediaProjection == null) return false
        projection = mediaProjection
        mediaProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                projection = null
                releaseCaptureSession()
                removeBall()
                removePanel()
                busy.set(false)
                notifyProjectionStopped()
                stopSelf()
            }
        }, main)
        return true
    }

    /**
     * 整个授权周期只创建一次 ImageReader + VirtualDisplay，点击时只取一帧。
     */
    private fun setupCaptureSession() {
        releaseCaptureSession()
        val mediaProjection = projection ?: return
        val screen = screenSize()
        captureWidth = screen.x
        captureHeight = screen.y

        val reader = try {
            ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        } catch (e: Exception) {
            return
        }
        imageReader = reader
        reader.setOnImageAvailableListener({ source ->
            val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
            if (!awaitingFrame) {
                image.close()
                return@setOnImageAvailableListener
            }
            awaitingFrame = false
            captureTimeout?.let { main.removeCallbacks(it) }

            val bitmap = if (destroyed) {
                null
            } else {
                runCatching { imageToBitmap(image, captureWidth, captureHeight) }.getOrNull()
            }
            image.close()

            main.post {
                ballView?.visibility = View.VISIBLE
                if (destroyed) {
                    bitmap?.recycle()
                    return@post
                }
                if (bitmap == null) {
                    finishBusy()
                    showPanelMessage("截屏失败", "请再点一次相机按钮")
                } else {
                    ballView?.setBusy(true)
                    recognize(bitmap)
                }
            }
        }, captureHandler ?: main)

        try {
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "screen-answer",
                captureWidth,
                captureHeight,
                resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                main
            )
        } catch (e: Exception) {
            releaseCaptureSession()
        }
    }

    private fun releaseCaptureSession() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
    }

    private fun showBall() {
        if (ballView != null) return
        val screen = screenSize()
        val size = dp(58)
        val ball = CameraBallView(this)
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
            y = screen.y * 2 / 5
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
                    view.alpha = 0.82f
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
                    view.alpha = 1f
                    val held = SystemClock.elapsedRealtime() - downAt
                    if (dragging) {
                        snapBallToEdge(params, size)
                    } else if (held >= 600) {
                        togglePanelVisibility()
                    } else {
                        startCapture()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    view.alpha = 1f
                    false
                }

                else -> false
            }
        }

        windowManager.addView(ball, params)
        ballView = ball
        ballParams = params
    }

    private fun snapBallToEdge(params: WindowManager.LayoutParams, size: Int) {
        val screen = screenSize()
        val half = size / 2
        windowManager.updateViewLayout(ballView, params.apply {
            x = if (x + size / 2 < screen.x / 2) -half else screen.x - half
            y = y.coerceIn(0, screen.y - size)
        })
    }

    private fun clampBall() {
        val ball = ballView ?: return
        val params = ballParams ?: return
        val screen = screenSize()
        val size = params.width
        params.x = params.x.coerceIn(-size / 2, screen.x - size / 2)
        params.y = params.y.coerceIn(0, max(0, screen.y - size))
        windowManager.updateViewLayout(ball, params)
    }

    private fun removeBall() {
        val ball = ballView ?: return
        ballView = null
        ballParams = null
        runCatching { windowManager.removeView(ball) }
    }

    private fun createPanel() {
        if (panelView != null) return
        val screen = screenSize()

        val root = FrameLayout(this).apply {
            background = rounded(Color.WHITE, 24)
            elevation = dp(12).toFloat()
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(10))
        }
        root.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val header = FrameLayout(this)
        content.addView(
            header,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(34))
        )

        val handleZone = FrameLayout(this)
        header.addView(
            handleZone,
            FrameLayout.LayoutParams(dp(120), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )
        val handle = View(this).apply {
            background = rounded(Color.parseColor("#D9D9D9"), 3)
        }
        handleZone.addView(
            handle,
            FrameLayout.LayoutParams(dp(44), dp(6), Gravity.CENTER)
        )

        val cancel = TextView(this).apply {
            text = "取消"
            textSize = 14f
            setTextColor(Color.parseColor("#C5221F"))
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(10), 0, dp(10), 0)
            setOnClickListener { cancelActiveRequest() }
        }
        header.addView(
            cancel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.END
            ).apply { marginEnd = dp(36) }
        )

        val close = TextView(this).apply {
            text = "✕"
            setTextSize(18f)
            setTextColor(Color.parseColor("#9A9A9A"))
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(4), 0)
            setOnClickListener {
                removePanel()
            }
        }
        header.addView(
            close,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.END
            )
        )

        val body = FrameLayout(this)
        content.addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val scroll = ScrollView(this).apply { isFillViewport = true }
        body.addView(
            scroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#F5F6F8"), 16)
            setPadding(dp(16), dp(14), dp(16), dp(30))
        }
        scroll.addView(
            card,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )

        card.addView(TextView(this).apply {
            text = "答案"
            setTextSize(16f)
            setTextColor(Color.parseColor("#111111"))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })

        val answer = TextView(this).apply {
            text = "等待识题"
            setTextSize(24f)
            setTextColor(Color.parseColor("#111111"))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(8), 0, 0)
        }
        card.addView(answer)

        card.addView(TextView(this).apply {
            text = "解析"
            setTextSize(16f)
            setTextColor(Color.parseColor("#111111"))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(18), 0, 0)
        })

        val analysis = TextView(this).apply {
            text = "点击右侧相机按钮，截取当前屏幕并匹配题库。"
            setTextSize(14f)
            setTextColor(Color.parseColor("#555555"))
            setLineSpacing(dp(5).toFloat(), 1f)
            setPadding(0, dp(8), 0, 0)
        }
        card.addView(analysis)

        val grip = GripView(this)
        body.addView(
            grip,
            FrameLayout.LayoutParams(dp(26), dp(26), Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(6)
                bottomMargin = dp(6)
            }
        )

        val width = min(screen.x - dp(24), dp(560))
        val height = min(dp(330), screen.y * 2 / 5)
        val params = WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screen.x - width) / 2
            y = screen.y - height - dp(10)
        }

        runCatching { windowManager.addView(root, params) }
        panelView = root
        panelParams = params
        panelBody = body
        panelAnswer = answer
        panelAnalysis = analysis
        panelCancel = cancel
        expandedHeight = height
        panelShown = true

        attachPanelDrag(handleZone)
        attachPanelResize(grip)
    }

    private fun removePanel() {
        val panel = panelView ?: return
        panelView = null
        panelParams = null
        panelBody = null
        panelAnswer = null
        panelAnalysis = null
        panelCancel = null
        panelShown = false
        runCatching { windowManager.removeView(panel) }
    }

    private fun attachPanelDrag(handle: View) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        handle.setOnTouchListener { view, event ->
            val params = panelParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    view.alpha = 0.65f
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > dp(4) || abs(dy) > dp(4)) moved = true
                    if (moved) {
                        params.x = (startX + dx).toInt()
                        params.y = (startY + dy).toInt()
                        clampPanelParams(params)
                        panelView?.let { windowManager.updateViewLayout(it, params) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    view.alpha = 1f
                    val dy = event.rawY - downY
                    if (!moved) {
                        toggleCollapse()
                    } else if (!panelCollapsed && dy > dp(56)) {
                        collapsePanel()
                    } else if (panelCollapsed && dy < -dp(36)) {
                        expandPanel()
                    } else {
                        clampPanelParams(params)
                        panelView?.let { windowManager.updateViewLayout(it, params) }
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun attachPanelResize(grip: View) {
        var downX = 0f
        var downY = 0f
        var startWidth = 0
        var startHeight = 0

        grip.setOnTouchListener { _, event ->
            val params = panelParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startWidth = params.width
                    startHeight = params.height
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!panelCollapsed) {
                        val screen = screenSize()
                        params.width = (startWidth + (event.rawX - downX)).toInt()
                            .coerceIn(dp(280), screen.x - dp(16))
                        params.height = (startHeight + (event.rawY - downY)).toInt()
                            .coerceIn(dp(160), screen.y - dp(80))
                        expandedHeight = params.height
                        clampPanelParams(params)
                        panelView?.let { windowManager.updateViewLayout(it, params) }
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun clampPanelParams(params: WindowManager.LayoutParams) {
        val screen = screenSize()
        params.x = params.x.coerceIn(-params.width + dp(56), screen.x - dp(56))
        params.y = params.y.coerceIn(dp(24), max(dp(24), screen.y - dp(40)))
    }

    private fun clampPanel() {
        val params = panelParams ?: return
        clampPanelParams(params)
        panelView?.let { windowManager.updateViewLayout(it, params) }
    }

    private fun toggleCollapse() {
        if (panelCollapsed) expandPanel() else collapsePanel()
    }

    private fun collapsePanel() {
        if (panelCollapsed) return
        val params = panelParams ?: return
        val panel = panelView ?: return
        expandedHeight = params.height
        panelCollapsed = true
        panelBody?.visibility = View.GONE
        params.height = dp(52)
        params.y = screenSize().y - dp(52) - dp(10)
        windowManager.updateViewLayout(panel, params)
    }

    private fun expandPanel() {
        if (!panelCollapsed) return
        val params = panelParams ?: return
        val panel = panelView ?: return
        panelCollapsed = false
        panelBody?.visibility = View.VISIBLE
        params.height = expandedHeight.coerceAtLeast(dp(160))
        params.y = screenSize().y - params.height - dp(10)
        windowManager.updateViewLayout(panel, params)
    }

    private fun togglePanelVisibility() {
        if (panelShown) {
            removePanel()
        } else {
            reopenPanel()
        }
    }

    private fun reopenPanel() {
        if (panelView == null) createPanel()
        panelShown = true
        panelView?.visibility = View.VISIBLE
        if (panelCollapsed) expandPanel()
        bank.reload()
        if (bank.isEmpty()) {
            panelAnswer?.text = "题库为空"
            panelAnalysis?.text = "请先在 App 内导入题库。"
        } else {
            panelAnswer?.text = "等待识题"
            panelAnalysis?.text = "点击右侧相机按钮，截取当前屏幕并匹配题库。"
        }
    }

    private fun showPanelMessage(title: String, detail: String) {
        if (panelView == null) createPanel()
        panelShown = true
        panelView?.visibility = View.VISIBLE
        if (panelCollapsed) expandPanel()
        panelAnswer?.text = title
        panelAnalysis?.text = detail
        panelCancel?.visibility = View.GONE
    }

    private fun cancelActiveRequest() {
        val requestId = activeRequestId
        if (requestId.isEmpty()) return
        activeRequestId = ""
        answerEngine.cancel()
        finishBusy()
        showPanelMessage("已取消", "requestId：$requestId\n旧结果已清空，可重新点击相机按钮")
    }

    private fun showPanel() {
        if (panelView == null) createPanel()
        panelShown = true
        panelView?.visibility = View.VISIBLE
        if (panelCollapsed) expandPanel()
    }

    private fun startCapture() {
        if (destroyed) return
        if (projection == null) {
            showPanelMessage("屏幕共享已停止", "请回到应用重新打开并授权")
            return
        }
        if (!busy.compareAndSet(false, true)) return
        activeRequestId = ""
        showPanelMessage("识别中…", "正在读取当前屏幕，旧结果已清空")
        val reader = imageReader
        if (reader == null) {
            busy.set(false)
            showPanelMessage("屏幕共享尚未就绪", "请回到应用重新打开并授权")
            return
        }

        // 清掉可能残留的旧帧，保证拿到点击后的画面
        runCatching { reader.acquireLatestImage()?.close() }

        awaitingFrame = true
        ballView?.visibility = View.INVISIBLE
        if (panelShown) panelView?.visibility = View.INVISIBLE

        val timeout = Runnable {
            if (busy.compareAndSet(true, false)) {
                awaitingFrame = false
                ballView?.setBusy(false)
                ballView?.visibility = View.VISIBLE
                showPanelMessage("截屏超时", "请再点一次相机按钮")
            }
        }
        captureTimeout = timeout
        main.postDelayed(timeout, 2500)
    }

    private fun finishBusy() {
        busy.set(false)
        awaitingFrame = false
        captureTimeout?.let { main.removeCallbacks(it) }
        panelCancel?.visibility = View.GONE
        ballView?.setBusy(false)
        ballView?.visibility = View.VISIBLE
    }

    private fun recognize(bitmap: Bitmap) {
        val client = recognizer
            ?: TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                .also { recognizer = it }
        client.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { result ->
                bitmap.recycle()
                if (destroyed) return@addOnSuccessListener
                val text = result.text
                if (text.isBlank()) {
                    showPanelMessage("未识别到文字", "请调整屏幕内容后重试")
                    finishBusy()
                    return@addOnSuccessListener
                }
                if (bank.also { it.reload() }.isEmpty()) {
                    showPanelMessage("题库为空", "请先在 App 内导入题库")
                    finishBusy()
                    return@addOnSuccessListener
                }
                try {
                    activeRequestId = answerEngine.analyze(text, object : AnswerEngine.Callback {
                        override fun onStage(requestId: String, stage: String) {
                            if (requestId != activeRequestId || destroyed) return
                            showPanelMessage(stage, "requestId：$requestId\n点击右上角“取消”可终止本次思考")
                            panelCancel?.visibility = View.VISIBLE
                        }

                        override fun onResult(requestId: String, result: AnalysisResult) {
                            if (requestId != activeRequestId || destroyed) return
                            renderAnalysis(result, text)
                            finishBusy()
                        }
                    })
                } catch (error: Exception) {
                    showPanelMessage("查题失败", error.message ?: "请再试一次")
                    finishBusy()
                }
            }
            .addOnFailureListener {
                bitmap.recycle()
                if (destroyed) return@addOnFailureListener
                showPanelMessage("识别失败", "请再点一次相机按钮")
                finishBusy()
            }
    }

    private fun renderAnalysis(result: AnalysisResult, ocrText: String) {
        showPanel()
        when (result.status) {
            MatchStatus.EMPTY -> {
                panelAnswer?.text = "题库为空"
                panelAnalysis?.text = "请先在 App 内导入题库。"
            }

            MatchStatus.NONE -> {
                panelAnswer?.text = "未匹配到题库"
                panelAnalysis?.text = buildString {
                    append("请重拍或手动输入")
                    if (result.debug.isNotBlank()) {
                        append("\n\n")
                        append(result.debug)
                    } else {
                        append("\n识别文字：${ocrText.take(120)}")
                    }
                }
            }

            MatchStatus.UNCERTAIN -> {
                panelAnswer?.text = "匹配不确定"
                val candidates = result.candidates.take(2).joinToString("\n\n") { candidate ->
                    AnswerFormat.candidateBlock(candidate, result.screenOptions)
                }
                panelAnalysis?.text = buildString {
                    append(candidates.ifBlank { "暂无候选" })
                    if (result.detail.isNotBlank()) {
                        append("\n\n")
                        append(result.detail)
                    }
                    if (result.debug.isNotBlank()) {
                        append("\n\n")
                        append(result.debug)
                    }
                    append("\n\n请核对后重拍或手动输入")
                }
            }

            MatchStatus.CONFIDENT -> {
                panelAnswer?.text = result.answer
                panelAnalysis?.text = result.detail
            }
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

    private fun notifyProjectionStopped() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "屏幕识别", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("屏幕识别")
            .setContentText("屏幕共享已停止，请重新打开应用授权")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID + 1, notification) }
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

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

    private class CameraBallView(context: Context) : View(context) {

        private val density = resources.displayMetrics.density
        private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
            color = Color.WHITE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.5f)
            color = Color.WHITE
            strokeCap = Paint.Cap.ROUND
        }

        private var busy = false
        private var angle = 0f
        private var animator: ValueAnimator? = null

        private fun dp(value: Float): Float = value * density

        fun setBusy(value: Boolean) {
            if (busy == value) return
            busy = value
            if (value) {
                animator?.cancel()
                animator = ValueAnimator.ofFloat(0f, 360f).apply {
                    duration = 900
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        angle = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            } else {
                animator?.cancel()
                animator = null
                angle = 0f
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val radius = min(width, height) / 2f - dp(1f)

            backgroundPaint.color = if (busy) {
                Color.parseColor("#CC202124")
            } else {
                Color.parseColor("#B32B2B2B")
            }
            canvas.drawCircle(cx, cy, radius, backgroundPaint)

            if (busy) {
                val inset = dp(4f)
                val rect = RectF(inset, inset, width - inset, height - inset)
                canvas.drawArc(rect, angle, 110f, false, ringPaint)
            }

            val bodyWidth = radius * 1.02f
            val bodyHeight = radius * 0.66f
            val left = cx - bodyWidth / 2f
            val top = cy - bodyHeight / 2f + dp(2.5f)
            val body = RectF(left, top, left + bodyWidth, top + bodyHeight)
            canvas.drawRoundRect(body, dp(3f), dp(3f), iconPaint)
            canvas.drawCircle(cx, cy + dp(2.5f), radius * 0.19f, iconPaint)

            val bump = RectF(
                cx - radius * 0.24f,
                top - dp(4.5f),
                cx + radius * 0.02f,
                top + dp(1.5f)
            )
            canvas.drawRoundRect(bump, dp(2f), dp(2f), iconPaint)
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            animator = null
            super.onDetachedFromWindow()
        }
    }

    private class GripView(context: Context) : View(context) {

        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.4f)
            color = Color.parseColor("#C4C4C4")
            strokeCap = Paint.Cap.ROUND
        }

        private fun dp(value: Float): Float = value * density

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val right = width - dp(5f)
            val bottom = height - dp(5f)
            for (i in 0..2) {
                canvas.drawLine(
                    right - i * dp(5f),
                    bottom,
                    right,
                    bottom - i * dp(5f),
                    paint
                )
            }
        }
    }

    companion object {
        const val ACTION_START = "com.example.screenanswer.action.START"
        const val ACTION_RELEASE_MODEL = "com.example.screenanswer.action.RELEASE_MODEL"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_DATA = "extra_data"
        private const val CHANNEL_ID = "screen_capture"
        private const val NOTIFICATION_ID = 1
    }
}
