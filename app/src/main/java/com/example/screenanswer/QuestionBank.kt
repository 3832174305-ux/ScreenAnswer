package com.example.screenanswer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.ln

data class Question(
    val type: String,
    val question: String,
    val options: List<String>,
    val answer: String,
    val explanation: String = "",
    val keywords: List<String> = emptyList(),
    /** Source document the question was imported from. */
    val source: String = "",
    /** Chapter / module inside the source document. */
    val category: String = "",
    /** Display tags extracted from the stem, also searchable. */
    val tags: List<String> = emptyList()
) {
    fun answerTexts(): List<String> {
        if (type == "blank") return listOf(answer)
        val texts = answer.toList().mapNotNull { letter ->
            options.getOrNull(letter - 'A')
        }
        return texts.ifEmpty { listOf(answer) }
    }
}

data class CategoryCount(val name: String, val count: Int)

data class BankSource(
    val name: String,
    val importedAt: Long,
    val count: Int,
    val categories: List<CategoryCount>
)

data class Candidate(val question: Question, val score: Double, val number: Int = 0)

enum class MatchStatus { CONFIDENT, UNCERTAIN, NONE, EMPTY }

data class AnalysisResult(
    val status: MatchStatus,
    val answer: String = "",
    val answerLetters: String = "",
    val detail: String = "",
    val candidates: List<Candidate> = emptyList(),
    val matched: Question? = null,
    val debug: String = "",
    /** Options currently visible on screen, used to re-map the bank answer letters. */
    val screenOptions: Map<String, String> = emptyMap()
)

data class ImportResult(
    val success: Int,
    val skipped: Int,
    val total: Int,
    val source: String = "",
    val categories: Int = 0
)

data class Retrieval(
    val question: String,
    val options: Map<String, String>,
    val candidates: List<Candidate>
)

class QuestionBank(context: Context) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("question_bank", Context.MODE_PRIVATE)
    private val file = File(app.filesDir, "questions.json")
    private val sourceFile = File(app.filesDir, "bank_sources.json")
    private val sourceIndex = linkedMapOf<String, Long>()
    private val questions = mutableListOf<Question>()
    private val keywordCache = HashMap<String, Set<String>>()
    private val gramCache = HashMap<String, Set<String>>()
    private var idfCache: Map<String, Double>? = null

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
        var chapter = ""
        val now = System.currentTimeMillis()
        val source = fileName.trim().ifBlank { "题库文档" }

        text.lineSequence().forEach { rawLine ->
            val line = rawLine.removePrefix("\uFEFF").trim()
            if (line.isEmpty()) return@forEach
            if (header == null && line.contains("题干") && line.contains("答案")) {
                header = splitLine(line)
                return@forEach
            }
            val sectionTitle = chapterTitle(line)
            if (sectionTitle != null) {
                chapter = sectionTitle
                return@forEach
            }
            val parsed = parseLine(line, header)
            if (parsed == null) {
                skipped++
                return@forEach
            }
            val question = parsed.copy(
                source = source,
                category = parsed.category.ifBlank { chapter }.ifBlank { defaultCategory(parsed.type) },
                tags = if (parsed.tags.isEmpty()) autoTags(parsed) else parsed.tags
            )
            val existing = questions.indexOfFirst { key(it.question) == key(question.question) }
            if (existing >= 0) questions[existing] = question else questions.add(question)
            success++
        }

        if (success > 0) {
            invalidateCache()
            val categories = questions.filter { it.source == source }.map { it.category }.toSet().size
            sourceIndex[source] = now
            save()
            saveSources()
            prefs.edit()
                .putString(KEY_NAME, source)
                .putLong(KEY_TIME, now)
                .apply()
            return ImportResult(success, skipped, questions.size, source, categories)
        }
        return ImportResult(success, skipped, questions.size, source, 0)
    }

    /** Grouped view model for the main screen: source document -> categories -> questions. */
    fun sources(): List<BankSource> = questions
        .groupBy { it.source.ifBlank { "未分组题库" } }
        .map { (name, list) ->
            BankSource(
                name = name,
                importedAt = sourceIndex[name] ?: 0L,
                count = list.size,
                categories = list.groupBy { it.category.ifBlank { defaultCategory(it.type) } }
                    .map { CategoryCount(it.key, it.value.size) }
                    .sortedWith(compareBy({ CATEGORY_ORDER[it.name] ?: 99 }, { it.name }))
            )
        }
        .sortedWith(compareByDescending<BankSource> { it.importedAt }.thenBy { it.name })

    fun allCategories(): List<String> = sources()
        .flatMap { source -> source.categories.map { it.name } }
        .distinct()

    fun filter(
        query: String,
        source: String?,
        type: String?,
        category: String?
    ): List<Pair<Int, Question>> {
        val keyword = query.trim()
        return questions.withIndex()
            .filter { (_, item) ->
                (source == null || item.source == source) &&
                    (type == null || item.type == type) &&
                    (category == null || item.category == category) &&
                    (keyword.isEmpty() || matches(item, keyword))
            }
            .map { it.index + 1 to it.value }
    }

    fun countBySourceAndCategory(source: String, category: String): Int =
        questions.count { it.source == source && it.category == category }

    fun deleteAll(targets: Collection<Question>): Int {
        if (targets.isEmpty()) return 0
        val identity = Collections.newSetFromMap(IdentityHashMap<Question, Boolean>())
        identity.addAll(targets)
        val keys = targets.map { key(it.question) }.toSet()
        val before = questions.size
        questions.removeAll { it in identity || key(it.question) in keys }
        val removed = before - questions.size
        if (removed > 0) {
            invalidateCache()
            save()
        }
        return removed
    }

    fun moveAll(targets: Collection<Question>, category: String): Int {
        val target = category.trim()
        if (targets.isEmpty() || target.isEmpty()) return 0
        val identity = Collections.newSetFromMap(IdentityHashMap<Question, Boolean>())
        identity.addAll(targets)
        var moved = 0
        for (index in questions.indices) {
            val item = questions[index]
            if (item in identity) {
                questions[index] = item.copy(category = target)
                moved++
            }
        }
        if (moved > 0) {
            invalidateCache()
            save()
        }
        return moved
    }

    fun clearCategory(source: String, category: String): Int {
        val before = questions.size
        questions.removeAll { it.source == source && it.category == category }
        val removed = before - questions.size
        if (removed > 0) {
            invalidateCache()
            save()
        }
        return removed
    }

    fun clearSource(source: String): Int {
        val before = questions.size
        questions.removeAll { it.source == source }
        val removed = before - questions.size
        if (removed > 0) {
            invalidateCache()
            save()
            sourceIndex.remove(source)
            saveSources()
        }
        return removed
    }

    private fun matches(item: Question, keyword: String): Boolean {
        if (item.question.contains(keyword, true)) return true
        if (item.options.any { it.contains(keyword, true) }) return true
        if (item.answer.contains(keyword, true)) return true
        if (item.answerTexts().any { it.contains(keyword, true) }) return true
        if (item.tags.any { it.contains(keyword, true) }) return true
        if (item.keywords.any { it.contains(keyword, true) }) return true
        if (item.category.contains(keyword, true)) return true
        if (item.source.contains(keyword, true)) return true
        if (item.explanation.contains(keyword, true)) return true
        return false
    }

    fun setAnswer(question: Question, rawAnswer: String): Boolean {
        val index = questions.indexOfFirst { key(it.question) == key(question.question) }
        if (index < 0) return false
        val answer = cleanAnswer(questions[index].type, rawAnswer)
        if (answer.isEmpty()) return false
        questions[index] = questions[index].copy(answer = answer)
        invalidateCache()
        save()
        return true
    }

    fun delete(question: Question): Boolean {
        val removed = questions.removeAll { key(it.question) == key(question.question) }
        if (removed) {
            invalidateCache()
            save()
        }
        return removed
    }

    fun clear() {
        questions.clear()
        invalidateCache()
        save()
        sourceIndex.clear()
        saveSources()
        prefs.edit().clear().apply()
    }

    fun retrieve(ocrText: String, limit: Int = 12): Retrieval {
        val screen = parseScreen(ocrText)
        val candidates = questions.map { question ->
            question to scoreQuestion(question, screen)
        }.sortedByDescending { it.second.score }
            .take(limit.coerceIn(1, 15))
            .map { pair -> Candidate(pair.first, pair.second.score, number(pair.first)) }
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
        val candidates = scored.take(3).map {
            Candidate(it.first, it.second.score, number(it.first))
        }
        val debug = buildDebug(screen, top.first, topDetail.score)

        val eligible = topDetail.score >= MIN_SCORE ||
            topDetail.highHits >= 2 ||
            topDetail.cross
        if (!eligible) {
            return AnalysisResult(
                MatchStatus.NONE,
                candidates = candidates,
                debug = debug,
                screenOptions = screen.options
            )
        }

        val margin = topDetail.score - (scored.getOrNull(1)?.second?.score ?: 0.0)
        val confident = topDetail.score >= CONFIDENT_SCORE &&
            (margin >= 0.05 || topDetail.score >= 0.82)

        if (!confident) {
            return AnalysisResult(
                MatchStatus.UNCERTAIN,
                detail = "匹配不确定：请核对候选题的原题干、原选项和原答案",
                candidates = candidates,
                debug = debug,
                screenOptions = screen.options
            )
        }

        val derived = deriveAnswer(top.first, screen)
            ?: return AnalysisResult(
                MatchStatus.UNCERTAIN,
                detail = "答案无法映射到当前屏幕选项，请核对候选或重拍",
                candidates = candidates,
                debug = debug,
                screenOptions = screen.options
            )

        val question = top.first
        val keywordText = keywordsOf(question).take(8).joinToString("、")
        val detail = buildString {
            append(question.explanation.ifBlank { "已匹配题库：${question.question}" })
            if (keywordText.isNotBlank()) append("\n考点：$keywordText")
            append("\n\n")
            append(debug)
        }
        return AnalysisResult(
            MatchStatus.CONFIDENT,
            answer = derived.display,
            answerLetters = derived.letters,
            detail = detail,
            candidates = candidates,
            matched = question,
            debug = debug,
            screenOptions = screen.options
        )
    }

    private fun number(question: Question): Int =
        questions.indexOfFirst { key(it.question) == key(question.question) } + 1

    private fun buildDebug(screen: ScreenDoc, question: Question, score: Double): String {
        val bankTerms = splitTerms(question.question)
        val sharedTerms = screen.keywords.filter { keyword ->
            bankTerms.any { it.contains(keyword) || keyword.contains(it) }
        }
        val keywords = if (sharedTerms.isNotEmpty()) {
            sharedTerms.take(6)
        } else {
            val phrases = sharedPhrases(screen.core, coreOf(question.question))
                .flatMap { splitTerms(it) }
            if (phrases.isNotEmpty()) phrases.take(6) else screen.keywords.take(6)
        }
        return buildString {
            append("题干：${screen.question.take(60)}")
            append("\n命中：#${number(question)} · 得分 ${(score * 100).toInt()}%")
            append("\n关键词：${keywords.joinToString("、").ifBlank { "屏幕文字过少" }}")
            if (screen.answerLetter.isNotBlank()) {
                append("\n屏幕已显示答案：${screen.answerLetter}（不参与匹配）")
            }
        }
    }

    private data class ScreenDoc(
        val question: String,
        val core: String,
        val options: Map<String, String>,
        val keywords: List<String>,
        val grams: Set<String>,
        val answerLetter: String
    )

    private data class Derived(val letters: String, val display: String)

    private data class ScoreDetail(
        val score: Double,
        val highHits: Int,
        val coverage: Double,
        val cross: Boolean
    )

    // ---------------------------------------------------------------- parsing

    private fun parseScreen(text: String): ScreenDoc {
        val inline = cleanInlineNoise(text)
        val (withoutAnswer, answerLetter) = splitAnswerField(inline)

        val lines = withoutAnswer.lines()
            .map { it.trim().trimStart('<', '>', '|', '·', '•', '-', '—', '\u3000', ' ') }
            .filter { it.isNotEmpty() && !isNoiseLine(it) }

        val options = linkedMapOf<String, String>()
        var pending: String? = null
        val questionParts = mutableListOf<String>()

        for (line in lines) {
            val marks = optionMarks(line)
            if (marks.isEmpty()) {
                val single = SINGLE_OPTION_LINE.find(line)
                if (single != null) {
                    val letter = single.groupValues[1].uppercase()
                    val value = cleanOption(single.groupValues[2])
                    if (value.isNotEmpty()) {
                        if ((options[letter]?.length ?: 0) < value.length) options[letter] = value
                    } else {
                        pending = letter
                    }
                    continue
                }
                val combinations = COMBINATION_MARKER.findAll(line).toList()
                if (combinations.size >= 2) {
                    val before = line.substring(0, combinations.first().range.first).trim()
                    if (before.isNotEmpty() && !isNoiseLine(before)) questionParts.add(before)
                    combinations.forEachIndexed { index, match ->
                        val start = match.range.last + 1
                        val end = combinations.getOrNull(index + 1)?.range?.first ?: line.length
                        val value = cleanOption(line.substring(start.coerceIn(0, line.length), end))
                        if (value.isNotEmpty()) options[match.value] = value
                    }
                    pending = null
                    continue
                }
                val expect = pending
                if (expect != null) {
                    options[expect] = cleanOption(line)
                    pending = null
                } else {
                    questionParts.add(line)
                }
                continue
            }

            pending = null
            val before = line.substring(0, marks.first().markerStart).trim()
            if (before.isNotEmpty() && !isNoiseLine(before)) questionParts.add(before)

            marks.forEachIndexed { index, mark ->
                val end = marks.getOrNull(index + 1)?.markerStart ?: line.length
                val value = cleanOption(line.substring(mark.contentStart.coerceIn(0, line.length), end))
                if (value.isNotEmpty()) {
                    if ((options[mark.letter]?.length ?: 0) < value.length) options[mark.letter] = value
                } else if (options[mark.letter] == null) {
                    pending = mark.letter
                }
            }
        }

        val raw = questionParts.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        val question = trimLeadingNoise(raw).ifBlank { raw }
        val core = coreOf(question)
        return ScreenDoc(
            question = question,
            core = core,
            options = options,
            keywords = splitTerms(question),
            grams = contentBigrams(core),
            answerLetter = answerLetter
        )
    }

    /** Removes WeChat / mini-program chrome that OCR glues into the question. */
    private fun cleanInlineNoise(text: String): String {
        var result = text.replace('\u3000', ' ')
        INLINE_NOISE.forEach { pattern -> result = pattern.replace(result, " ") }
        // OCR often splits one word with spaces ("应 有"), which breaks phrase matching.
        result = Regex("(?<=[\\u4e00-\\u9fa5])\\s+(?=[\\u4e00-\\u9fa5])").replace(result, "")
        return result
    }

    /** "答案:A" is a standalone field: keep the letter and drop the rest of that line. */
    private fun splitAnswerField(text: String): Pair<String, String> {
        var letter = ""
        val kept = StringBuilder()
        text.lines().forEach { line ->
            val match = ANSWER_FIELD.find(line)
            if (match == null) {
                kept.append(line).append('\n')
                return@forEach
            }
            if (letter.isBlank() && match.groupValues[1] != "我的答案") {
                letter = match.groupValues.getOrNull(2)?.uppercase().orEmpty()
            }
            kept.append(line.substring(0, match.range.first)).append('\n')
        }
        return kept.toString() to letter
    }

    /** Chat titles / contact names are glued in front of the real question stem. */
    private fun trimLeadingNoise(text: String): String {
        val match = QUESTION_START.find(text) ?: return text
        val index = match.range.first
        if (index <= 0 || index > 30) return text
        val prefix = text.substring(0, index)
        if (prefix.contains("题") || prefix.any { it.isDigit() }) return text
        return text.substring(index).trim()
    }

    private fun cleanOption(raw: String): String {
        var text = raw.trim()
        text = text.replace(Regex("^[\\s.．、,，:：)）\\-—]+"), "")
        text = text.replace(Regex("(正确答案|参考答案|我的答案|答案)\\s*[:：]?\\s*[A-Ea-e]?\\s*$"), "")
        return text.trim()
    }

    private data class Mark(val letter: String, val markerStart: Int, val contentStart: Int)

    /** Finds option markers, including "A. x B. y" and "A x B y" squeezed into one line. */
    private fun optionMarks(line: String): List<Mark> {
        val punctuated = OPTION_MARKER.findAll(line).map {
            Mark(it.groupValues[1].uppercase(), it.range.first, it.range.last + 1)
        }.toList()
        if (punctuated.isNotEmpty()) return punctuated

        val spaced = SPACED_OPTION.findAll(line).map {
            Mark(it.groupValues[1].uppercase(), it.range.first, it.range.last + 1)
        }.toList()
        if (spaced.size < 2) return emptyList()
        val letters = spaced.map { it.letter }
        if (letters.first() != "A") return emptyList()
        if (!letters.zipWithNext().all { (left, right) -> left < right }) return emptyList()
        return spaced
    }

    private fun isNoiseLine(line: String): Boolean {
        val text = line.trim()
        if (text.isEmpty()) return true
        if (text.length == 1) {
            val ch = text[0]
            if (!ch.isLetterOrDigit()) return true
            if (ch.isDigit()) return true
            if (ch.uppercaseChar() in 'A'..'E') return true
        }
        if (TIME_STAMP.matches(text)) return true
        if (Regex("^\\d{1,3}%$").matches(text)) return true
        if (Regex("^[\\d\\s]{1,5}$").matches(text)) return true
        if (Regex("^[<>=~^_|/\\\\·•\\-—\\s]+$").matches(text)) return true
        if (Regex("^[（(]?\\s*[)）]?$").matches(text)) return true
        if (Regex("^下列选项\\s*[:：]?\\s*$").matches(text)) return true
        if (Regex("^(正确答案|参考答案|我的答案|答案解析)\\s*[:：]?.*$").matches(text)) return true
        if (UI_LINE.containsMatchIn(text)) return true
        if (Regex("^[（(]?(单选|多选|填空|判断)题\\s*[,，、].*").containsMatchIn(text)) return true
        if (Regex("^\\d+\\s*[.．、]\\s*[（(]?(单选|多选|填空|判断)题.*").containsMatchIn(text)) return true
        if ((text.contains("单选题") || text.contains("多选题") || text.contains("填空题")) &&
            Regex(".*\\d+(\\.\\d+)?\\s*分.*").matches(text)
        ) {
            return true
        }
        return false
    }

    // ---------------------------------------------------------------- scoring

    private fun scoreQuestion(question: Question, screen: ScreenDoc): ScoreDetail {
        val weights = idfWeights()
        val bankGrams = bankGramsOf(question)
        var totalWeight = 0.0
        var hitWeight = 0.0
        var informativeHits = 0
        for (gram in screen.grams) {
            val weight = weights[gram] ?: continue
            if (weight <= 0.01) continue
            totalWeight += weight
            if (bankGrams.contains(gram)) {
                hitWeight += weight
                if (weight >= INFORMATIVE_IDF) informativeHits++
            }
        }
        val coverage = if (totalWeight <= 0.0) 0.0 else (hitWeight / totalWeight).coerceAtMost(1.0)

        val screenCore = screen.core
        val bankCore = coreOf(question.question)
        val common = longestCommonSubstring(screenCore, bankCore)
        val lcsRatio = if (screenCore.isEmpty()) 0.0 else
            (common.length.toDouble() / screenCore.length).coerceAtMost(1.0)

        val alignment = optionAlignment(question, screen.options)
        val answerTexts = question.answerTexts().map { normalize(it) }.filter { it.isNotEmpty() }
        val bankQuestion = normalize(question.question)
        val answerInScreenQuestion = answerTexts.any { it.length >= 2 && screenCore.contains(it) }
        val optionInBankQuestion = screen.options.values.any { option ->
            val normalized = normalize(option)
            normalized.length >= 2 && bankQuestion.contains(normalized)
        }

        var score = 0.0
        score += 0.44 * coverage
        score += 0.26 * lcsRatio
        score += 0.10 * similarity(screenCore, bankCore)
        score += 0.26 * alignment
        if (answerInScreenQuestion) score += 0.10
        if (optionInBankQuestion) score += 0.06
        if (answerInScreenQuestion && optionInBankQuestion) score += 0.06

        return ScoreDetail(
            score = score.coerceIn(0.0, 1.0),
            highHits = informativeHits,
            coverage = coverage,
            cross = answerInScreenQuestion && optionInBankQuestion
        )
    }

    /**
     * Compares screen options with bank options. Text that lines up on the same letter scores
     * highest, so a real match clearly beats an unrelated question sharing a few words.
     */
    private fun optionAlignment(question: Question, screenOptions: Map<String, String>): Double {
        if (screenOptions.size < 2 || question.options.size < 2) return 0.0
        var matched = 0
        var aligned = 0
        var qualitySum = 0.0
        screenOptions.forEach { (key, text) ->
            val target = normalize(text)
            if (target.length < 2) return@forEach
            val index = key[0] - 'A'
            var bestSim = 0.0
            var bestIndex = -1
            question.options.forEachIndexed { i, option ->
                val sim = similarity(target, normalize(option))
                if (sim > bestSim) {
                    bestSim = sim
                    bestIndex = i
                }
            }
            if (bestSim >= 0.6) {
                matched++
                qualitySum += bestSim
                if (bestIndex == index) aligned++
            }
        }
        if (matched == 0) return 0.0
        val size = screenOptions.size.toDouble()
        val coverage = matched / size
        val quality = qualitySum / matched
        val position = aligned / size
        return (coverage * 0.45 + position * 0.35 + quality * 0.20).coerceIn(0.0, 1.0)
    }

    /** Inverse document frequency over the local bank: rare core grams dominate the score. */
    private fun idfWeights(): Map<String, Double> {
        idfCache?.let { return it }
        val frequency = HashMap<String, Int>()
        questions.forEach { question ->
            contentBigrams(coreOf(question.question)).forEach { gram ->
                frequency[gram] = (frequency[gram] ?: 0) + 1
            }
        }
        val total = questions.size.toDouble() + 1.0
        val result = HashMap<String, Double>(frequency.size)
        frequency.forEach { (gram, count) ->
            result[gram] = ln(total / (count + 0.5))
        }
        idfCache = result
        return result
    }

    private fun bankGramsOf(question: Question): Set<String> =
        gramCache.getOrPut(key(question.question)) {
            contentBigrams(coreOf(question.question))
        }

    private fun contentBigrams(core: String): Set<String> {
        if (core.length < 2) return emptySet()
        val grams = linkedSetOf<String>()
        for (index in 0 until core.length - 1) {
            val gram = core.substring(index, index + 2)
            if (gram in STOP_GRAMS) continue
            grams.add(gram)
        }
        return grams
    }

    private fun keywordsOf(question: Question): Set<String> =
        keywordCache.getOrPut(key(question.question)) {
            val result = linkedSetOf<String>()
            (question.keywords + splitTerms(question.question)).forEach { term ->
                val normalized = normalize(term)
                if (normalized.length >= 2) result.add(normalized)
            }
            result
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
            val normalized = normalize(keyword)
            if (normalized.length < 2) continue
            val weight = when {
                explicit.contains(normalized) -> 2.5
                normalized.length >= 5 -> 2.0
                normalized.length >= 4 -> 1.4
                else -> 1.0
            }
            total += weight
            when {
                bankKeywords.contains(normalized) -> hit += weight
                bankKeywords.any { it.contains(normalized) || normalized.contains(it) } -> hit += weight * 0.6
            }
        }
        return if (total == 0.0) 0.0 else (hit / total).coerceAtMost(1.0)
    }

    /** Splits the stem into core phrases, dropping exam boilerplate. */
    private fun splitTerms(raw: String): List<String> {
        var text = raw
        TERM_BREAKERS.forEach { text = text.replace(it, "|") }
        text = text.replace(Regex("[^\\u4e00-\\u9fa5A-Za-z0-9]+"), "|")
        val terms = linkedSetOf<String>()
        text.split('|').forEach { part ->
            val term = part.trim()
            if (term.length < 2) return@forEach
            val split = term.split(Regex("(?:以及|和|与|及|或)"))
                .filter { it.length >= 2 }
            if (split.size >= 2) {
                split.forEach { terms.add(it) }
            } else {
                terms.add(term)
            }
        }
        return terms.take(16)
    }

    private fun coreOf(raw: String): String {
        var text = normalize(raw)
        CORE_NOISE.forEach { text = text.replace(it, "") }
        return text
    }

    private fun longestCommonSubstring(a: String, b: String): String {
        if (a.isEmpty() || b.isEmpty()) return ""
        val row = IntArray(b.length + 1)
        var best = 0
        var bestEnd = 0
        for (i in 1..a.length) {
            var last = 0
            for (j in 1..b.length) {
                val previous = row[j]
                if (a[i - 1] == b[j - 1]) {
                    row[j] = last + 1
                    if (row[j] > best) {
                        best = row[j]
                        bestEnd = i
                    }
                } else {
                    row[j] = 0
                }
                last = previous
            }
        }
        return if (best == 0) "" else a.substring(bestEnd - best, bestEnd)
    }

    private fun sharedPhrases(left: String, right: String, limit: Int = 6): List<String> {
        var a = left
        var b = right
        val out = mutableListOf<String>()
        while (out.size < limit) {
            val common = longestCommonSubstring(a, b)
            if (common.length < 3) break
            out.add(common)
            a = a.replace(common, "|")
            b = b.replace(common, "|")
        }
        return out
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
        if (question.type == "blank") {
            return Derived("", text)
        }
        val letters = question.answer
        val display = letters.toList().joinToString("  ") { letter ->
            val option = question.options.getOrNull(letter - 'A').orEmpty()
            if (option.isBlank()) letter.toString() else "$letter. $option"
        }
        return Derived(letters, display.ifBlank { text })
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
        score += 0.6 * keywordCoverage(splitTerms(text).toSet(), keywordsOf(question), explicit.toSet())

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

    // ---------------------------------------------------------------- import / storage

    /** A chapter / module line inside a TXT or CSV bank, e.g. 第一章 马克思主义基本原理. */
    private fun chapterTitle(line: String): String? {
        if (splitLine(line).size >= 2) return null
        val text = line.trim().trim('#', ' ', '\u3000')
        if (text.isEmpty() || text.length > 40) return null
        if (!CHAPTER_LINE.containsMatchIn(text)) return null
        if (text.contains("题干") || text.contains("答案")) return null
        return text.replace(Regex("\\s+"), " ").trim()
    }

    private fun defaultCategory(type: String): String = when (type) {
        "single" -> "单选题"
        "multiple" -> "多选题"
        else -> "填空题"
    }

    /** Builds 2~5 searchable tags from explicit keywords or the cleaned stem. */
    private fun autoTags(question: Question): List<String> {
        val explicit = question.keywords.filter { it.isNotBlank() }
        if (explicit.isNotEmpty()) return explicit.distinct().take(5)
        val picked = linkedSetOf<String>()
        splitTerms(question.question).forEach { term ->
            if (picked.size >= 4) return@forEach
            if (term.length in 2..12 && term !in TAG_STOP) picked.add(term)
        }
        if (picked.size < 2) {
            val core = coreOf(question.question)
            if (core.length >= 4) picked.add(core.take(4))
            if (core.length >= 8 && picked.size < 2) picked.add(core.take(6))
        }
        return picked.take(5).toList()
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
            val categoryIndex = header.indexOfFirst {
                it.contains("章节") || it.contains("分类") || it.contains("模块") || it.contains("类别")
            }
            val explanationIndex = header.indexOfFirst {
                it.contains("解析") || it.contains("解释") || it.contains("说明")
            }
            val tagIndex = header.indexOfFirst { it.contains("标签") }
            val tagText = if (tagIndex >= 0) parts.getOrNull(tagIndex).orEmpty() else ""
            val tags = if (tagText.isBlank()) keywords else splitKeywords(tagText)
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
            return buildQuestion(type, questionText, options, answerRaw, keywords)?.copy(
                explanation = if (explanationIndex >= 0) parts.getOrNull(explanationIndex).orEmpty() else "",
                category = if (categoryIndex >= 0) parts.getOrNull(categoryIndex).orEmpty().trim() else "",
                tags = tags.distinct()
            )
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
        invalidateCache()
        sourceIndex.clear()
        runCatching {
            if (!file.exists()) return@runCatching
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
                val tags = mutableListOf<String>()
                obj.optJSONArray("tags")?.let {
                    for (j in 0 until it.length()) tags.add(it.optString(j).trim())
                }
                questions.add(
                    Question(
                        type,
                        questionText,
                        options,
                        answer,
                        obj.optString("explanation"),
                        keywords.filter { it.isNotEmpty() },
                        obj.optString("source"),
                        obj.optString("category"),
                        tags.filter { it.isNotEmpty() }
                    )
                )
            }
        }
        loadSources()

        var migrated = false
        val legacy = prefs.getString(KEY_NAME, "").orEmpty().ifBlank { "已导入题库" }
        for (index in questions.indices) {
            val item = questions[index]
            var updated = item
            if (updated.source.isBlank()) {
                updated = updated.copy(source = legacy)
                migrated = true
            }
            if (updated.category.isBlank()) {
                updated = updated.copy(category = defaultCategory(updated.type))
                migrated = true
            }
            if (updated.tags.isEmpty()) {
                val tags = autoTags(updated)
                if (tags.isNotEmpty()) updated = updated.copy(tags = tags)
            }
            if (updated != item) questions[index] = updated
        }
        questions.map { it.source }.distinct().forEach { name ->
            if (!sourceIndex.containsKey(name)) {
                sourceIndex[name] = if (name == legacy) prefs.getLong(KEY_TIME, 0L) else 0L
            }
        }
        if (migrated) {
            save()
            saveSources()
        }
    }

    private fun loadSources() {
        sourceIndex.clear()
        runCatching {
            if (!sourceFile.exists()) return@runCatching
            val array = JSONArray(sourceFile.readText())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val name = obj.optString("name")
                if (name.isNotBlank()) sourceIndex[name] = obj.optLong("importedAt")
            }
        }
    }

    private fun saveSources() {
        val array = JSONArray()
        sourceIndex.forEach { (name, time) ->
            array.put(JSONObject().apply {
                put("name", name)
                put("importedAt", time)
            })
        }
        runCatching { sourceFile.writeText(array.toString()) }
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
                if (question.source.isNotEmpty()) put("source", question.source)
                if (question.category.isNotEmpty()) put("category", question.category)
                if (question.tags.isNotEmpty()) put("tags", JSONArray(question.tags))
            })
        }
        runCatching { file.writeText(array.toString()) }
    }

    private fun invalidateCache() {
        keywordCache.clear()
        gramCache.clear()
        idfCache = null
    }

    private fun key(text: String): String = normalize(text)

    private fun normalize(text: String): String =
        text.lowercase().filter { it.isLetterOrDigit() }

    private enum class AnswerKind { PERSON, CONCEPT, YEAR, UNKNOWN }

    companion object {
        private const val MIN_SCORE = 0.40
        private const val CONFIDENT_SCORE = 0.64
        private const val INFORMATIVE_IDF = 1.2
        private const val KEY_NAME = "file_name"
        private const val KEY_TIME = "imported_at"

        private val CHAPTER_LINE = Regex(
            "^(?:第[一二三四五六七八九十百\\d]{1,6}[章节讲篇单元]|模块[一二三四五六七八九十\\d]{1,3}|" +
                "专题[一二三四五六七八九十\\d]{1,3}|单元[一二三四五六七八九十\\d]{1,3}|" +
                "Chapter\\s*\\d+|Part\\s*\\d+|[一二三四五六七八九十百]{1,3}[、.．]|" +
                "[【\\[].+[】\\]]|#{1,3}\\s*\\S)"
        )

        private val CATEGORY_ORDER = mapOf(
            "单选题" to 0,
            "多选题" to 1,
            "填空题" to 2,
            "判断题" to 3
        )

        private val TAG_STOP = setOf(
            "下列", "以下", "哪项", "哪一项", "哪些", "属于", "的是", "关于", "对于",
            "正确", "错误", "选项", "题目", "应该", "可以", "主要", "基本", "请选择"
        )

        private val OPTION_MARKER = Regex("(?<![A-Za-z0-9])([A-Ea-e])\\s*[.．、,，:：)）]")
        private val SPACED_OPTION = Regex("(?<![A-Za-z0-9])([A-Ea-e])(?=\\s+[\\u4e00-\\u9fa5A-Za-z0-9])")
        private val SINGLE_OPTION_LINE = Regex("^([A-Ea-e])[\\s、.．:：]+(.+)$")
        private val COMBINATION_MARKER = Regex("[①②③④⑤]")
        private val ANSWER_FIELD = Regex("(我的答案|正确答案|参考答案|答案)\\s*[:：]\\s*([A-Ea-e])?")
        private val QUESTION_START = Regex("(第[一二三四五六七八九十\\d]{1,3}题|下列|以下|根据|简述|论述|材料)")
        private val TIME_STAMP = Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$")

        private val INLINE_NOISE = listOf(
            Regex("<\\s*\\d{1,3}"),
            Regex("[Pp]?\\s*小程序"),
            Regex("微信|WeChat|订阅号|服务号|公众号|朋友圈"),
            Regex("\\b(?:发送|按住\\s*说话|语音输入|表情|搜索|返回|关闭|更多|收藏|分享|评论|点赞|在看)\\b"),
            Regex("\\d{1,2}:\\d{2}(:\\d{2})?"),
            Regex("\\d{1,3}%")
        )

        private val UI_LINE = Regex(
            "屏幕共享中|教师批阅|继续问|AI讲解|作业详情|小程序|微信|订阅号|服务号|公众号|" +
                "^(发送|取消|返回|关闭|搜索|更多|收藏|分享|评论|点赞|在看|阅读原文)$"
        )

        private val TERM_BREAKERS = listOf(
            "下列哪一项属于", "下列哪一项", "下列哪项", "下列哪些", "下列选项中", "下列选项",
            "以下哪一项", "以下哪项", "以下选项中", "以下选项", "下列", "以下",
            "哪一项", "哪项", "哪些", "的是", "是指", "属于", "关于", "对于", "根据",
            "应具有", "应有的", "应有", "具有", "请问", "请选择",
            "单选题", "多选题", "填空题", "判断题", "单选", "多选", "填空", "判断",
            "正确的是", "错误的是", "不正确的是", "最恰当", "最主要",
            "选项", "题目", "的"
        )

        private val CORE_NOISE = listOf(
            "下列哪一项属于", "下列哪一项", "下列哪项", "下列哪些", "下列选项中", "下列选项",
            "以下哪一项", "以下哪项", "以下选项中", "以下选项", "下列", "以下",
            "哪一项", "哪项", "哪些", "的是", "是指", "属于", "关于", "对于", "根据",
            "应具有", "应有的", "应有", "具有", "请问", "请选择",
            "单选题", "多选题", "填空题", "判断题", "单选", "多选", "填空", "判断",
            "正确的是", "错误的是", "不正确的是", "最恰当", "最主要", "选项", "题目", "的"
        )

        private val STOP_GRAMS = setOf(
            "的是", "属于", "下列", "以下", "哪一", "一项", "什么", "哪些",
            "以及", "或者", "通过", "进行", "可以", "主要", "基本", "正确",
            "错误", "选项", "答案", "应该", "应当", "关于", "对于"
        )

        private val CONCEPT_SUFFIXES = listOf(
            "学习", "技术", "系统", "模型", "算法", "网络", "概念", "理论",
            "方法", "时代", "领域", "机器", "智能", "数据", "科学", "工程",
            "主义", "革命", "芯片", "计算", "识别", "语言", "平台", "框架"
        )
    }
}
