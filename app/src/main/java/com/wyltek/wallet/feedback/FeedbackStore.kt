package com.wyltek.wallet.feedback

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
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
data class SubmissionRecord(
    val submissionId: String,
    val submittedAt: Long,
    val terminalId: String,
    /** SHA-256 of the answers JSON that was stored; null for a record saved before this field existed. */
    val answersHash: String? = null,
)

@Serializable
data class FeedbackDraft(val answers: JsonObject = JsonObject(emptyMap()), val pendingSubmissionId: String? = null, val pendingAnswersHash: String? = null)

interface KeyValueBlobs {
    fun load(key: String): String?
    fun store(key: String, value: String)
    fun delete(key: String)
    /**
     * Stores and only returns once the value is durable; throws when it could not be written. The default
     * delegates to [store], so a fake that does not override it behaves exactly as [store] does in tests.
     */
    fun storeDurably(key: String, value: String) = store(key, value)
}

/**
 * Production adapter: strings in their own EncryptedSharedPreferences file (the link holds a credential),
 * kept apart from the agent's secret store so a draft save never rewrites the agent database passphrase.
 * The master-key scheme mirrors AgentSecureStore.
 */
class SecureKeyValueBlobs(context: Context) : KeyValueBlobs {
    private val prefs = EncryptedSharedPreferences.create(
        context,
        "feedback_secure_store",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )
    override fun load(key: String): String? = prefs.getString(key, null)
    override fun store(key: String, value: String) { prefs.edit().putString(key, value).apply() }
    override fun delete(key: String) { prefs.edit().remove(key).apply() }
    override fun storeDurably(key: String, value: String) {
        if (!prefs.edit().putString(key, value).commit()) throw IllegalStateException("secure store write failed")
    }
}

private val blobJson: Json = Json { ignoreUnknownKeys = true }

private const val KEY_PROFILE: String = "feedback.profile"
private const val KEY_LINK: String = "feedback.link"
private const val KEY_DRAFT: String = "feedback.draft"
private const val KEY_DRAFT_UNREADABLE: String = "feedback.draft.unreadable"
private const val KEY_LAST: String = "feedback.last"
private const val KEY_SYNCED: String = "feedback.profile_synced"
private const val KEY_PAIRING_TOKEN_ID: String = "feedback.pairing_token_id"
/** Process-wide: the list is read-modified-written by different view models (a previous run may still be retiring). */
private val WIZARD_TOKENS_LOCK = Any()
/** Process-wide: one wizard run may be restoring the pairing id while the next one saves its own. */
private val PAIRING_ID_LOCK = Any()
private const val KEY_WIZARD_TOKENS: String = "feedback.wizard_tokens"

/** A pairing key the setup wizard minted: the shop account's address and the key's id (never the secret). */
@Serializable
data class WizardTokenRef(val account: String, val tokenId: String)

/** Reads never throw (any failure in the blob source reads as absent); writes may still throw. */
class FeedbackStore(private val blobs: KeyValueBlobs) {
    fun profile(): MerchantProfile? = read(KEY_PROFILE)
    fun saveProfile(p: MerchantProfile) = write(KEY_PROFILE, p)

    fun link(): TerminalLink? = read(KEY_LINK)
    fun saveLink(l: TerminalLink) = write(KEY_LINK, l)

    /**
     * An unparseable draft blob is copied once to [KEY_DRAFT_UNREADABLE] (overwriting any earlier copy) before the
     * empty draft is returned, so the next edit cannot destroy the only copy. A failing blob source copies nothing.
     */
    fun draft(): FeedbackDraft {
        val raw: String = try { blobs.load(KEY_DRAFT) } catch (_: Exception) { null } ?: return FeedbackDraft()
        return try {
            blobJson.decodeFromString<FeedbackDraft>(raw)
        } catch (_: Exception) {
            try { blobs.store(KEY_DRAFT_UNREADABLE, raw) } catch (_: Exception) { /* nothing more can be done */ }
            FeedbackDraft()
        }
    }
    fun saveDraft(d: FeedbackDraft) = write(KEY_DRAFT, d)

    fun lastSubmission(): SubmissionRecord? = read(KEY_LAST)
    fun saveLastSubmission(r: SubmissionRecord) = write(KEY_LAST, r)

    /** SHA-256 of the profile JSON last accepted by PUT /v1/profile. */
    fun profileSyncedHash(): String? = try { blobs.load(KEY_SYNCED) } catch (_: Exception) { null }
    fun saveProfileSyncedHash(h: String) = blobs.store(KEY_SYNCED, h)

    /** Id (not the secret) of the pairing token the setup wizard minted; the terminal routes accept only that token. */
    fun pairingTokenId(): String? = try { blobs.load(KEY_PAIRING_TOKEN_ID) } catch (_: Exception) { null }
    fun savePairingTokenId(id: String) = synchronized(PAIRING_ID_LOCK) { blobs.store(KEY_PAIRING_TOKEN_ID, id) }

    /** Saves [id] and returns the id it replaced (null = none), as one step. */
    fun swapPairingTokenId(id: String): String? = synchronized(PAIRING_ID_LOCK) {
        val before = pairingTokenId()
        blobs.store(KEY_PAIRING_TOKEN_ID, id)
        before
    }

    /**
     * Compare-and-set for an abandoned run: puts [prior] back (or clears the id when it is null) ONLY if the stored id
     * is still [expected], this run's own key. A newer run's id is never overwritten. True when it wrote.
     */
    fun restorePairingTokenIdIf(expected: String, prior: String?): Boolean = synchronized(PAIRING_ID_LOCK) {
        if (pairingTokenId() != expected) return@synchronized false
        if (prior != null) blobs.store(KEY_PAIRING_TOKEN_ID, prior) else blobs.delete(KEY_PAIRING_TOKEN_ID)
        true
    }

    /**
     * The marker for "minted by the setup wizard": the registry has no such field, so the wizard records each key's
     * id here. Keys the owner mints by hand on the Agent screen are never in this list. Reads never throw.
     */
    fun wizardTokens(): List<WizardTokenRef> = read<List<WizardTokenRef>>(KEY_WIZARD_TOKENS) ?: emptyList()
    fun recordWizardToken(ref: WizardTokenRef) = synchronized(WIZARD_TOKENS_LOCK) {
        val all = wizardTokens()
        if (all.none { it.tokenId == ref.tokenId }) write(KEY_WIZARD_TOKENS, all + ref)
    }
    fun forgetWizardToken(tokenId: String) = synchronized(WIZARD_TOKENS_LOCK) {
        write(KEY_WIZARD_TOKENS, wizardTokens().filter { it.tokenId != tokenId })
    }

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
        bech32mValid(p.ckb_address, listOf("ckb"))
