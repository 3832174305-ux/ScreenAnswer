package com.example.screenanswer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Question(
    val type: String,
    val question: String,
    val options: List<String>,
    val answer: String,
    val explanation: String = "",
    val keywords: List<String> = emptyList()
) {
    fun answerTexts(): List<String> {
        if (type == "blank") return listOf(answer)
        val texts = answer.toList().mapNotNull { letter ->
            options.getOrNull(letter - 'A')
        }
        return texts.ifEmpty { listOf(answer) }
    }
}

data class Candidate(val question: Question, val score: Double, val number: Int = 0)

enum class MatchStatus { CONFIDENT, UNCERTAIN, NONE, EMPTY }

data class AnalysisResult(
    val status: MatchStatus,
    val answer: String = "",
    val answerLetters: String = "",
    val detail: String = "",
    val candidates: List<Candidate> = emptyList(),
    val matched: Question? = null,
    val debug: String = ""
)

data class ImportResult(val success: Int, val skipped: Int, val total: Int)

data class Retrieval(
    val question: String,
    val options: Map<String, String>,
    val candidates: List<Candidate>
)

class QuestionBank(context: Context) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("question_bank", Context.MODE_PRIVATE)
    private val file = File(app.filesDir, "questions.json")
    private val questions = mutableListOf<Question>()
    private val keywordCache = HashMap<String, Set<String>>()

    init {
        load()
    }

    fun size(): Int = questions.size

    fun isEmpty(): Boolean = questions.isEmpty()

    fun reload() {
        load()
    }

    fun all(): List<Question> = questions

    fun answerOf(question: Question): String = question.answer

    fun fileName(): String = prefs.getString(KEY_NAME, "") ?: ""

    fun importedAt(): Long = prefs.getLong(KEY_TIME, 0L)

    fun importText(text: String, fileName: String): ImportResult {
        var success = 0
        var skipped = 0
        var header: List<String>? = null

        text.lineSequence().forEach { rawLine ->
            val line = rawLine.removePrefix("\uFEFF").trim()
            if (line.isEmpty()) return@forEach
            if (header == null && line.contains("题干") && line.contains("答案")) {
                header = splitLine(line)
                return@forEach
            }
            val question = parseLine(line, header)
            if (question == null) {
                skipped++
            } else {
                val existing = questions.indexOfFirst { key(it.question) == key(question.question) }
                if (existing >= 0) questions[existing] = question else questions.add(question)
                success++
            }
        }

        keywordCache.clear()
        if (success > 0) {
            save()
            prefs.edit()
                .putString(KEY_NAME, fileName)
                .putLong(KEY_TIME, System.currentTimeMillis())
                .apply()
        }
        return ImportResult(success, skipped, questions.size)
    }

    fun setAnswer(question: Question, rawAnswer: String): Boolean {
        val index = questions.indexOfFirst { key(it.question) == key(question.question) }
        if (index < 0) return false
        val answer = cleanAnswer(questions[index].type, rawAnswer)
        if (answer.isEmpty()) return false
        questions[index] = questions[index].copy(answer = answer)
        keywordCache.clear()
        save()
        return true
    }

    fun delete(question: Question): Boolean {
        val removed = questions.removeAll { key(it.question) == key(question.question) }
        if (removed) {
            keywordCache.clear()
            save()
        }
        return removed
    }

    fun clear() {
        questions.clear()
        keywordCache.clear()
        save()
        prefs.edit().clear().apply()
    }

    fun retrieve(ocrText: String, limit: Int = 12): Retrieval {
        val screen = parseScreen(ocrText)
        val candidates = questions.map { question ->
            question to scoreQuestion(question, screen)
        }.sortedByDescending { it.second.score }
            .take(limit.coerceIn(1, 15))
            .map { pair ->
                Candidate(
                    pair.first,
                    pair.second.score,
                    questions.indexOfFirst { key(it.question) == key(pair.first.question) } + 1
                )
            }
        return Retrieval(screen.question, screen.options, candidates)
    }

    fun analyze(ocrText: String): AnalysisResult {
        if (questions.isEmpty()) return AnalysisResult(MatchStatus.EMPTY)
        if (ocrText.isBlank()) return AnalysisResult(MatchStatus.NONE)

        val screen = parseScreen(ocrText)
        val scored = questions.map { question ->
            question to scoreQuestion(question, screen)
        }.sortedByDescending { it.second.score }

        val top = scored.firstOrNull() ?: return AnalysisResult(MatchStatus.NONE)
        val topDetail = top.second
        val eligible = topDetail.score >= MIN_SCORE ||
            (topDetail.highHits >= 2 && topDetail.coverage >= 0.30) ||
            topDetail.cross

        val candidates = scored.take(3).map { pair ->
            Candidate(
                pair.first,
                pair.second.score,
                questions.indexOfFirst { key(it.question) == key(pair.first.question) } + 1
            )
        }
        val debug = buildDebug(screen, top.first, topDetail.score)

        if (!eligible) {
            return AnalysisResult(MatchStatus.NONE, candidates = candidates, debug = debug)
        }

        val margin = topDetail.score - (scored.getOrNull(1)?.second?.score ?: 0.0)
        val confident = (topDetail.score >= CONFIDENT_SCORE && (margin >= 0.06 || topDetail.score >= 0.80)) ||
            (topDetail.cross && margin >= 0.10)

        if (!confident) {
            return AnalysisResult(
                MatchStatus.UNCERTAIN,
                detail = "匹配不确定，请核对候选或重拍",
                candidates = candidates,
                debug = debug
            )
        }

        val derived = deriveAnswer(top.first, screen)
            ?: return AnalysisResult(
                MatchStatus.UNCERTAIN,
                detail = "答案无法确定，请核对候选或重拍",
                candidates = candidates,
                debug = debug
            )

        val question = top.first
        val keywordText = question.keywords.ifEmpty {
            keywordsOf(question).take(8).toList()
        }.joinToString("、")
        val detail = buildString {
            append(question.explanation.ifBlank { "已匹配题库：${question.question}" })
            if (keywordText.isNotBlank()) append("\n考点：$keywordText")
            append("\n\n")
            append(debug)
        }
        return AnalysisResult(
            MatchStatus.CONFIDENT,
            answer = if (question.type == "multiple") derived.letters else derived.display,
            answerLetters = derived.letters,
            detail = detail,
            candidates = candidates,
            matched = question,
            debug = debug
        )
    }

    private fun buildDebug(
        screen: ScreenDoc,
        question: Question,
        score: Double
    ): String {
        val bankKeywords = keywordsOf(question)
        val matched = screen.keywords.filter { keyword ->
            bankKeywords.any {
                it == keyword || (keyword.length >= 3 && (it.contains(keyword) || keyword.contains(it)))
            }
        }.take(8)
        val number = questions.indexOfFirst { key(it.question) == key(question.question) } + 1
        return buildString {
            append("题干：${screen.question.take(52)}")
            append("\n命中：#$number · 得分 ${(score * 100).toInt()}%")
            append("\n关键词：${matched.joinToString("、").ifBlank { "无" }}")
        }
    }

    private data class ScreenDoc(
        val question: String,
        val options: Map<String, String>,
        val keywords: Set<String>
    )

    private data class Derived(val letters: String, val display: String)

    private data class ScoreDetail(
        val score: Double,
        val highHits: Int,
        val coverage: Double,
        val cross: Boolean
    )

    private fun parseScreen(text: String): ScreenDoc {
        val lines = text.lines()
            .map { it.trim().trimStart('<', '>', '|') }
            .filter { it.isNotEmpty() && !isNoiseLine(it) }

        val options = linkedMapOf<String, String>()
        var pendingLetter: String? = null
        val questionParts = mutableListOf<String>()

        for (line in lines) {
            val matches = OPTION_MARKER.findAll(line).toList()
            if (matches.isEmpty()) {
                val pending = pendingLetter
                if (pending != null) {
                    options[pending] = line.trim()
                    pendingLetter = null
                } else {
                    val itemMatches = COMBINATION_MARKER.findAll(line).toList()
                    val itemParts = itemMatches.mapIndexed { index, match ->
                        val start = match.range.last + 1
                        val end = itemMatches.getOrNull(index + 1)?.range?.first ?: line.length
                        match.value to line.substring(start.coerceAtMost(line.length), end).trim()
                    }
                    val isCombinationLine = itemParts.isNotEmpty() &&
                        (itemMatches.first().range.first == 0 || itemParts.size >= 2) &&
                        itemParts.any { it.second.isNotEmpty() }
                    if (isCombinationLine) {
                        val before = line.substring(0, itemMatches.first().range.first).trim()
                        if (before.isNotEmpty() && !isNoiseLine(before)) questionParts.add(before)
                        itemParts.forEach { (marker, value) ->
                            if (value.isNotEmpty()) questionParts.add("$marker $value")
                        }
                    } else {
                        questionParts.add(line)
                    }
                }
                continue
            }

            pendingLetter = null
            val before = line.substring(0, matches.first().range.first).trim()
            if (before.isNotEmpty() && !isNoiseLine(before)) questionParts.add(before)

            matches.forEachIndexed { index, match ->
                val letter = match.groupValues[1].uppercase()
                val start = match.range.last + 1
                val end = if (index + 1 < matches.size) {
                    matches[index + 1].range.first
                } else {
                    line.length
                }
                val value = line.substring(start.coerceAtMost(line.length), end).trim()
                options[letter] = value
                if (value.isEmpty()) pendingLetter = letter
            }
        }

        val question = questionParts.joinToString(" ").trim().ifBlank { text }
        val keywords = extractEntities(question + " " + options.values.joinToString(" "))
        return ScreenDoc(question, options, keywords)
    }

    private fun isNoiseLine(line: String): Boolean {
        val text = line.trim()
        if (text.isEmpty()) return true
        if (text.length == 1) {
            val ch = text[0]
            if (!ch.isLetterOrDigit()) return true
            if (ch.isDigit()) return true
            if (ch.uppercaseChar() in 'A'..'Z') return true
        }
        if (Regex("^\\d{1,2}:\\d{2}(:\\d{2})?\\b.*$").matches(text)) return true
        if (Regex("^\\d{1,3}%$").matches(text)) return true
        if (Regex("^[\\d\\s]{1,5}$").matches(text)) return true
        if (Regex("^[<>=~^_|/\\\\·•\\-—\\s]+$").matches(text)) return true
        if (Regex("^下列选项\\s*[:：]?\\s*$").matches(text)) return true
        if (Regex("^(正确答案|参考答案)\\s*[:：]?\\s*[A-Ea-e0-9①②③④⑤,，、\\s]*$").matches(text)) {
            return true
        }
        if (Regex("^(答案解析)\\s*[:：]?.*$").matches(text)) return true
        if (text.contains("屏幕共享中") || text.contains("教师批阅") ||
            text.contains("继续问") || text.contains("AI讲解") || text.contains("作业详情")
        ) {
            return true
        }
        if (Regex("^[（(]?(单选|多选|填空|判断)题\\s*[,，、].*").containsMatchIn(text)) return true
        if (Regex("^\\d+\\s*[.．、]\\s*[（(]?(单选|多选|填空|判断)题.*").containsMatchIn(text)) return true
        if ((text.contains("单选题") || text.contains("多选题") || text.contains("填空题")) &&
            Regex(".*\\d+(\\.\\d+)?\\s*分.*").matches(text)
        ) {
            return true
        }
        return false
    }

    private fun scoreQuestion(question: Question, screen: ScreenDoc): ScoreDetail {
        val bankQuestion = normalize(question.question)
        val screenQuestion = normalize(screen.question)
        val bankKeywords = keywordsOf(question)
        val explicit = question.keywords.map { normalize(it) }.filter { it.isNotEmpty() }.toSet()
        val answerTexts = question.answerTexts().map { normalize(it) }.filter { it.isNotEmpty() }
        val bankOptions = question.options.map { normalize(it) }.filter { it.isNotEmpty() }
        val screenOptions = screen.options.values.map { normalize(it) }.filter { it.isNotEmpty() }

        var score = 0.0
        score += 0.22 * similarity(screenQuestion, bankQuestion)

        val questionAnswer = answerTexts.maxOfOrNull { similarity(screenQuestion, it) } ?: 0.0
        score += 0.15 * questionAnswer

        val optionQuestion = screenOptions.maxOfOrNull { similarity(it, bankQuestion) } ?: 0.0
        score += 0.18 * optionQuestion

        val optionAnswer = screenOptions.maxOfOrNull { option ->
            answerTexts.maxOfOrNull { similarity(option, it) } ?: 0.0
        } ?: 0.0
        score += 0.20 * optionAnswer

        val optionOption = screenOptions.maxOfOrNull { option ->
            bankOptions.maxOfOrNull { similarity(option, it) } ?: 0.0
        } ?: 0.0
        score += 0.05 * optionOption

        val coverage = keywordCoverage(screen.keywords, bankKeywords, explicit)
        score += 0.20 * coverage

        val answerInScreenQuestion = answerTexts.any { it.length >= 2 && screenQuestion.contains(it) }
        val optionInBankQuestion = screenOptions.any { it.length >= 2 && bankQuestion.contains(it) }
        if (answerInScreenQuestion) score += 0.16
        if (optionInBankQuestion) score += 0.14
        if (answerInScreenQuestion && optionInBankQuestion) score += 0.10
        if (optionAnswer >= 0.9) score += 0.08

        val highHits = screen.keywords.count { keyword ->
            (keyword.length >= 4 || explicit.contains(keyword)) &&
                bankKeywords.any { it == keyword || it.contains(keyword) || keyword.contains(it) }
        }
        return ScoreDetail(
            score.coerceAtMost(1.0),
            highHits,
            coverage,
            answerInScreenQuestion && optionInBankQuestion
        )
    }

    private fun deriveAnswer(question: Question, screen: ScreenDoc): Derived? {
        val kind = detectKind(screen.question)
        val bankQuestion = normalize(question.question)
        val answerTexts = question.answerTexts()
        val explicit = question.keywords.map { normalize(it) }.filter { it.isNotEmpty() }

        if (screen.options.isNotEmpty()) {
            val scored = screen.options.map { (letter, text) ->
                letter to optionScore(text, question, answerTexts, bankQuestion, explicit, kind)
            }
            val maxScore = scored.maxOfOrNull { it.second } ?: 0.0
            if (maxScore < 1.1) return null

            if (question.type == "multiple") {
                val selected = scored.filter { it.second >= maxOf(1.1, maxScore * 0.65) }
                    .sortedBy { it.first }
                if (selected.isEmpty()) return null
                val letters = selected.joinToString("") { it.first }
                val display = selected.joinToString("  ") { pair ->
                    "${pair.first}. ${screen.options[pair.first]}"
                }
                return Derived(letters, display)
            }

            val sorted = scored.sortedByDescending { it.second }
            val best = sorted.first()
            val second = sorted.getOrNull(1)?.second ?: 0.0
            if (best.second < 1.1 || best.second - second < 0.25) return null
            return Derived(best.first, "${best.first}. ${screen.options[best.first]}")
        }

        val text = when (kind) {
            AnswerKind.PERSON -> personEntity(question, explicit)
            AnswerKind.YEAR -> Regex("(?:19|20)\\d{2}")
                .find(question.question + " " + question.answer)?.value
                ?: answerTexts.firstOrNull().orEmpty()

            else -> answerTexts.firstOrNull().orEmpty().ifBlank { explicit.firstOrNull().orEmpty() }
        }
        if (text.isBlank()) return null
        return Derived("", text)
    }

    private fun optionScore(
        text: String,
        question: Question,
        answerTexts: List<String>,
        bankQuestion: String,
        explicit: List<String>,
        kind: AnswerKind
    ): Double {
        val target = normalize(text)
        if (target.isEmpty()) return 0.0
        var score = 0.0

        answerTexts.forEach { answer ->
            val sim = similarity(target, normalize(answer))
            if (sim >= 0.85) score = maxOf(score, 3.0)
            else if (sim >= 0.55) score = maxOf(score, 1.4 * sim)
        }
        if (explicit.any { it == target }) {
            score = maxOf(score, 2.6)
        } else if (explicit.any { it.length >= 2 && (it.contains(target) || target.contains(it)) }) {
            score = maxOf(score, 2.0)
        }
        if (target.length >= 2 && bankQuestion.contains(target)) score = maxOf(score, 1.5)
        if (question.options.any { similarity(target, normalize(it)) >= 0.85 }) score = maxOf(score, 1.4)
        score += 0.6 * keywordCoverage(extractEntities(text), keywordsOf(question), explicit.toSet())

        when (kind) {
            AnswerKind.PERSON -> {
                if (looksLikePerson(text)) score += 1.0 else if (isConceptLike(text)) score -= 0.8
            }

            AnswerKind.CONCEPT -> {
                if (answerTexts.any { similarity(target, normalize(it)) >= 0.8 }) score += 0.8
                if (looksLikePerson(text)) score -= 0.6
            }

            AnswerKind.YEAR -> {
                if (target.any { it.isDigit() }) score += 0.8
            }

            else -> Unit
        }
        return score.coerceAtLeast(0.0)
    }

    private fun personEntity(question: Question, explicit: List<String>): String {
        question.answerTexts().firstOrNull { looksLikePerson(it) }?.let { return it }
        explicit.firstOrNull { looksLikePerson(it) }?.let { return it }
        Regex("[A-Za-z\\u4e00-\\u9fa5]+(?:[·•][A-Za-z\\u4e00-\\u9fa5]+)+")
            .find(question.question)?.value?.let { return it }
        Regex("([\\u4e00-\\u9fa5]{2,4})(?:教授|学者|科学家|之父|提出|团队)")
            .find(question.question)?.groupValues?.getOrNull(1)?.let { return it }
        return question.answerTexts().firstOrNull().orEmpty()
    }

    private fun detectKind(question: String): AnswerKind {
        val text = normalize(question)
        if (text.contains("哪一年") || text.contains("哪年") || text.contains("何时") ||
            text.contains("年份") || (text.contains("年") && text.contains("哪"))
        ) {
            return AnswerKind.YEAR
        }
        val personWords = listOf(
            "谁", "哪位", "教授", "学者", "科学家", "之父", "提出者", "创始人",
            "发明家", "作者", "人物"
        )
        if (personWords.any { text.contains(it) }) return AnswerKind.PERSON
        val conceptWords = listOf(
            "概念", "技术", "什么", "标志", "突破", "术语", "理论", "模型",
            "算法", "方法", "系统", "领域", "名称"
        )
        if (conceptWords.any { text.contains(it) }) return AnswerKind.CONCEPT
        return AnswerKind.UNKNOWN
    }

    private fun looksLikePerson(text: String): Boolean {
        val raw = text.trim()
        if (raw.contains('·') || raw.contains('•')) return true
        val normalized = normalize(raw)
        if (normalized.length !in 2..6) return false
        if (normalized.any { it.isDigit() }) return false
        if (CONCEPT_SUFFIXES.any { normalized.endsWith(it) }) return false
        if (normalized.length <= 4) return true
        val particles = "阿尔斯诺夫森德拉里克特弗洛普希金"
        return normalized.any { it in particles }
    }

    private fun isConceptLike(text: String): Boolean {
        val normalized = normalize(text)
        return CONCEPT_SUFFIXES.any { normalized.endsWith(it) }
    }

    private fun keywordCoverage(
        screenKeywords: Set<String>,
        bankKeywords: Set<String>,
        explicit: Set<String>
    ): Double {
        if (screenKeywords.isEmpty()) return 0.0
        var total = 0.0
        var hit = 0.0
        for (keyword in screenKeywords) {
            if (keyword.length < 2) continue
            val weight = when {
                explicit.contains(keyword) -> 2.5
                keyword.length >= 5 -> 2.0
                keyword.length >= 4 -> 1.4
                else -> 1.0
            }
            total += weight
            when {
                bankKeywords.contains(keyword) -> hit += weight
                bankKeywords.any { it.contains(keyword) || keyword.contains(it) } -> hit += weight * 0.6
            }
        }
        return if (total == 0.0) 0.0 else (hit / total).coerceAtMost(1.0)
    }

    private fun keywordsOf(question: Question): Set<String> {
        return keywordCache.getOrPut(key(question.question)) {
            val result = linkedSetOf<String>()
            question.keywords.map { normalize(it) }.filter { it.isNotEmpty() }.forEach { result.add(it) }
            val raw = question.question + " " + question.options.joinToString(" ") + " " +
                question.answer + " " + question.explanation
            Regex("(?:19|20)\\d{2}年?").findAll(raw).forEach { result.add(normalize(it.value)) }
            Regex("[A-Za-z][A-Za-z0-9+#._-]{1,}").findAll(raw).forEach {
                if (it.value.length >= 2) result.add(it.value.lowercase())
            }
            Regex("[“\"「『]([^”\"」』]{2,20})[”\"」』]").findAll(raw).forEach {
                addUseful(result, normalize(it.groupValues[1]))
            }
            Regex("[A-Za-z\\u4e00-\\u9fa5]+(?:[·•][A-Za-z\\u4e00-\\u9fa5]+)+")
                .findAll(raw).forEach { addUseful(result, normalize(it.value)) }
            question.options.forEach { addUseful(result, normalize(it)) }
            if (question.type == "blank") addUseful(result, normalize(question.answer))

            val normalizedQuestion = normalize(question.question)
            for (length in 2..4) {
                if (normalizedQuestion.length < length) continue
                for (index in 0..normalizedQuestion.length - length) {
                    addUseful(result, normalizedQuestion.substring(index, index + length))
                }
            }
            prune(result)
        }
    }

    private fun extractEntities(text: String): Set<String> {
        val result = linkedSetOf<String>()
        Regex("(?:19|20)\\d{2}年?").findAll(text).forEach { result.add(normalize(it.value)) }
        Regex("[A-Za-z][A-Za-z0-9+#._-]{1,}").findAll(text).forEach {
            if (it.value.length >= 2) result.add(it.value.lowercase())
        }
        Regex("[“\"「『]([^”\"」』]{2,20})[”\"」』]").findAll(text).forEach {
            addUseful(result, normalize(it.groupValues[1]))
        }
        Regex("[A-Za-z\\u4e00-\\u9fa5]+(?:[·•][A-Za-z\\u4e00-\\u9fa5]+)+")
            .findAll(text).forEach { addUseful(result, normalize(it.value)) }

        val normalizedText = normalize(text)
        for (length in 2..4) {
            if (normalizedText.length < length) continue
            for (index in 0..normalizedText.length - length) {
                addUseful(result, normalizedText.substring(index, index + length))
            }
        }
        return prune(result)
    }

    private fun addUseful(target: MutableSet<String>, value: String) {
        if (value.length < 2 || value.length > 10) return
        if (value in STOP_WORDS) return
        if (value.all { it.isDigit() } && value.length != 4) return
        target.add(value)
    }

    private fun prune(values: MutableSet<String>): Set<String> {
        val ordered = values.sortedByDescending { it.length }
        val kept = mutableListOf<String>()
        for (value in ordered) {
            if (kept.none { it.contains(value) }) kept.add(value)
            if (kept.size >= 40) break
        }
        return kept.toSet()
    }

    private fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        if (a.length >= 3 && b.length >= 3 && (a.contains(b) || b.contains(a))) {
            val smaller = minOf(a.length, b.length).toDouble()
            val larger = maxOf(a.length, b.length).toDouble()
            return 0.9 + 0.1 * smaller / larger
        }
        return dice(a, b)
    }

    private fun dice(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return 0.0
        val counts = HashMap<String, Int>()
        for (i in 0 until a.length - 1) {
            val gram = a.substring(i, i + 2)
            counts[gram] = (counts[gram] ?: 0) + 1
        }
        var overlap = 0
        for (i in 0 until b.length - 1) {
            val gram = b.substring(i, i + 2)
            val left = counts[gram] ?: 0
            if (left > 0) {
                overlap++
                counts[gram] = left - 1
            }
        }
        return 2.0 * overlap / ((a.length - 1) + (b.length - 1))
    }

    private fun parseLine(line: String, header: List<String>?): Question? {
        val parts = splitLine(line)
        if (parts.size < 2) return null

        if (header != null) {
            val typeIndex = header.indexOfFirst { it.contains("题型") || it.contains("类型") }
            val questionIndex = header.indexOfFirst { it.contains("题干") || it.contains("题目") }
            val answerIndex = header.indexOfFirst { it.contains("答案") }
            if (typeIndex < 0 || questionIndex < 0 || answerIndex < 0) return null
            val type = mapType(parts.getOrNull(typeIndex).orEmpty()) ?: return null
            val questionText = parts.getOrNull(questionIndex)?.trim().orEmpty()
            if (questionText.isEmpty()) return null
            val answerRaw = parts.getOrNull(answerIndex).orEmpty()
            val keywordIndex = header.indexOfFirst { it.contains("关键词") || it.contains("考点") }
            val keywords = if (keywordIndex >= 0) {
                splitKeywords(parts.getOrNull(keywordIndex).orEmpty())
            } else {
                emptyList()
            }
            val options = mutableListOf<String>()
            if (type != "blank") {
                for (letter in listOf("A", "B", "C", "D", "E")) {
                    val index = header.indexOfFirst {
                        val cell = it.trim().uppercase()
                        cell == letter || cell.endsWith(letter)
                    }
                    if (index >= 0) options.add(parts.getOrNull(index)?.trim().orEmpty())
                }
                while (options.isNotEmpty() && options.last().isEmpty()) options.removeAt(options.size - 1)
            }
            return buildQuestion(type, questionText, options, answerRaw, keywords)
        }

        val type = mapType(parts[0]) ?: return null
        val questionText = parts[1].trim()
        if (questionText.isEmpty()) return null

        if (type == "blank") {
            val answer = parts.getOrNull(2)?.trim().orEmpty()
            if (answer.isEmpty()) return null
            val keywords = if (parts.size > 3) splitKeywords(parts.drop(3).joinToString(" ")) else emptyList()
            return buildQuestion(type, questionText, emptyList(), answer, keywords)
        }

        val answerIndex = parts.indices.reversed().firstOrNull {
            parts[it].matches(Regex("[A-Ea-e]{1,5}"))
        } ?: return null
        if (answerIndex < 2) return null
        val answer = parts[answerIndex]
        val options = parts.subList(2, answerIndex).map { it.trim() }.filter { it.isNotEmpty() }.take(5)
        if (options.isEmpty()) return null
        val keywords = if (answerIndex + 1 < parts.size) {
            splitKeywords(parts.drop(answerIndex + 1).joinToString(" "))
        } else {
            emptyList()
        }
        return buildQuestion(type, questionText, options, answer, keywords)
    }

    private fun buildQuestion(
        type: String,
        questionText: String,
        options: List<String>,
        answerRaw: String,
        keywords: List<String>
    ): Question? {
        val answer = cleanAnswer(type, answerRaw)
        if (answer.isEmpty()) return null
        if (type != "blank") {
            if (options.isEmpty()) return null
            if (answer.any { it - 'A' >= options.size }) return null
        }
        return Question(type, questionText, options, answer, "", keywords.distinct())
    }

    private fun splitKeywords(text: String): List<String> =
        text.split(Regex("[，,;；/、|\\s]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun mapType(raw: String): String? = when (raw.trim()) {
        "单选", "单选题", "single" -> "single"
        "多选", "多选题", "multiple" -> "multiple"
        "填空", "填空题", "blank" -> "blank"
        else -> null
    }

    private fun splitLine(line: String): List<String> {
        val parts = when {
            line.contains('|') || line.contains('｜') -> line.split('|', '｜')
            line.contains('\t') -> line.split('\t')
            line.contains(',') -> line.split(',')
            else -> return emptyList()
        }
        return parts.map { it.trim() }
    }

    private fun cleanAnswer(type: String, raw: String): String {
        if (type == "single" || type == "multiple") {
            return raw.uppercase().filter { it in 'A'..'E' }.toSortedSet().joinToString("")
        }
        return raw.trim()
    }

    private fun load() {
        questions.clear()
        keywordCache.clear()
        if (!file.exists()) return
        runCatching {
            val array = JSONArray(file.readText())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val type = obj.optString("type")
                val questionText = obj.optString("question").trim()
                if (questionText.isEmpty()) continue
                val options = mutableListOf<String>()
                obj.optJSONArray("options")?.let {
                    for (j in 0 until it.length()) options.add(it.optString(j).trim())
                }
                val answer = cleanAnswer(type, obj.optString("answer"))
                if (answer.isEmpty()) continue
                val keywords = mutableListOf<String>()
                obj.optJSONArray("keywords")?.let {
                    for (j in 0 until it.length()) keywords.add(it.optString(j).trim())
                }
                questions.add(
                    Question(
                        type,
                        questionText,
                        options,
                        answer,
                        obj.optString("explanation"),
                        keywords.filter { it.isNotEmpty() }
                    )
                )
            }
        }
    }

    private fun save() {
        val array = JSONArray()
        questions.forEach { question ->
            array.put(JSONObject().apply {
                put("type", question.type)
                put("question", question.question)
                put("options", JSONArray(question.options))
                put("answer", question.answer)
                if (question.explanation.isNotEmpty()) put("explanation", question.explanation)
                if (question.keywords.isNotEmpty()) put("keywords", JSONArray(question.keywords))
            })
        }
        runCatching { file.writeText(array.toString()) }
    }

    private fun key(text: String): String = normalize(text)

    private fun normalize(text: String): String =
        text.lowercase().filter { it.isLetterOrDigit() }

    private enum class AnswerKind { PERSON, CONCEPT, YEAR, UNKNOWN }

    companion object {
        private const val MIN_SCORE = 0.45
        private const val CONFIDENT_SCORE = 0.58
        private const val KEY_NAME = "file_name"
        private const val KEY_TIME = "imported_at"
        private val OPTION_MARKER = Regex("(?<![A-Za-z0-9])([A-Ea-e])\\s*[.．、,，:：)）]")
        private val COMBINATION_MARKER = Regex("[①②③④⑤]")
        private val CONCEPT_SUFFIXES = listOf(
            "学习", "技术", "系统", "模型", "算法", "网络", "概念", "理论",
            "方法", "时代", "领域", "机器", "智能", "数据", "科学", "工程",
            "主义", "革命", "芯片", "计算", "识别", "语言", "平台", "框架"
        )
        private val STOP_WORDS = setOf(
            "下列", "关于", "什么", "哪些", "哪个", "的是", "属于", "包括",
            "主要", "特点", "作用", "影响", "可以", "通过", "用于", "称为",
            "标志", "突破", "实现", "进行", "具有", "一个", "这种", "其中",
            "以及", "而且", "或者", "不是", "正确", "错误", "答案", "选项",
            "题目", "的是", "是指", "是指"
        )
    }
}
