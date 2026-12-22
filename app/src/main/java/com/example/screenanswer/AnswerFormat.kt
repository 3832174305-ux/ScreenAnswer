package com.example.screenanswer

/** Shared rendering of bank candidates so the main window and the floating panel agree. */
object AnswerFormat {

    fun answerDisplay(question: Question): String {
        if (question.type == "blank") return question.answer
        return question.answer.toList().joinToString("  ") { letter ->
            val text = question.options.getOrNull(letter - 'A').orEmpty()
            if (text.isBlank()) letter.toString() else "$letter. $text"
        }
    }

    /** Maps the bank answer letters onto the letters currently shown on screen. */
    fun mappedLetters(question: Question, screenOptions: Map<String, String>): String {
        if (screenOptions.isEmpty() || question.type == "blank") return ""
        val screen = screenOptions.mapValues { normalize(it.value) }
        val letters = question.answer.mapNotNull { letter ->
            val bankText = normalize(question.options.getOrNull(letter - 'A').orEmpty())
            if (bankText.length < 2) return@mapNotNull null
            val hit = screen.entries.firstOrNull { it.value == bankText }
                ?: screen.entries.firstOrNull {
                    it.value.length >= 2 && (it.value.contains(bankText) || bankText.contains(it.value))
                }
            hit?.key
        }
        return letters.distinct().sorted().joinToString("")
    }

    fun candidateBlock(candidate: Candidate, screenOptions: Map<String, String>): String {
        val question = candidate.question
        val builder = StringBuilder()
        builder.append("#").append(candidate.number)
            .append(" · 得分 ").append((candidate.score * 100).toInt()).append("%\n")
        builder.append("题干：").append(question.question).append("\n")
        question.options.forEachIndexed { index, option ->
            builder.append(('A' + index)).append(". ").append(option).append("\n")
        }
        builder.append("答案：").append(answerDisplay(question))

        val mapped = mappedLetters(question, screenOptions)
        if (mapped.isNotBlank()) {
            builder.append("\n当前屏幕对应：")
            builder.append(mapped.toList().joinToString("  ") { letter ->
                val text = screenOptions[letter.toString()].orEmpty()
                if (text.isBlank()) letter.toString() else "$letter. $text"
            })
        } else if (screenOptions.isNotEmpty() && question.type != "blank") {
            builder.append("\n当前屏幕对应：未找到匹配选项")
        }
        return builder.toString()
    }

    private fun normalize(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }
}
