package com.wyltek.wallet.agent.server

import com.wyltek.wallet.core.model.CkbAddress
import com.wyltek.wallet.core.model.LockScript
import com.wyltek.wallet.core.model.NetworkType
import com.wyltek.wallet.core.model.WalletAccount

// ── A paired terminal follows the Vault's network (mainnet -> testnet only) ─────
//
// A token is AUTHORISED against the account it is bound to, always. What a paired terminal's request is then
// SERVED on is the "effective" account, decided here. Pure functions: no I/O, no app state.

/** The account on this phone that holds [tokenAccount] (the address a token was minted for) among its addresses. */
fun boundAccountOf(tokenAccount: String, accounts: List<WalletAccount>): WalletAccount? =
    accounts.firstOrNull { a -> a.addresses.any { it.bech32m == tokenAccount } }

/** Same lock script: code hash, hash type and args (hex compared without regard to case). */
fun sameLock(a: LockScript, b: LockScript): Boolean =
    a.codeHash.equals(b.codeHash, ignoreCase = true) && a.hashType == b.hashType && a.args.equals(b.args, ignoreCase = true)

/**
 * The testnet account whose first address has the same lock script as [bound]'s first address, or null.
 * Accounts are per network in this app and a testnet twin exists only if the owner created one from the
 * same phrase, so null is the ordinary answer.
 */
fun testnetSiblingOf(bound: WalletAccount, accounts: List<WalletAccount>): WalletAccount? {
    val lock = bound.addresses.firstOrNull()?.lockScript ?: return null
    return accounts.firstOrNull { a ->
        a.network == NetworkType.TESTNET && a.id != bound.id &&
            a.addresses.firstOrNull()?.lockScript?.let { sameLock(it, lock) } == true
    }
}

/**
 * The testnet twin to save for [source], or null to save nothing. [testnetAddresses] are the addresses derived
 * for testnet from [source]'s own seed. A twin is made only for a MAINNET account, and only when the first
 * derived address is a ckt1 address with the SAME lock script as [source]'s first address: that is true for
 * secp256k1_blake160 and false for a lock whose code differs per network (a twin of those would not be the
 * same wallet, so the terminal could not follow to it).
 */
fun testnetTwinOf(source: WalletAccount, testnetAddresses: List<CkbAddress>, id: String, nowMs: Long): WalletAccount? {
    if (source.network != NetworkType.MAINNET || id.isEmpty() || id == source.id) return null
    val from = source.addresses.firstOrNull() ?: return null
    val to = testnetAddresses.firstOrNull() ?: return null
    if (testnetAddresses.any { it.network != NetworkType.TESTNET || !it.bech32m.startsWith("ckt1") }) return null
    if (!sameLock(from.lockScript, to.lockScript)) return null
    return WalletAccount(
        id = id, name = "${source.name} (testnet)", type = source.type, network = NetworkType.TESTNET,
        addresses = testnetAddresses, createdAt = nowMs, isHD = source.isHD
    )
}

/**
 * The account the wallet shows on [network]: [current] while it is on that network, else the oldest account
 * on it, else [current] unchanged (else the oldest of all when there is no current one).
 */
fun accountShownOn(network: NetworkType, current: WalletAccount?, accounts: List<WalletAccount>): WalletAccount? {
    val live = current?.let { c -> accounts.firstOrNull { it.id == c.id } }
    if (live != null && live.network == network) return live
    val byAge = accounts.sortedWith(compareBy<WalletAccount> { it.createdAt }.thenBy { it.id })
    return byAge.firstOrNull { it.network == network } ?: live ?: byAge.firstOrNull()
}

/**
 * The account a paired terminal's requests are served on.
 *
 * Only one move exists: a token bound to a MAINNET account, while the app-wide network is TESTNET, is served
 * on the testnet account with the same lock script, when the phone has one. Every other case is the bound
 * account.
 *
 * In particular a token bound to a TESTNET account is NEVER served on mainnet, whatever the app-wide network
 * is: a pairing must not gain authority over real money it was not given. The move is one-way, down in value.
 */
fun effectiveAccount(bound: WalletAccount, accounts: List<WalletAccount>, appNetwork: NetworkType): WalletAccount {
    if (bound.network != NetworkType.MAINNET || appNetwork != NetworkType.TESTNET) return bound
    return testnetSiblingOf(bound, accounts) ?: bound
}

/** [effectiveAccount] for a token's bound address; null when the bound account is no longer on this phone. */
fun effectiveAccountFor(tokenAccount: String, accounts: List<WalletAccount>, appNetwork: NetworkType): WalletAccount? =
    boundAccountOf(tokenAccount, accounts)?.let { effectiveAccount(it, accounts, appNetwork) }

sealed class TerminalNetworkResult {
    data object BadToken : TerminalNetworkResult()
    data class Ok(val network: NetworkType) : TerminalNetworkResult()
}

sealed interface TerminalLogoResult {
    data object BadToken : TerminalLogoResult
    /** No logo is published. */
    data object None : TerminalLogoResult
    class Ok(val blob: ByteArray) : TerminalLogoResult
}

/**
 * GET /v1/terminal/logo: [authorisedTokenId] is the paired token's id, null when [terminalAuth] refused;
 * [boundAccountPresent] is whether the token's bound account is still on this phone (as /network requires).
 * Either failing is a bad token, whatever the store holds.
 */
fun terminalLogoReply(authorisedTokenId: String?, boundAccountPresent: Boolean, publishedBlob: () -> ByteArray?): TerminalLogoResult {
    if (authorisedTokenId == null || !boundAccountPresent) return TerminalLogoResult.BadToken
    val blob = publishedBlob() ?: return TerminalLogoResult.None
    return TerminalLogoResult.Ok(blob)
}

/** The announce path: an unauthorised token learns nothing and records nothing (null); otherwise record the report and announce. */
fun terminalLogoAnnounceReply(authorisedTokenId: String?, report: (String) -> Unit, announced: () -> String): String? {
    if (authorisedTokenId == null) return null
    report(authorisedTokenId)
    return announced()
}

sealed interface TerminalPinResult {
    data object BadToken : TerminalPinResult
    /** No owner PIN is set. */
    data object None : TerminalPinResult
    class Ok(val record: ByteArray) : TerminalPinResult
}

/** GET /v1/terminal/pin: as [terminalLogoReply]; an unauthorised token or a gone bound account reads nothing. */
fun terminalPinReply(authorisedTokenId: String?, boundAccountPresent: Boolean, record: () -> ByteArray?): TerminalPinResult {
    if (authorisedTokenId == null || !boundAccountPresent) return TerminalPinResult.BadToken
    val rec = record() ?: return TerminalPinResult.None
    return TerminalPinResult.Ok(rec)
}

/** The PIN announce path: an unauthorised token learns nothing, records nothing and reads nothing (null); null too when no PIN is set. */
fun terminalPinAnnounceReply(authorisedTokenId: String?, report: (String) -> Unit, announced: () -> String?): String? {
    if (authorisedTokenId == null) return null
    report(authorisedTokenId)
    return announced()
}

/**
 * The word GET /v1/terminal/network sends, and the one a terminal claims in `x-terminal-network`. It names the
 * ADDRESS PREFIX family (ckb1 = "mainnet", ckt1 = "testnet"), which is all the terminal can know: a devnet account
 * has ckt1 addresses and is "testnet" here. Only MAINNET is ever called "mainnet".
 */
fun terminalNetworkWord(network: NetworkType): String = if (network == NetworkType.MAINNET) "mainnet" else "testnet"

/**
 * A chain read is answered only while the terminal and the phone agree on the network. After a network switch
 * the terminal can lag by up to about half a minute; without this check a payment on one network could confirm a sale
 * priced on the other (the lock, and so the search, is the same on both).
 *
 * [claimed] is the terminal's `x-terminal-network` header: its own network, from its receive address. A
 * terminal that sends none (firmware from before the follow) is answered only while it is served on the
 * account it is bound to, which is how it always was; while it would be served on the testnet twin it is refused.
 */
fun chainReadNetworkOk(claimed: String?, bound: NetworkType, served: NetworkType): Boolean =
    if (claimed == null) served == bound else claimed == terminalNetworkWord(served)

/**
 * True when [to] is written for [network] (ckb1… on mainnet, ckt1… otherwise). An empty [to] (an intent with
 * no recipient) passes. An address decodes to the same lock on both networks, so without this check a refund
 * the terminal asked for on testnet and the owner approved after switching back would be paid on mainnet.
 */
fun recipientOnNetwork(to: String, network: NetworkType): Boolean {
    if (to.isEmpty()) return true
    val prefix = if (network == NetworkType.MAINNET) "ckb1" else "ckt1"
    return to.startsWith(prefix, ignoreCase = true)
}

/**
 * Why a send typed into the wallet must be refused, or null to let it go. The lock is the same script on both
 * networks, so an account labelled for one network can sign on the other: the send goes ahead only when the
 * account, the app-wide network and the recipient's address all name the SAME network.
 */
fun walletSendRefusal(from: WalletAccount, to: String, appNetwork: NetworkType): String? = when {
    from.network != appNetwork -> SEND_REFUSED_ACCOUNT_NETWORK
    to.isEmpty() || !recipientOnNetwork(to, appNetwork) -> SEND_REFUSED_RECIPIENT_NETWORK
    else -> null
}

const val SEND_REFUSED_ACCOUNT_NETWORK: String =
    "This account is not on the network the Vault is set to. Change network in Settings, then try again."
const val SEND_REFUSED_RECIPIENT_NETWORK: String =
    "That address is for a different network than the one the Vault is set to. Nothing was sent."

const val NOTE_TERMINAL_FOLLOWS: String = "Your terminal follows this change within about a minute and will show a notice."
const val NOTE_TERMINAL_TESTNET_ONLY: String = "It will take testnet payments only until you switch back."
const val NOTE_TERMINAL_STAYS: String = "Your terminal stays on mainnet."
const val NOTE_TWIN_ADDED: String = "A testnet account for the same wallet (same recovery phrase) was added to this Vault."

/**
 * What to tell the owner after switching the app-wide network to [newNetwork] with a terminal paired.
 * [pairingTokenAccount] is the address the pairing token is bound to (null = no terminal paired). Null = say
 * nothing: no terminal, its account is gone, or it is bound to a testnet account (it never moves).
 */
fun networkSwitchNote(pairingTokenAccount: String?, accounts: List<WalletAccount>, newNetwork: NetworkType): String? {
    val bound = pairingTokenAccount?.let { boundAccountOf(it, accounts) } ?: return null
    if (bound.network != NetworkType.MAINNET) return null
    if (testnetSiblingOf(bound, accounts) == null) return NOTE_TERMINAL_STAYS
    return when (newNetwork) {
        NetworkType.TESTNET -> "$NOTE_TERMINAL_FOLLOWS $NOTE_TERMINAL_TESTNET_ONLY"
        NetworkType.MAINNET -> NOTE_TERMINAL_FOLLOWS
        else -> NOTE_TERMINAL_STAYS
    }
}

/**
 * The account a paired terminal's AUTHORISED intent runs on, or null to refuse it. [served] is [bound] or its
 * testnet twin (see [effectiveAccount]).
 *  - A send (send_ckb, send_udt) runs on [served], and only to a recipient written for that network: the same
 *    address string decodes to the same lock on both networks, and execution is resolved when the owner
 *    approves, which can be after a network switch.
 *  - Anything else runs on the bound account as it always did, and is refused while the terminal is served on
 *    the twin: only payments follow the network.
 */
fun terminalExecutionAccount(bound: WalletAccount, served: WalletAccount, op: String, to: String): WalletAccount? = when {
    op == "send_ckb" || op == "send_udt" -> served.takeIf { to.isNotEmpty() && recipientOnNetwork(to, it.network) }
    served == bound -> bound
    else -> null
}
