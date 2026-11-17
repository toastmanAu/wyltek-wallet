package com.wyltek.wallet.feedback

import android.content.Context
import com.wyltek.wallet.agent.store.AgentSecureStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

@Serializable
data class MerchantProfile(val name: String, val business_name: String, val location: String, val ckb_address: String)

@Serializable
data class TerminalLink(val label: String, val feedbackToken: String, val fw: String, val terminalId: String? = null) {
    /** The feedback token is a credential: never let the default data-class toString print it. */
    override fun toString(): String = "TerminalLink(label=$label, feedbackToken=<redacted>, fw=$fw, terminalId=$terminalId)"
}

@Serializable
data class SubmissionRecord(val submissionId: String, val submittedAt: Long, val terminalId: String)

@Serializable
data class FeedbackDraft(val answers: JsonObject = JsonObject(emptyMap()), val pendingSubmissionId: String? = null, val pendingAnswersHash: String? = null)

interface KeyValueBlobs {
    fun load(key: String): String?
    fun store(key: String, value: String)
    fun delete(key: String)
}

/** Production adapter: strings as UTF-8 bytes in the encrypted [AgentSecureStore] (the link holds a credential). */
class SecureKeyValueBlobs(context: Context) : KeyValueBlobs {
    private val secure = AgentSecureStore(context)
    override fun load(key: String): String? = secure.loadBlob(key)?.toString(Charsets.UTF_8)
    override fun store(key: String, value: String) = secure.storeBlob(key, value.toByteArray(Charsets.UTF_8))
    override fun delete(key: String) = secure.deleteBlob(key)
}

private val blobJson: Json = Json { ignoreUnknownKeys = true }

private const val KEY_PROFILE: String = "feedback.profile"
private const val KEY_LINK: String = "feedback.link"
private const val KEY_DRAFT: String = "feedback.draft"
private const val KEY_LAST: String = "feedback.last"
private const val KEY_SYNCED: String = "feedback.profile_synced"

/** Reads never throw (any failure in the blob source reads as absent); writes may still throw. */
class FeedbackStore(private val blobs: KeyValueBlobs) {
    fun profile(): MerchantProfile? = read(KEY_PROFILE)
    fun saveProfile(p: MerchantProfile) = write(KEY_PROFILE, p)

    fun link(): TerminalLink? = read(KEY_LINK)
    fun saveLink(l: TerminalLink) = write(KEY_LINK, l)

    fun draft(): FeedbackDraft = read(KEY_DRAFT) ?: FeedbackDraft()
    fun saveDraft(d: FeedbackDraft) = write(KEY_DRAFT, d)

    fun lastSubmission(): SubmissionRecord? = read(KEY_LAST)
    fun saveLastSubmission(r: SubmissionRecord) = write(KEY_LAST, r)

    /** SHA-256 of the profile JSON last accepted by PUT /v1/profile. */
    fun profileSyncedHash(): String? = try { blobs.load(KEY_SYNCED) } catch (_: Exception) { null }
    fun saveProfileSyncedHash(h: String) = blobs.store(KEY_SYNCED, h)

    /** A corrupt, wrong-shaped or incomplete blob reads as absent; reading never throws. */
    private inline fun <reified T> read(key: String): T? {
        return try {
            blobJson.decodeFromString<T>(blobs.load(key) ?: return null)
        } catch (_: Exception) { // SerializationException, or a failing blob source (keystore)
            null
        }
    }

    private inline fun <reified T> write(key: String, value: T) = blobs.store(key, blobJson.encodeToString(value))
}

private val PROFILE_TEXT: Regex = Regex("^[\\x20-\\x21\\x23-\\x5b\\x5d-\\x7e]{1,64}$")

/** Mirrors the Worker: each text field is 1..64 printable ASCII without '"' or '\' after trimming; mainnet address. */
fun profileValid(p: MerchantProfile): Boolean =
    listOf(p.name, p.business_name, p.location).all { PROFILE_TEXT.matches(it.trim()) } &&
        p.ckb_address.startsWith("ckb1")
