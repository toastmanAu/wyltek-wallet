package com.wyltek.wallet.onboarding

import com.wyltek.wallet.agent.PrepaidGatewayMapping
import com.wyltek.wallet.core.model.AccountType
import com.wyltek.wallet.core.model.NetworkType
import com.wyltek.wallet.core.model.WalletAccount
import com.wyltek.wallet.core.native.CapInfo
import com.wyltek.wallet.core.native.Scope
import com.wyltek.wallet.core.native.TokenSpec

/**
 * A shop wallet is a classic account on the CKB main network whose first address uses the
 * standard secp256k1_blake160 lock. Post-quantum, hybrid, testnet/devnet accounts and an account
 * with no address are not eligible.
 */
fun merchantEligible(account: WalletAccount): Boolean {
    if (account.type != AccountType.CLASSIC || account.network != NetworkType.MAINNET) return false
    val first = account.addresses.firstOrNull() ?: return false
    return first.lockScript.codeHash.equals(PrepaidGatewayMapping.SECP256K1_BLAKE160_CODE_HASH, ignoreCase = true)
}

/** The auto-approve limit on the wizard's key, in shannons. NOT 0: see [wizardTokenSpec]. */
const val WIZARD_AUTO_LIMIT_SHANNONS: Long = 1L

/** The wizard key's lifetime: 100 years of 365 days. Functionally no expiry; see [wizardTokenSpec]. */
const val WIZARD_TOKEN_LIFETIME_SECONDS: Long = 100L * 365L * 24L * 3600L

/**
 * The pairing key the setup wizard mints for a till: SEND_CKB only, one CKB cap
 * (cumulative 0, no window, auto limit 1 shannon), expiry [WIZARD_TOKEN_LIFETIME_SECONDS] after
 * [nowUnixSeconds], no recipient or IP allowlist.
 *
 * Why an expiry at all. The token id is a hash of the spec alone: account, scopes, caps and ttl,
 * with no nonce (`rust-core/src/agent/token.rs`, `blake_id`). The registry's primary key is that id,
 * so a second mint of an identical spec for the same wallet collides and every pairing after the
 * first would fail. A ttl 100 years after the mint time makes each run's spec, and so its id,
 * different, while being functionally no expiry. Checked against rust-core (final fix wave,
 * 2026-11-18): `ttl_unix` is an i64 (types.rs), mint turns it into
 * `UNIX_EPOCH + Duration::from_secs(exp as u64)` and adds `check if time($t), $t <= exp` (token.rs);
 * biscuit dates are u64 seconds (biscuit-auth 5 `Term::Date(u64)`, protobuf `uint64 date`), so
 * nothing truncates to 32 bits; and no code in rust-core or the app caps a token's lifetime.
 * Measured with real mints against the rust-core crate: two mints of the old spec gave the same
 * id; mint times one second apart gave different ids; `decide` returned NeedApproval for 100 CKB
 * from now until exactly the ttl and Deny one second after it, and AllowAuto for 1 shannon.
 * Two wizard runs within the same second would still collide; that is refused as a
 * DuplicateTokenException (AgentTokenService), which the wizard shows as a retryable error.
 *
 * Why these values. This key lets a till ask this phone to send real mainnet funds (refunds,
 * sweeps), so every such send must reach the approval screen. Checked against the policy code
 * (task A2, 2026-11-18; paths relative to the repo root):
 *
 * (a) Decision for this cap. `rust-core/src/agent/policy.rs:70`:
 *     `if cap.auto_limit > 0 && intent.amount > cap.auto_limit { NeedApproval } else { AllowAuto }`.
 *     With auto_limit = 1: a request of 1 shannon is AllowAuto; 2 shannons or more, including the
 *     whole balance, is NeedApproval; the 1,000th request is NeedApproval too, because no cap here
 *     can deny (below). Pinned by the Rust tests `wizard_cap_auto_limit_one_shannon` and
 *     `wizard_cap_repeated_requests_never_deny` in policy.rs.
 * (b) What 0 means. `cumulative = 0` is UNLIMITED, not deny-all (policy.rs:53,
 *     `if cap.cumulative > 0 && new_cumulative > cap.cumulative`). The window applies only when
 *     both window values are above 0 (policy.rs:59). `auto_limit = 0` means NO auto limit, so
 *     EVERY send is automatic (policy.rs:70, the `cap.auto_limit > 0 &&` guard; pinned by
 *     `auto_limit_zero_means_every_amount_is_auto`). That is why the auto limit here is 1, not 0.
 * (c) An empty caps list denies every request: Rust policy.rs:47-50 and, before Rust is called,
 *     `app/.../agent/AgentActionDispatcher.kt:55-56` (again at :115-116 on approval). Dropping the
 *     cap fails closed. When a token is decoded, a missing auto_limit fact reads back as 0
 *     (`rust-core/src/agent/token.rs:156-165`), which would mean automatic sends.
 * (d) The asset must equal the intent's asset exactly, so "CKB" with that case
 *     (policy.rs:47, AgentActionDispatcher.kt:55). Amounts are in shannons (1 CKB = 100,000,000;
 *     AgentGateway.kt:115-118 formats them).
 * (e) The Kotlin layer adds no approval gate of its own: AllowAuto goes straight to
 *     `executeAuto` and `sendCkb` (AgentActionDispatcher.kt:87, :139-174) with no prompt; only
 *     NeedApproval creates a pending row (:70-86) and a notification (AgentGateway.kt:114-121).
 *     There is no global auto-approve setting. The HTTP router (`agent/server/AgentRouter.kt:70`)
 *     and the relay (`agent/relay/RelayClient.kt:117`, AgentGateway.submitRelayIntent) use the
 *     same dispatch, and till refunds and sweeps are plain `send_ckb` intents on that path.
 *
 * Residual: with auto_limit = 1, sends of 0 or 1 shannon are still AllowAuto by policy.rs:70.
 * They cannot form a valid cell (a secp-locked cell needs at least 61 CKB), so the node rejects
 * them and the ledger reservation rolls back. Protection for those two values therefore rests on
 * chain rules, not on the policy. A policy change that makes "always ask" expressible is a
 * separate follow-up.
 */
fun wizardTokenSpec(account: String, nowUnixSeconds: Long): TokenSpec {
    require(nowUnixSeconds >= 0) { "the clock must not be before 1970" }
    return TokenSpec(
        account = account,
        scopes = listOf(Scope.SEND_CKB),
        caps = listOf(
            CapInfo(
                asset = "CKB",
                cumulative = 0L,
                windowSeconds = 0L,
                windowLimit = 0L,
                autoLimit = WIZARD_AUTO_LIMIT_SHANNONS
            )
        ),
        ttlUnix = nowUnixSeconds + WIZARD_TOKEN_LIFETIME_SECONDS,
        allowTo = emptyList(),
        allowIp = emptyList()
    )
}
