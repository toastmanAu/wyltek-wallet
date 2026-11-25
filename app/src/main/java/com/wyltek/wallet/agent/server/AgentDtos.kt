package com.wyltek.wallet.agent.server

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class IntentRequest(
    val token: String,
    val op: String,
    val asset: String,
    val to: String = "",
    val amount: Long = 0,
    val nonce: String,
    val action: String? = null,
    val daoRef: String? = null
)

@Serializable
data class IntentResponse(
    val status: String,           // "sent" | "needs_approval" | "denied" | "failed"
    val txHash: String? = null,
    val pendingId: Long? = null,
    val reason: String? = null
)

@Serializable
data class IntentStatusResponse(
    val status: String,
    val txHash: String? = null,
    val error: String? = null
)

@Serializable
data class AccountInfo(
    val tokenId: String,
    val account: String,
    val revoked: Boolean
)

@Serializable
data class RelayAcceptResponse(
    val status: String,
    @SerialName("intent_id") val intentId: String
)

/** Result of a token-gated, method-whitelisted CKB read-RPC proxy call. */
sealed class ChainProxyResult {
    data class Ok(val body: String) : ChainProxyResult()
    object BadToken : ChainProxyResult()
    object BadMethod : ChainProxyResult()
    /** The terminal and the phone are on different networks right now (see chainReadNetworkOk). */
    object WrongNetwork : ChainProxyResult()
    data class Upstream(val message: String) : ChainProxyResult()
}

@Serializable data class PrepaidJournalRequest(@SerialName("entries_hex") val entriesHex: String)
@Serializable data class JournalVerdictDto(val index: Int, val verdict: String, @SerialName("tx_hash") val txHash: String? = null)
@Serializable data class PrepaidJournalResponse(val results: List<JournalVerdictDto>)
@Serializable data class PrepaidCardDto(@SerialName("reserve_id") val reserveId: String, @SerialName("balance_units") val balanceUnits: Int, val revoked: Boolean)
@Serializable data class PrepaidCardsResponse(val cards: List<PrepaidCardDto>)

sealed class PrepaidJournalResult {
    data object BadToken : PrepaidJournalResult()
    data class BadRequest(val reason: String) : PrepaidJournalResult()
    data class Ok(val results: List<JournalVerdictDto>) : PrepaidJournalResult()
}
/** Final review MEDIUM-1: key id, PIN version and PIN check only. The uid and originality signature are the whole clone material
 *  of a staff tag, so they never leave the Vault; a terminal computes key_id = blake2b(uid ‖ READ_SIG)[..8] on tap and compares. */
@Serializable data class StaffKeyDto(@SerialName("key_id") val keyId: String, @SerialName("pin_ver") val pinVer: Int, @SerialName("pin_check") val pinCheck: String)
@Serializable data class StaffKeysResponse(val staff: List<StaffKeyDto>)
sealed class PrepaidStaffResult {
    data object BadToken : PrepaidStaffResult()
    data class Ok(val staff: List<StaffKeyDto>) : PrepaidStaffResult()
}
sealed class PrepaidCardsResult {
    data object BadToken : PrepaidCardsResult()
    data class Ok(val cards: List<PrepaidCardDto>) : PrepaidCardsResult()
}

// ── Merchant onboarding: terminal-facing routes ──────────────────────────────

/** Body of POST /v1/terminal/hello. [feedback_token] is a credential: never in toString. */
@Serializable
data class TerminalHello(val label: String, val feedback_token: String, val fw: String) {
    override fun toString(): String = "TerminalHello(label=$label, feedback_token=<redacted>, fw=$fw)"
}

sealed class MerchantProfileResult {
    data object BadToken : MerchantProfileResult()
    data object NotSet : MerchantProfileResult()
    data class Ok(val profile: com.wyltek.wallet.feedback.MerchantProfile) : MerchantProfileResult()
}

sealed class TerminalHelloResult {
    data object BadToken : TerminalHelloResult()
    data object BadRequest : TerminalHelloResult()
    data object Ok : TerminalHelloResult()
}

/** Largest hello body the router will parse. */
const val MAX_HELLO_BODY_BYTES: Int = 512

private val HELLO_LABEL = Regex("^[\\x20-\\x7E&&[^\"\\\\]]{0,31}$")
private val HELLO_TOKEN = Regex("^([0-9a-f]{64})?$")
private val HELLO_FW = Regex("^[0-9A-Za-z._-]{1,12}$")

/** label 0..31 printable ASCII without `"` and `\`; token empty or 64 lowercase hex; fw 1..12 of [0-9A-Za-z._-]. */
fun helloValid(h: TerminalHello): Boolean =
    HELLO_LABEL.matches(h.label) && HELLO_TOKEN.matches(h.feedback_token) && HELLO_FW.matches(h.fw)

/** A stored profile is only handed to a terminal when it passes the shared validator. */
/**
 * The profile answer for a terminal whose token is bound to the account with first address [boundFirstAddress]: the
 * stored profile only when it is valid and its ckb_address is that address, otherwise NotSet (404). A token bound to
 * another wallet, or to an account no longer on this phone (null), is never told the shop's receiving address.
 */
fun merchantProfileReply(stored: com.wyltek.wallet.feedback.MerchantProfile?, boundFirstAddress: String?): MerchantProfileResult =
    if (stored != null && boundFirstAddress != null && stored.ckb_address == boundFirstAddress &&
        com.wyltek.wallet.feedback.profileValid(stored))
        // profileValid checks the trimmed text, so emit the trimmed copy (no stray control characters in the JSON).
        MerchantProfileResult.Ok(stored.copy(name = stored.name.trim(), business_name = stored.business_name.trim(), location = stored.location.trim()))
    else MerchantProfileResult.NotSet

/**
 * The first address of the account a token is bound to: the account on this phone that holds [tokenAccount] (the
 * address the token was minted for) among its addresses. Null when no account holds it.
 */
fun firstAddressOfBoundAccount(tokenAccount: String, accounts: List<com.wyltek.wallet.core.model.WalletAccount>): String? =
    accounts.firstOrNull { a -> a.addresses.any { it.bech32m == tokenAccount } }?.addresses?.firstOrNull()?.bech32m

/** Keep the previous terminal id only when the terminal presents the same feedback token as before. */
fun terminalIdToKeep(previous: com.wyltek.wallet.feedback.TerminalLink?, newToken: String): String? =
    if (previous != null && newToken.isNotEmpty() && previous.feedbackToken == newToken) previous.terminalId else null

/** The terminal routes accept only the pairing token the wizard minted: known, unrevoked, and its id matches the stored one. */
fun terminalTokenAllowed(found: Boolean, revoked: Boolean, tokenId: String?, pairingTokenId: String?): Boolean =
    found && !revoked && pairingTokenId != null && tokenId == pairingTokenId
