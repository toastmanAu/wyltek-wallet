package com.wyltek.wallet.feedback

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.UUID

enum class SubmitBlock { NONE, NO_PROFILE, NO_TERMINAL, TERMINAL_NOT_ENROLLED, NOTHING_ANSWERED }

data class FeedbackUiState(
    val schema: FeedbackSchema,
    val answers: FeedbackAnswers,
    val profile: MerchantProfile?,
    val block: SubmitBlock,
    val submitting: Boolean = false,
    val lastSubmittedAt: Long? = null,
    val terminalId: String? = null,
    val message: String? = null,
    val badKey: String? = null, // question id to scroll to after a rejection
)

private const val COMMENT_SUFFIX: String = "_comment"

/** Lowercase hex SHA-256 of the profile's canonical JSON (keys in wire order). Never logged. */
internal fun profileHash(p: MerchantProfile): String {
    val json: String = buildJsonObject {
        put("name", p.name)
        put("business_name", p.business_name)
        put("location", p.location)
        put("ckb_address", p.ckb_address)
    }.toString()
    return MessageDigest.getInstance("SHA-256").digest(json.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

class FeedbackViewModel(
    private val store: FeedbackStore,
    private val client: FeedbackClient,
    private val appVersion: String,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    private val newId: () -> String = { UUID.randomUUID().toString() },
    scope: CoroutineScope? = null,
) : ViewModel() {
    private val schema: FeedbackSchema = FeedbackSchemas.kenyaPilotV1()
    private val runScope: CoroutineScope by lazy { scope ?: viewModelScope }
    private val lock = Any()

    private var link: TerminalLink? = store.link()
    private var pendingId: String? = store.draft().pendingSubmissionId

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<FeedbackUiState> = _state.asStateFlow()

    private fun initialState(): FeedbackUiState {
        val answers = FeedbackAnswers.fromJson(schema, store.draft().answers)
        val profile = store.profile()
        val last = store.lastSubmission()
        return FeedbackUiState(
            schema = schema, answers = answers, profile = profile,
            block = blockOf(profile, link, answers),
            lastSubmittedAt = last?.submittedAt,
            terminalId = link?.terminalId ?: last?.terminalId,
        )
    }

    private fun blockOf(profile: MerchantProfile?, link: TerminalLink?, answers: FeedbackAnswers): SubmitBlock = when {
        profile == null || !profileValid(profile) -> SubmitBlock.NO_PROFILE
        link == null -> SubmitBlock.NO_TERMINAL
        link.feedbackToken.isEmpty() -> SubmitBlock.TERMINAL_NOT_ENROLLED
        validateAnswers(schema, answers) == "empty" -> SubmitBlock.NOTHING_ANSWERED
        else -> SubmitBlock.NONE
    }

    private fun reduce(transform: (FeedbackUiState) -> FeedbackUiState) {
        _state.value = transform(_state.value).let { it.copy(block = blockOf(it.profile, link, it.answers)) }
    }

    fun edit(change: (FeedbackAnswers) -> FeedbackAnswers) = synchronized(lock) {
        val next: FeedbackAnswers = change(_state.value.answers)
        if (next == _state.value.answers) return@synchronized
        store.saveDraft(FeedbackDraft(next.toJson(), pendingId))
        reduce { it.copy(answers = next, badKey = null) }
    }

    fun refresh() = synchronized(lock) {
        link = store.link()
        val profile = store.profile()
        reduce { it.copy(profile = profile, terminalId = link?.terminalId ?: it.terminalId) }
    }

    fun messageShown() = synchronized(lock) { reduce { it.copy(message = null) } }

    fun submit() {
        val token: String
        val profile: MerchantProfile
        val answers: FeedbackAnswers
        synchronized(lock) {
            val s = _state.value
            if (s.block != SubmitBlock.NONE || s.submitting) return
            val bad: String? = validateAnswers(schema, s.answers)
            if (bad != null) {
                val key: String = bad.substringAfter(':').removeSuffix(COMMENT_SUFFIX)
                reduce { it.copy(badKey = if (bad.startsWith("bad:")) key else null, message = rejectedMessage(bad)) }
                return
            }
            token = link?.feedbackToken ?: return
            profile = s.profile ?: return
            answers = s.answers
            reduce { it.copy(submitting = true, message = null, badKey = null) }
        }
        runScope.launch {
            try {
                send(token, profile, answers)
            } catch (e: CancellationException) {
                synchronized(lock) { reduce { it.copy(submitting = false) } }
                throw e
            } catch (_: Exception) {
                synchronized(lock) {
                    reduce { it.copy(submitting = false, message = "Something went wrong. Your answers are saved; try again.") }
                }
            }
        }
    }

    private suspend fun send(token: String, profile: MerchantProfile, answers: FeedbackAnswers) {
        val hash: String = profileHash(profile)
        if (store.profileSyncedHash() != hash && client.putProfile(token, profile) is SubmitResult.Stored) {
            store.saveProfileSyncedHash(hash)
        }
        val id: String = synchronized(lock) {
            val existing: String = pendingId ?: newId()
            pendingId = existing
            store.saveDraft(FeedbackDraft(_state.value.answers.toJson(), existing))
            existing
        }
        val submittedAt: Long = now()
        val result: SubmitResult = client.submit(token, id, submittedAt, profile, appVersion, answers.toJson())
        synchronized(lock) { apply(result, token, id, submittedAt) }
    }

    private fun apply(result: SubmitResult, token: String, id: String, submittedAt: Long) {
        when (result) {
            is SubmitResult.Stored -> {
                store.saveLastSubmission(SubmissionRecord(id, submittedAt, result.terminalId))
                val current: TerminalLink? = store.link()
                if (current != null && current.feedbackToken == token) {
                    val updated = current.copy(terminalId = result.terminalId)
                    store.saveLink(updated)
                    link = updated
                }
                pendingId = null
                // Keep the CURRENT answers (an edit may have landed while the request was in flight).
                store.saveDraft(FeedbackDraft(_state.value.answers.toJson(), null))
                reduce { it.copy(submitting = false, lastSubmittedAt = submittedAt, terminalId = result.terminalId) }
            }
            is SubmitResult.Rejected -> {
                val key: String? = result.detail.takeIf { it.startsWith("bad:") }?.substringAfter(':')?.removeSuffix(COMMENT_SUFFIX)
                reduce { it.copy(submitting = false, badKey = key, message = rejectedMessage(result.detail)) }
            }
            SubmitResult.Unauthorized -> fail("This terminal is no longer registered for the pilot. Contact the Blackbox team.")
            SubmitResult.TooLarge -> fail("Your answers are too long to send. Shorten the longest ones.")
            is SubmitResult.Unavailable -> fail("Could not reach the server. Your answers are saved; try again.")
        }
    }

    private fun fail(message: String) = reduce { it.copy(submitting = false, message = message) }

    private fun rejectedMessage(detail: String): String {
        if (detail.startsWith("bad:")) {
            val id: String = detail.substringAfter(':').removeSuffix(COMMENT_SUFFIX)
            val label: String? = schema.question(id)?.label
            if (label != null) return "One answer was not accepted: $label"
        }
        return "The form could not be accepted ($detail)."
    }
}
