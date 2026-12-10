package com.mahadi.claudesessions

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** One choice under a question Claude asked. */
data class AskedOption(val label: String, val description: String?)

/** One question from Claude's `AskUserQuestion` tool: a short heading, the question itself and its choices. */
data class AskedQuestion(
    val question: String,
    val header: String?,
    val multiSelect: Boolean,
    val options: List<AskedOption>,
)

/**
 * The questions in an `AskUserQuestion` request, as Claude Code sends them: up to four, each with
 * two to four options. Anything that is not shaped like that is left out, so an empty list means
 * "this cannot be shown as a picker" and the caller falls back to asking in plain text.
 */
internal fun askedQuestionsOf(input: JsonObject): List<AskedQuestion> {
    val questions = input.get("questions")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
    return questions.mapNotNull { element ->
        val entry = element as? JsonObject ?: return@mapNotNull null
        val question = entry.stringOrNull("question")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        AskedQuestion(
            question = question,
            header = entry.stringOrNull("header")?.takeIf { it.isNotBlank() },
            multiSelect = entry.booleanOrNull("multiSelect") == true,
            options = optionsOf(entry.get("options")),
        )
    }
}

private fun optionsOf(options: com.google.gson.JsonElement?): List<AskedOption> {
    val array = options?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()
    return array.mapNotNull { element ->
        val option = element as? JsonObject ?: return@mapNotNull null
        val label = option.stringOrNull("label")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        AskedOption(label, option.stringOrNull("description")?.takeIf { it.isNotBlank() })
    }
}

/**
 * What Claude Code needs back to count the question as answered: the same input with an `answers`
 * object added, keyed by the question's text. A multiple-choice answer is the labels joined with
 * ", "; a typed answer is what was typed. Checked against Claude Code 2.1.340: it replies "Your
 * questions have been answered" and carries on; without `answers` it says the person did not answer.
 */
internal fun inputWithAnswers(input: JsonObject, answers: Map<String, String>): JsonObject =
    input.deepCopy().apply {
        add("answers", JsonObject().apply { answers.forEach { (question, answer) -> addProperty(question, answer) } })
    }
