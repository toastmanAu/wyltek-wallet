package com.wyltek.wallet.feedback

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

sealed interface Answer {
    data class Text(val value: String) : Answer
    data class Rating(val value: Int?) : Answer // null = N/O
    data class Choice(val value: String) : Answer
    data class Multi(val values: List<String>) : Answer // in schema option order
    data class Count(val value: Int) : Answer
}

private const val MAX_TEXT: Int = 2000
private const val MAX_COUNT: Int = 1_000_000
private const val NOT_OBSERVED: String = "n/o"
private const val COMMENT_SUFFIX: String = "_comment"

/** Immutable. Keys are question ids and "<id>_comment"; iteration order is edit order (the wire order). */
data class FeedbackAnswers(val values: Map<String, Answer> = emptyMap()) {

    /** Blank after trimming removes the key; otherwise the raw text is kept so typing a trailing space is not fought. */
    fun withText(key: String, raw: String): FeedbackAnswers =
        if (jsBlank(raw)) without(key) else with(key, Answer.Text(raw))

    /** [cleared] removes the key; otherwise [value] (null = N/O) is stored. */
    fun withRating(id: String, value: Int?, cleared: Boolean = false): FeedbackAnswers =
        if (cleared) without(id) else with(id, Answer.Rating(value))

    fun withChoice(id: String, option: String?): FeedbackAnswers =
        if (option == null) without(id) else with(id, Answer.Choice(option))

    /** Toggles [option]; choosing the exclusive option clears the others and any other option clears it. */
    fun toggleMulti(schema: FeedbackSchema, id: String, option: String): FeedbackAnswers {
        val q = schema.question(id) ?: return this
        if (q.type != QType.MULTI || option !in q.options) return this
        val current: List<String> = (values[id] as? Answer.Multi)?.values.orEmpty()
        val next: Set<String> = when {
            option in current -> current.toSet() - option
            option == q.exclusive -> setOf(option)
            else -> (current.filter { it != q.exclusive } + option).toSet()
        }
        val ordered: List<String> = q.options.filter { it in next }
        return if (ordered.isEmpty()) without(id) else with(id, Answer.Multi(ordered))
    }

    /** Digits only; blank removes. A number too large for Int is capped (validateAnswers then reports it). */
    fun withCount(id: String, raw: String): FeedbackAnswers {
        val digits: String = raw.filter { it in '0'..'9' }
        if (digits.isEmpty()) return without(id)
        return with(id, Answer.Count(digits.toIntOrNull() ?: Int.MAX_VALUE))
    }

    fun toJson(): JsonObject = JsonObject(
        LinkedHashMap<String, JsonElement>().also { out ->
            for ((key, answer) in values) out[key] = answer.toJson()
        }
    )

    private fun with(key: String, answer: Answer): FeedbackAnswers =
        FeedbackAnswers(LinkedHashMap(values).also { it[key] = answer })

    private fun without(key: String): FeedbackAnswers =
        if (key in values) FeedbackAnswers(LinkedHashMap(values).also { it.remove(key) }) else this

    companion object {
        /**
         * Unknown keys and malformed values are dropped. Out-of-range values that still have the right
         * shape (over-long text, a count above the limit, an invalid multi combination) are kept so
         * [validateAnswers] reports them rather than the user's draft silently losing data.
         */
        fun fromJson(schema: FeedbackSchema, json: JsonObject): FeedbackAnswers {
            val out = LinkedHashMap<String, Answer>()
            for ((key, element) in json) {
                val answer: Answer = parse(schema, key, element) ?: continue
                out[key] = answer
            }
            return FeedbackAnswers(out)
        }

        private fun parse(schema: FeedbackSchema, key: String, element: JsonElement): Answer? {
            val slot: Slot = slotFor(schema, key) ?: return null
            if (slot.isComment) return parseText(element)
            return when (slot.question.type) {
                QType.TEXT -> parseText(element)
                QType.RATING -> parseRating(element)
                QType.CHOICE -> (element as? JsonPrimitive)?.takeIf { it.isString && it.content in slot.question.options }
                    ?.let { Answer.Choice(it.content) }
                QType.MULTI -> parseMulti(slot.question, element)
                QType.COUNT -> (element as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.intOrNull
                    ?.takeIf { it >= 0 }?.let { Answer.Count(it) }
            }
        }

        private fun parseText(element: JsonElement): Answer? =
            (element as? JsonPrimitive)?.takeIf { it.isString && !jsBlank(it.content) }?.let { Answer.Text(it.content) }

        private fun parseRating(element: JsonElement): Answer? {
            val p: JsonPrimitive = element as? JsonPrimitive ?: return null
            if (p.isString) return if (p.content == NOT_OBSERVED) Answer.Rating(null) else null
            val n: Int = p.intOrNull ?: return null
            return if (n in 1..5) Answer.Rating(n) else null
        }

        private fun parseMulti(q: Question, element: JsonElement): Answer? {
            val arr: JsonArray = element as? JsonArray ?: return null
            if (arr.isEmpty()) return null
            val items: List<String> = arr.map { e ->
                val p: JsonPrimitive = e as? JsonPrimitive ?: return null
                if (!p.isString || p.content !in q.options) return null
                p.content
            }
            return Answer.Multi(items)
        }
    }
}

private fun Answer.toJson(): JsonElement = when (this) {
    is Answer.Text -> JsonPrimitive(jsTrim(value))
    is Answer.Rating -> if (value == null) JsonPrimitive(NOT_OBSERVED) else JsonPrimitive(value)
    is Answer.Choice -> JsonPrimitive(value)
    is Answer.Multi -> JsonArray(values.map { JsonPrimitive(it) })
    is Answer.Count -> JsonPrimitive(value)
}

/**
 * ECMAScript WhiteSpace + LineTerminator (ES spec tables, matches JS String.prototype.trim), written out
 * as code points so it does not depend on the JVM's Unicode tables. The Worker trims with JS trim().
 */
private fun isJsWhitespace(c: Char): Boolean = when (c.code) {
    0x0009, 0x000A, 0x000B, 0x000C, 0x000D, 0x0020, 0x00A0, 0x1680,
    in 0x2000..0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000, 0xFEFF -> true
    else -> false
}

private fun jsTrim(s: String): String = s.trim(::isJsWhitespace)

private fun jsBlank(s: String): Boolean = s.all(::isJsWhitespace)

private data class Slot(val question: Question, val isComment: Boolean)

private fun slotFor(schema: FeedbackSchema, key: String): Slot? {
    schema.question(key)?.let { return Slot(it, false) }
    if (!key.endsWith(COMMENT_SUFFIX)) return null
    val q: Question = schema.question(key.removeSuffix(COMMENT_SUFFIX)) ?: return null
    return if (q.comment) Slot(q, true) else null
}

private fun validText(a: Answer): Boolean {
    val t: String = (a as? Answer.Text)?.value?.let(::jsTrim) ?: return false
    return t.length in 1..MAX_TEXT
}

private fun validMulti(q: Question, a: Answer): Boolean {
    val list: List<String> = (a as? Answer.Multi)?.values ?: return false
    if (list.isEmpty() || !list.all { it in q.options } || list.toSet().size != list.size) return false
    return q.exclusive == null || q.exclusive !in list || list.size == 1
}

private fun validValue(slot: Slot, a: Answer): Boolean {
    if (slot.isComment) return validText(a)
    val q: Question = slot.question
    return when (q.type) {
        QType.TEXT -> validText(a)
        QType.RATING -> a is Answer.Rating && (a.value == null || a.value in 1..5)
        QType.CHOICE -> a is Answer.Choice && a.value in q.options
        QType.MULTI -> validMulti(q, a)
        QType.COUNT -> a is Answer.Count && a.value in 0..MAX_COUNT
    }
}

/** Null when valid; else "empty", "unknown:<key>" or "bad:<key>", matching the Worker's validator. */
fun validateAnswers(schema: FeedbackSchema, a: FeedbackAnswers): String? {
    if (a.values.isEmpty()) return "empty"
    for ((key, answer) in a.values) {
        val slot: Slot = slotFor(schema, key)
            ?: return "unknown:" + key.filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }.take(64)
        if (!validValue(slot, answer)) return "bad:$key"
    }
    return null
}
