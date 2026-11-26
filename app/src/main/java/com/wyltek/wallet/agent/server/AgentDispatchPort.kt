package com.wyltek.wallet.agent.server

import com.wyltek.wallet.agent.DispatchResult
import com.wyltek.wallet.core.native.Intent

/**
 * Minimal seam between the Ktor HTTP layer and the agent backend.
 * [AgentGatewayPort] is implemented by an adapter over [com.wyltek.wallet.agent.AgentGateway]
 * on device, and by a pure fake in host JVM tests.
 */
interface AgentDispatchPort {
    suspend fun dispatch(
        token: String,
        intent: Intent,
        sourceIp: String,
        nowUnix: Long
    ): DispatchResult

    suspend fun pendingStatus(id: Long): IntentStatusResponse?

    suspend fun accounts(): List<AccountInfo>

    /** Relay-compatible async facade: accept an intent, return an opaque intent_id the
     *  POS polls. Idempotent per (token, nonce). */
    suspend fun submitRelayIntent(token: String, intent: Intent, sourceIp: String, nowUnix: Long): String

    /** Poll a relay-facade intent by intent_id. Null = unknown/not-yet-tracked → 404. */
    suspend fun relayIntentStatus(intentId: String): IntentStatusResponse?

    /** Token-gated, method-whitelisted proxy of a CKB read RPC to the phone's node.
     *  Reads only (get_cells_capacity / get_transactions); returns the node body verbatim. */
    suspend fun proxyChainRead(token: String, method: String, rawBody: String): ChainProxyResult

    /** As above, with the terminal's own network (`x-terminal-network`, null when not sent): see [chainReadNetworkOk]. */
    suspend fun proxyChainRead(token: String, method: String, rawBody: String, terminalNetwork: String?): ChainProxyResult =
        proxyChainRead(token, method, rawBody)

    /** D3 spec §6: verify + settle a journal batch. Token in `x-device-token`, scope `prepaid_settle`. */
    suspend fun prepaidJournal(token: String, entriesHex: String, sourceIp: String, nowUnix: Long): PrepaidJournalResult = PrepaidJournalResult.BadToken
    suspend fun prepaidCards(token: String, sourceIp: String, nowUnix: Long): PrepaidCardsResult = PrepaidCardsResult.BadToken

    /** Vouchers spec §5.2: active staff keys for terminals. Token in `x-device-token`, scope `prepaid_settle`. */
    suspend fun prepaidStaff(token: String, sourceIp: String, nowUnix: Long): PrepaidStaffResult = PrepaidStaffResult.BadToken

    /** Merchant onboarding: the profile a paired terminal fetches. Any known unrevoked token, no scope. */
    suspend fun merchantProfile(token: String, sourceIp: String, nowUnix: Long): MerchantProfileResult = MerchantProfileResult.BadToken

    /** Merchant onboarding: a paired terminal announces itself. Any known unrevoked token, no scope. */
    suspend fun terminalHello(token: String, hello: TerminalHello, sourceIp: String, nowUnix: Long): TerminalHelloResult = TerminalHelloResult.BadToken

    /**
     * The network a paired terminal's requests are served on (see [effectiveAccount]). Same token rule as
     * [merchantProfile]. A token whose bound account is gone is a bad token.
     */
    suspend fun terminalNetwork(token: String, sourceIp: String, nowUnix: Long): TerminalNetworkResult = TerminalNetworkResult.BadToken

    /**
     * Called after a successful network answer. [terminalLogo] is the request's validated x-terminal-logo (null = not sent);
     * returns the announced logo id (16 hex or `none`) for the response header, or null when the token is not authorised.
     */
    suspend fun terminalLogoAnnounce(token: String, terminalLogo: String?, nowUnix: Long): String? = null

    /**
     * The owner PIN id for the reply header (16 hex), null when the token is not authorised or no PIN is set.
     * [terminalPin] is the request's validated x-terminal-pin (null = not sent); it is reported to the store only when
     * [report] (the set-up profile fetch announces without reporting).
     */
    suspend fun terminalOwnerPinAnnounce(token: String, terminalPin: String?, nowUnix: Long, report: Boolean): String? = null

    /** The owner PIN record for the paired terminal. Same token rule as [terminalLogo]. */
    suspend fun terminalOwnerPin(token: String): TerminalPinResult = TerminalPinResult.BadToken

    /** The published logo blob for the paired terminal. Same token rule as [terminalNetwork]. */
    suspend fun terminalLogo(token: String): TerminalLogoResult = TerminalLogoResult.BadToken
}
