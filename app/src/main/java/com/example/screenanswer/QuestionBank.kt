package com.example.screenanswer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Question(
    val type: String,
    val question: String,
    val options: List<String>,
    val answer: String
)

data class Match(val question: Question, val score: Double)

class QuestionBank(context: Context) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("answers", Context.MODE_PRIVATE)
    private val questions = mutableListOf<Question>()
    private val imported = mutableListOf<Question>()

    init {
        load()
    }

    fun size(): Int = questions.size

    fun all(): List<Question> = questions

    fun answerOf(question: Question): String =
        prefs.getString(key(question.question), null) ?: question.answer

    fun setAnswer(questionText: String, rawAnswer: String): Boolean {
        val question = questions.firstOrNull { key(it.question) == key(questionText) } ?: return false
        val answer = cleanAnswer(question.type, rawAnswer)
        if (answer.isEmpty()) return false
        prefs.edit().putString(key(question.question), answer).apply()
        return true
    }

    fun importCsv(text: String): Int {
        var count = 0
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.removePrefix("\uFEFF").trim()
            if (line.isEmpty() || line.startsWith("题型")) return@forEach
            val parts = line.split('|', '｜').map { it.trim() }
            if (parts.size < 2) return@forEach

            val type = when (parts[0]) {
                "单选", "单选题", "single" -> "single"
                "多选", "多选题", "multiple" -> "multiple"
                "填空", "填空题", "blank" -> "blank"
                else -> return@forEach
            }
            val questionText = parts[1]
            if (questionText.isEmpty()) return@forEach

            val rest = parts.drop(2)
            if (rest.isEmpty()) return@forEach
            val answer = cleanAnswer(type, rest.last())
            if (answer.isEmpty()) return@forEach
            val options = rest.dropLast(1).filter { it.isNotEmpty() }

            val existing = questions.firstOrNull { key(it.question) == key(questionText) }
            if (existing != null) {
                prefs.edit().putString(key(existing.question), answer).apply()
            } else {
                val question = Question(type, questionText, options, answer)
                questions.add(question)
                imported.add(question)
            }
            count++
        }
        saveImported()
        return count
    }

    fun match(ocrText: String): Match? {
        val full = normalize(ocrText)
        if (full.length < 3) return null
        val lines = ocrText.split('\n', '。', '；', ';')
            .map { normalize(it) }
            .filter { it.length >= 4 }

        var best: Question? = null
        var bestScore = 0.0

        for (question in questions) {
            val target = normalize(question.question)
            if (target.length < 3) continue

            var score = dice(target, full).coerceAtMost(0.9)
            if (full.contains(target)) {
                score = 0.95 + 0.05 * target.length.toDouble() / full.length
            }
            for (line in lines) {
                if (line.contains(target)) {
                    score = maxOf(score, 0.94 + 0.06 * target.length.toDouble() / line.length)
                } else {
                    score = maxOf(score, dice(target, line) * 0.95)
                }
            }
            if (score > bestScore) {
                bestScore = score
                best = question
            }
        }
        return if (best != null && bestScore >= 0.42) Match(best, bestScore) else null
    }

    private fun load() {
        questions.clear()
        imported.clear()
        runCatching {
            val text = app.assets.open("questions.json").bufferedReader().use { it.readText() }
            questions.addAll(parse(JSONArray(text)))
        }
        val file = File(app.filesDir, "imported.json")
        if (file.exists()) {
            runCatching {
                val list = parse(JSONArray(file.readText()))
                imported.addAll(list)
                questions.addAll(list)
            }
        }
    }

    private fun parse(array: JSONArray): List<Question> {
        val list = mutableListOf<Question>()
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
            list.add(Question(type, questionText, options, answer))
        }
        return list
    }

    private fun saveImported() {
        val array = JSONArray()
        imported.forEach { question ->
            array.put(JSONObject().apply {
                put("type", question.type)
                put("question", question.question)
                put("options", JSONArray(question.options))
                put("answer", question.answer)
            })
        }
        runCatching { File(app.filesDir, "imported.json").writeText(array.toString()) }
    }

    private fun cleanAnswer(type: String, raw: String): String {
        if (type == "single" || type == "multiple") {
            val letters = raw.uppercase().filter { it in 'A'..'E' }.toSortedSet()
            return letters.joinToString("")
        }
        return raw.trim()
    }

    private fun key(text: String): String = normalize(text)

    private fun normalize(text: String): String =
        text.lowercase().filter { it.isLetterOrDigit() }

    private fun dice(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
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
}
