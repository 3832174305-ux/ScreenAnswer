package com.example.screenanswer

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class AnswerEngine(context: Context, private val bank: QuestionBank) {
    interface Callback {
        fun onStage(requestId: String, stage: String)
        fun onResult(requestId: String, result: AnalysisResult)
    }

    private val appContext = context.applicationContext
    private val models = ModelManager(appContext)
    private val settings = AppSettings(appContext)
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val inferenceExecutor = Executors.newCachedThreadPool()
    private val idleExecutor = Executors.newSingleThreadScheduledExecutor()
    private val local: LlamaEngine? by lazy {
        runCatching { LlamaEngine() }.getOrNull()
    }
    @Volatile private var activeRequest: String? = null
    @Volatile private var activeFuture: Future<*>? = null
    @Volatile private var idleTask: ScheduledFuture<*>? = null

    fun analyze(ocrText: String, callback: Callback): String {
        val requestId = UUID.randomUUID().toString().substring(0, 8)
        activeRequest = requestId
        activeFuture?.cancel(true)
        local?.cancel()
        activeFuture = executor.submit {
            process(requestId, ocrText, callback)
        }
        return requestId
    }

    fun cancel() {
        activeRequest = null
        activeFuture?.cancel(true)
        local?.cancel()
    }

    /** Frees the native model right away so its file can be switched or deleted. */
    fun releaseModel() {
        cancel()
        idleTask?.cancel(false)
        idleTask = null
        runCatching { local?.close() }
    }

    fun close() {
        releaseModel()
        executor.shutdownNow()
        inferenceExecutor.shutdownNow()
        idleExecutor.shutdownNow()
    }

    private fun isActive(requestId: String): Boolean = activeRequest == requestId

    private fun stage(requestId: String, callback: Callback, text: String) {
        if (!isActive(requestId)) return
        main.post {
            if (isActive(requestId)) callback.onStage(requestId, text)
        }
    }

    private fun finish(requestId: String, callback: Callback, result: AnalysisResult) {
        if (!isActive(requestId)) return
        main.post {
            if (isActive(requestId)) callback.onResult(requestId, result)
        }
    }

    private fun process(requestId: String, ocrText: String, callback: Callback) {
        var rule = AnalysisResult(MatchStatus.NONE, detail = "题库读取失败")
        var retrieval: Retrieval? = null
        try {
            rule = try {
                bank.reload()
                bank.analyze(ocrText)
            } catch (error: Throwable) {
                AnalysisResult(MatchStatus.NONE, detail = "题库读取失败")
            }
            if (rule.status == MatchStatus.CONFIDENT || rule.status == MatchStatus.EMPTY) {
                finish(requestId, callback, rule)
                return
            }

            val retrieved = try {
                bank.retrieve(ocrText, 12)
            } catch (error: Throwable) {
                Retrieval(ocrText, emptyMap(), emptyList())
            }
            retrieval = retrieved
            val model = models.selectedModel()
            var localFailed = false
            var failureReason = ""

            if (model != null && local != null) {
                val engine = local!!
                val coldStart = engine.loadedPath() != model.absolutePath
                stage(
                    requestId,
                    callback,
                    if (coldStart) "加载本地模型…（首次加载较慢，请稍候）" else "思考中…"
                )
                var ticker: Runnable? = null
                try {
                    ticker = startStageTicker(
                        requestId,
                        if (coldStart) "加载或推理中" else "思考中",
                        callback
                    )
                    val prompt = buildPrompt(retrieved)
                    val raw = withTimeout(
                        if (coldStart) COLD_TIMEOUT_SECONDS else WARM_TIMEOUT_SECONDS
                    ) { engine.generate(model, prompt, 256) }
                    when (val outcome = parseModelAnswer(raw, retrieved, "本地模型")) {
                        is ModelOutcome.Matched -> {
                            finish(requestId, callback, outcome.result.copy(debug = rule.debug))
                            return
                        }
                        ModelOutcome.NotMatched -> {
                            finish(requestId, callback, fallback(rule, retrieved, "本地模型判断题库没有可靠答案"))
                            return
                        }
                    }
                } catch (error: Throwable) {
                    localFailed = true
                    if (error is OutOfMemoryError) {
                        failureReason = "本地模型内存不足，已卸载"
                        releaseLocalModel()
                    } else {
                        failureReason = error.message ?: "本地推理失败"
                    }
                } finally {
                    ticker?.let { main.removeCallbacks(it) }
                }
            } else if (model == null) {
                localFailed = true
                failureReason = "未选择本地模型"
            } else {
                localFailed = true
                failureReason = "本地推理库不可用"
            }

            if (!isActive(requestId)) return
            if (localFailed && settings.apiEnabled && settings.apiBaseUrl.isNotBlank()) {
                stage(requestId, callback, "API 请求中…")
                try {
                    val raw = withTimeout(API_TIMEOUT_SECONDS) { requestApi(buildPrompt(retrieved)) }
                    when (val outcome = parseModelAnswer(raw, retrieved, "API")) {
                        is ModelOutcome.Matched -> {
                            finish(requestId, callback, outcome.result.copy(debug = rule.debug))
                            return
                        }
                        ModelOutcome.NotMatched -> {
                            finish(requestId, callback, fallback(rule, retrieved, "API 判断题库没有可靠答案"))
                            return
                        }
                    }
                } catch (error: Throwable) {
                    failureReason = "API 失败：${error.message ?: "请求异常"}"
                }
            }

            val detail = failureReason.ifBlank { "未命中高置信规则答案" }
            finish(requestId, callback, fallback(rule, retrieved, detail))
        } catch (error: Throwable) {
            val reason = error.message ?: error.javaClass.simpleName
            finish(requestId, callback, fallback(rule, retrieval, "查题失败：$reason"))
        } finally {
            scheduleIdleRelease()
        }
    }

    /** Releases the native model when idle, unless performance mode keeps it resident. */
    private fun scheduleIdleRelease() {
        if (settings.perfMode) return
        idleTask?.cancel(false)
        idleTask = try {
            idleExecutor.schedule({
                if (activeRequest == null && !settings.perfMode && !LlmRuntime.isGenerating) {
                    releaseLocalModel()
                }
            }, IDLE_RELEASE_SECONDS, TimeUnit.SECONDS)
        } catch (error: RejectedExecutionException) {
            null
        }
    }

    private fun releaseLocalModel() {
        runCatching { local?.close() }
    }

    /** Keeps the floating panel informed while a cold model load or a long generation runs. */
    private fun startStageTicker(requestId: String, label: String, callback: Callback): Runnable {
        val start = SystemClock.elapsedRealtime()
        val runnable = object : Runnable {
            override fun run() {
                if (!isActive(requestId)) return
                val seconds = (SystemClock.elapsedRealtime() - start) / 1000
                callback.onStage(requestId, "$label（${seconds} 秒）")
                main.postDelayed(this, 2000)
            }
        }
        main.post(runnable)
        return runnable
    }

    private fun <T> withTimeout(seconds: Long, block: () -> T): T {
        val future = inferenceExecutor.submit(Callable { block() })
        try {
            return future.get(seconds, TimeUnit.SECONDS)
        } catch (timeout: TimeoutException) {
            future.cancel(true)
            local?.cancel()
            throw IllegalStateException("推理超时，请重试")
        } catch (error: ExecutionException) {
            val cause = error.cause
            if (cause is Exception) throw cause
            throw IllegalStateException(cause?.message ?: "本地推理失败")
        } finally {
            if (future.isDone) future.cancel(true)
        }
    }

    private fun fallback(
        rule: AnalysisResult,
        retrieval: Retrieval?,
        reason: String
    ): AnalysisResult {
        val candidates = if (rule.candidates.isNotEmpty()) {
            rule.candidates.take(2)
        } else {
            retrieval?.candidates.orEmpty().take(2)
        }
        val hasCandidates = candidates.isNotEmpty()
        val status = if (rule.status == MatchStatus.NONE && hasCandidates) {
            MatchStatus.UNCERTAIN
        } else {
            rule.status
        }
        val detail = buildString {
            if (rule.detail.isNotBlank()) append(rule.detail).append("\n\n")
            append(reason)
            if (hasCandidates) append("\n候选题已保留，请核对后重拍或手动输入")
        }
        return rule.copy(status = status, detail = detail, candidates = candidates)
    }

    private sealed class ModelOutcome {
        data class Matched(val result: AnalysisResult) : ModelOutcome()
        object NotMatched : ModelOutcome()
    }

    private fun parseModelAnswer(raw: String, retrieval: Retrieval, source: String): ModelOutcome {
        val objectJson = JSONObject(raw.trim())
        val fields = listOf("matched", "bank_id", "answer_letter", "answer_text", "confidence", "reason")
        require(fields.all { objectJson.has(it) }) { "模型 JSON 字段不完整" }
        if (!objectJson.getBoolean("matched")) return ModelOutcome.NotMatched

        val bankId = objectJson.getString("bank_id").trim().removePrefix("#")
        require(bankId.isNotBlank()) { "缺少 bank_id" }
        val candidate = retrieval.candidates.firstOrNull {
            it.number.toString() == bankId
        } ?: throw IllegalStateException("bank_id 不在召回候选中")

        val confidence = objectJson.getDouble("confidence")
        require(confidence.isFinite() && confidence in 0.5..1.0) { "置信度不足或超出范围" }

        val currentOptions = retrieval.options
        val rawLetters = objectJson.getString("answer_letter").trim()
        require(rawLetters.matches(Regex("[A-Ea-e]{0,5}"))) { "答案字母格式错误" }
        val letters = rawLetters.uppercase().toSet().sorted().joinToString("")
        val answerText = objectJson.getString("answer_text").trim()
        require(answerText.isNotBlank()) { "答案文本为空" }
        val answerLetters: String
        val display: String

        if (candidate.question.type == "blank") {
            require(currentOptions.isEmpty() && letters.isEmpty()) { "填空题题型或答案格式不符" }
            val expected = normalize(candidate.question.answer)
            val actual = normalize(answerText)
            require(expected.isNotBlank() && actual.contains(expected)) {
                "填空答案与候选题库不一致"
            }
            answerLetters = ""
            display = answerText
        } else {
            require(currentOptions.isNotEmpty()) { "选择题当前屏幕没有可用选项" }
            require(letters.isNotBlank()) { "答案字母为空" }
            if (candidate.question.type == "single") {
                require(letters.length == 1) { "答案字母数量与单选题不符" }
            }
            require(letters.all { currentOptions.containsKey(it.toString()) }) { "答案字母不在当前屏幕选项中" }
            val normalizedAnswer = normalize(answerText)
            val matchesText = letters.all { letter ->
                val expected = normalize(currentOptions[letter.toString()].orEmpty())
                expected.isNotBlank() && normalizedAnswer.contains(expected)
            }
            require(matchesText) { "答案文本与当前选项不一致" }
            answerLetters = letters
            display = letters.map { letter ->
                "$letter. ${currentOptions[letter.toString()]}"
            }.joinToString("  ")
        }

        val reason = objectJson.getString("reason").ifBlank { "依据候选题与当前选项映射" }
        return ModelOutcome.Matched(
            AnalysisResult(
                MatchStatus.CONFIDENT,
                answer = display,
                answerLetters = answerLetters,
                detail = "$source：$reason",
                candidates = retrieval.candidates,
                matched = candidate.question
            )
        )
    }

    private fun buildPrompt(retrieval: Retrieval): String {
        val prompt = StringBuilder()
        prompt.append("你是严格的离线题库答题器。只能使用下面给出的候选题，不能编造、不能使用外部知识。\n")
        prompt.append("先理解当前问法（问人、会议、概念、数字或特点），再把候选知识点映射到当前屏幕的选项文字。\n")
        prompt.append("禁止照抄候选题的原始答案字母；当前屏幕没有对应选项或无法确定时，matched 必须为 false。\n")
        prompt.append("只输出一个 JSON 对象，不要 Markdown，不要解释其他内容：\n")
        prompt.append("{\"matched\":true,\"bank_id\":\"\",\"answer_letter\":\"\",\"answer_text\":\"\",\"confidence\":0.0,\"reason\":\"\"}\n")
        prompt.append("bank_id 必须是候选题号；answer_letter 必须是当前屏幕实际存在的字母；answer_text 必须是当前屏幕选项文字，填空题才写文字答案。\n\n")
        prompt.append("当前清洗后的题干：\n").append(retrieval.question).append("\n\n")
        if (retrieval.options.isNotEmpty()) {
            prompt.append("当前屏幕选项：\n")
            retrieval.options.forEach { (letter, text) -> prompt.append(letter).append(". ").append(text).append("\n") }
            prompt.append("\n")
        }
        prompt.append("候选题库（只可使用以下内容）：\n")
        retrieval.candidates.forEach { candidate ->
            val question = candidate.question
            prompt.append("#").append(candidate.number).append(" 题干：").append(question.question).append("\n")
            question.options.forEachIndexed { index, option ->
                prompt.append(('A' + index)).append(". ").append(option).append(" ")
            }
            if (question.options.isNotEmpty()) prompt.append("\n")
            prompt.append("答案：").append(question.answer).append("\n\n")
        }
        prompt.append("请根据候选题判断并输出 JSON。")
        return prompt.toString()
    }

    private fun requestApi(prompt: String): String {
        val base = settings.apiBaseUrl.trim().trimEnd('/')
        require(base.startsWith("https://")) { "API 地址必须使用 HTTPS" }
        val url = URL("$base/chat/completions")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = 25000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            if (settings.apiKey.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${settings.apiKey}")
            }
        }
        try {
            val body = JSONObject().apply {
                put("model", settings.apiModel.ifBlank { "gpt-4o-mini" })
                put("temperature", 0)
                put("max_tokens", 350)
                put("messages", org.json.JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "system")
                        put("content", "你只输出题库答题 JSON，不能编造。")
                    })
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", prompt)
                    })
                })
            }.toString()
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            require(code in 200..299) { "HTTP $code ${response.take(160)}" }
            val json = JSONObject(response)
            return json.getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
        } finally {
            connection.disconnect()
        }
    }

    private fun normalize(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }

    private companion object {
        const val COLD_TIMEOUT_SECONDS = 120L
        const val WARM_TIMEOUT_SECONDS = 60L
        const val API_TIMEOUT_SECONDS = 30L
        const val IDLE_RELEASE_SECONDS = 90L
    }
}
