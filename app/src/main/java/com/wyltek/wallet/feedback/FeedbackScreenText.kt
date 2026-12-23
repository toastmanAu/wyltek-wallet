package com.wyltek.wallet.feedback

import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private const val SETUP_FIRST: String = "Finish terminal set-up first (Terminal → Set-up)."

/** The one-line reason the Submit button is disabled, or null when it is enabled. */
fun blockReason(block: SubmitBlock): String? = when (block) {
    SubmitBlock.NONE -> null
    SubmitBlock.NO_PROFILE, SubmitBlock.NO_TERMINAL -> SETUP_FIRST
    SubmitBlock.TERMINAL_NOT_ENROLLED ->
        "This terminal is not registered for pilot reports. Contact the Blackbox team."
    SubmitBlock.NOTHING_ANSWERED -> "Answer at least one question."
    SubmitBlock.NO_CHANGES -> "No changes since your last submission."
}

fun submitLabel(lastSubmittedAt: Long?): String = if (lastSubmittedAt == null) "Submit" else "Submit an update"

/**
 * "Submitted <local date and time>", then " · Terminal <id>" when [terminalId] is known, then
 * " · changes not sent yet" when [changesNotSent]; [epochSeconds] is the stored submit time.
 */
fun submittedLine(
    epochSeconds: Long,
    locale: Locale = Locale.getDefault(),
    zone: TimeZone = TimeZone.getDefault(),
    terminalId: String? = null,
    changesNotSent: Boolean = false,
): String {
    val fmt: DateFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale)
    fmt.timeZone = zone
    return "Submitted " + fmt.format(Date(epochSeconds * 1000)) +
        (terminalId?.let { " · Terminal $it" } ?: "") +
        (if (changesNotSent) " · changes not sent yet" else "")
}

/** Truncates to [max] UTF-16 units without leaving a lone high surrogate at the cut. */
fun capText(input: String, max: Int = 2000): String {
    if (input.length <= max) return input
    val cut: String = input.substring(0, max)
    return if (cut.isNotEmpty() && cut.last().isHighSurrogate()) cut.dropLast(1) else cut
}

/** The rating chip's stored value for "not observed". The questionnaire and the server keep this spelling. */
const val RATING_NOT_OBSERVED = "N/O"
private const val RATING_NOT_OBSERVED_LABEL = "Didn't use"

/** What a rating chip shows; only the label changes, never the stored answer. */
fun ratingChipLabel(option: String): String = if (option == RATING_NOT_OBSERVED) RATING_NOT_OBSERVED_LABEL else option

/** The questionnaire's scale line with the chip's wording in place of "N/O". */
fun plainScale(scale: String): String = scale.replace(RATING_NOT_OBSERVED, RATING_NOT_OBSERVED_LABEL)

const val ANSWERS_SAVED_NOTE = "Your answers are saved on this phone as you go. You can stop and come back later."
