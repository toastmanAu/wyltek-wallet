package com.wyltek.wallet.agent

import android.app.NotificationManager
import android.content.Context
import android.util.Log
import com.wyltek.wallet.agent.relay.RelayPairing
import com.wyltek.wallet.agent.server.AgentTls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import com.wyltek.wallet.agent.db.AgentDatabaseFactory
import com.wyltek.wallet.agent.server.AccountInfo
import com.wyltek.wallet.agent.server.AgentDispatchPort
import com.wyltek.wallet.agent.server.ChainProxyResult
import com.wyltek.wallet.agent.server.IntentStatusResponse
import com.wyltek.wallet.agent.service.AgentNotifications
import com.wyltek.wallet.agent.store.AgentSecureStore
import com.wyltek.wallet.core.model.DaoDeposit
import com.wyltek.wallet.core.model.LockScript
import com.wyltek.wallet.core.model.WalletAccount
import com.wyltek.wallet.core.native.Intent
import com.wyltek.wallet.data.WalletRepository
import com.wyltek.wallet.data.WalletResult
import com.wyltek.wallet.agent.server.JournalVerdictDto
import com.wyltek.wallet.agent.server.PrepaidCardsResult
import com.wyltek.wallet.agent.server.PrepaidJournalResult
import com.wyltek.wallet.agent.server.PrepaidStaffResult
import com.wyltek.wallet.agent.server.MerchantProfileResult
import com.wyltek.wallet.agent.server.TerminalHello
import com.wyltek.wallet.agent.server.TerminalHelloResult
import com.wyltek.wallet.agent.server.helloValid
import com.wyltek.wallet.agent.server.firstAddressOfBoundAccount
import com.wyltek.wallet.agent.server.merchantProfileReply
import com.wyltek.wallet.agent.server.terminalIdToKeep
import com.wyltek.wallet.agent.server.terminalTokenAllowed
import com.wyltek.wallet.agent.server.TerminalLogoResult
import com.wyltek.wallet.agent.server.terminalLogoAnnounceReply
import com.wyltek.wallet.agent.server.terminalLogoReply
import com.wyltek.wallet.agent.server.TerminalNetworkResult
import com.wyltek.wallet.agent.server.TerminalPinResult
import com.wyltek.wallet.agent.server.terminalPinAnnounceReply
import com.wyltek.wallet.agent.server.terminalPinReply
import com.wyltek.wallet.agent.server.chainReadNetworkOk
import com.wyltek.wallet.agent.server.effectiveAccount
import com.wyltek.wallet.agent.server.effectiveAccountFor
import com.wyltek.wallet.agent.server.networkSwitchNote
import com.wyltek.wallet.agent.server.terminalExecutionAccount
import com.wyltek.wallet.prepaid.RoomVoucherStore
import com.wyltek.wallet.prepaid.StaffKeyService
import com.wyltek.wallet.prepaid.VoucherService
import com.wyltek.wallet.prepaid.VoucherStore
import com.wyltek.wallet.prepaid.wireVoucherService
import com.wyltek.wallet.core.model.NetworkType
import com.wyltek.wallet.core.native.authorizeOp
import com.wyltek.wallet.core.native.tokenIdOf
import com.wyltek.wallet.prepaid.NativeProtocol
import com.wyltek.wallet.prepaid.PrepaidKeys
import com.wyltek.wallet.prepaid.PrepaidService
import com.wyltek.wallet.prepaid.PrepaidStore
import com.wyltek.wallet.prepaid.RoomPrepaidStore
import com.wyltek.wallet.prepaid.RpcChainPort
import com.wyltek.wallet.prepaid.SecpSigner
import java.math.BigInteger

/**
 * Facade that wires all on-device Agent Gateway components from a [Context].
 * Manual DI — mirrors the pattern used by WalletRepository itself.
 *
 * Implements [AgentDispatchPort] so [AgentGatewayService] can pass `agentGateway`
 * directly to `AgentHttpServer`/`routeAgentRequest` without an extra adapter.
 */
class AgentGateway(context: Context) : AgentDispatchPort {
    private val app = context.applicationContext
    internal val secure = AgentSecureStore(app)
    /** Accounts, key storage and prepaid. Its node follows the app-wide network, so token requests never use it for chain access. */
    private val repository = WalletRepository(app)

    /**
     * One repository per network, pinned to that network's node. Every request a token makes is served on
     * the network of the account the token is bound to, never the app-wide one (pilot stage 3, A6 fix C1).
     * The one exception is [servedAccount]: a paired terminal follows the Vault from mainnet to testnet.
     */
    private val networkRepositories = java.util.concurrent.ConcurrentHashMap<NetworkType, WalletRepository>()
    private fun repositoryFor(network: NetworkType): WalletRepository =
        networkRepositories.computeIfAbsent(network) { WalletRepository(app, pinnedNetwork = it) }

    private fun accountByAddress(addr: String): WalletAccount? =
        repository.getAllAccounts().firstOrNull { a -> a.addresses.any { it.bech32m == addr } }

    /**
     * The account an AUTHORISED request is served on. Authorisation itself is always against the bound account.
     * Only the wizard's pairing token can differ from [bound], and only mainnet -> testnet twin (see [effectiveAccount]).
     */
    private fun servedAccount(tokenId: String, bound: WalletAccount): WalletAccount =
        if (tokenId == feedbackStore.pairingTokenId()) effectiveAccount(bound, repository.getAllAccounts(), repository.getCurrentNetwork())
        else bound
    internal val keyStore = AgentKeyStore(secure, repository.getStrongBoxManager())
    private val db = AgentDatabaseFactory.open(app, secure.sqlcipherPassphrase())
    private val ledger = AgentLedger(db)

    val tokenService = AgentTokenService(keyStore, db)
    val pendingStore = PendingStore(db)

    private val gatewayScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )

    private val inFlightRelay = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    val dispatcher = AgentActionDispatcher(
        keyStore = keyStore,
        ledger = ledger,
        tokenService = tokenService,
        pendingStore = pendingStore,
        resolveAccount = { addr ->
            accountByAddress(addr)
        },
        sendCkb = { acct, to, amount ->
            // Source = the token's bound account address (its first address). Hybrid multi-address
            // source selection is a B2 refinement.
            repositoryFor(acct.network).sendCkb(acct, to, amount.toULong(), fromCkbAddress = acct.addresses.firstOrNull())
        },
        sendToken = { acct, assetId, to, amount ->
            val ts = parseTypeScript(assetId)
            if (ts == null) WalletResult.Error("bad asset id: $assetId") else repositoryFor(acct.network).sendToken(acct, ts, to, BigInteger.valueOf(amount))
        },
        daoDeposit = { acct, amount ->
            repositoryFor(acct.network).depositDao(acct, amount.toULong())
        },
        daoWithdraw = { acct, daoRef ->
            val deposit = resolveDeposit(acct, daoRef)
            if (deposit == null) WalletResult.Error("deposit not found: $daoRef") else repositoryFor(acct.network).withdrawDaoPhase1(acct, deposit)
        },
        daoClaim = { acct, daoRef ->
            val deposit = resolveDeposit(acct, daoRef)
            if (deposit == null) WalletResult.Error("deposit not found: $daoRef") else repositoryFor(acct.network).claimDao(acct, deposit)
        },
        messaging = object : MessagingSender {
            override suspend fun send(account: WalletAccount, to: String, amount: Long, action: String?): WalletResult<String> =
                CempMessagingSender(repositoryFor(account.network)).send(account, to, amount, action)
        },
        // A paired terminal's intent runs on the account it is served on, and only to a recipient written for that
        // account's network (refused otherwise, before anything is reserved or signed). Other tokens: unchanged.
        executionAccount = { tokenId, bound, intent ->
            if (tokenId != feedbackStore.pairingTokenId()) bound
            else terminalExecutionAccount(bound, servedAccount(tokenId, bound), intent.op, intent.to)
        }
    )

    private val proxyRouter = TokenNetworkRouter(
        servedAccount = { token ->
            db.agentDao().tokenByString(token)?.takeIf { !it.revoked }
                ?.let { reg -> accountByAddress(reg.account)?.let { servedAccount(reg.tokenId, it) } }
        },
        nodeFor = { network -> repositoryFor(network) },
    )

    // ── AgentDispatchPort ──────────────────────────────────────────────────────

    override suspend fun dispatch(
        token: String,
        intent: Intent,
        sourceIp: String,
        nowUnix: Long
    ): DispatchResult {
        val r = dispatcher.dispatch(token, intent, sourceIp, nowUnix)
        if (r is DispatchResult.Approval) {
            AgentNotifications.ensureChannels(app)
            // r.amount is in shannons (1 CKB = 1e8). Format to CKB — matching the
            // pending-row formatter in AgentViewModel — so the approval prompt
            // doesn't show the raw shannon value (which reads as a huge number).
            val amountCkb = "%.4f".format(r.amount / 100_000_000.0)
            val summary = "${intent.op} $amountCkb ${r.asset} to ${intent.to}"
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(r.pendingId.toInt(), AgentNotifications.approvalNotification(app, r.pendingId, summary))
        }
        return r
    }

    /**
     * Report a completed approval back to the relay.
     *
     * Without this the relay never learns the outcome: [RelayClient] posts
     * `needs_approval` when the intent arrives and then forgets it, so a POS (or any
     * agent) polling `GET /relay/intent/{id}` sees `needs_approval` forever and times
     * out — even though the transaction was signed and broadcast. No-ops for intents
     * that did not originate from the relay (`relay_intent_id` null), e.g. ones served
     * over the on-device HTTP gateway.
     */
    suspend fun reportRelayResult(pendingId: Long, status: String, txHash: String?, error: String?) {
        val row = pendingStore.get(pendingId) ?: return
        val relayIntentId = row.relayIntentId ?: return
        val cfg = RelayPairing.loadConfig(secure) ?: return
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("device_token", cfg.deviceToken)
                .put("intent_id", relayIntentId)
                .put("status", status)
                .put("tx_hash", txHash)
                .put("error", error)
                .toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            try {
                OkHttpClient().newCall(
                    Request.Builder().url(cfg.resultUrl).post(body).build()
                ).execute().use { resp ->
                    if (!resp.isSuccessful) Log.w(TAG, "relay result POST ${resp.code} for $relayIntentId")
                    else Log.i(TAG, "relay result POST ok: $relayIntentId -> $status")
                }
            } catch (e: Exception) {
                Log.e(TAG, "relay result POST failed for $relayIntentId: ${e.message}")
            }
        }
    }

    override suspend fun pendingStatus(id: Long): IntentStatusResponse? {
        val entity = pendingStore.get(id) ?: return null
        return IntentStatusResponse(
            status = entity.status,
            txHash = entity.resultTxHash,
            error = entity.resultError
        )
    }

    override suspend fun accounts(): List<AccountInfo> =
        tokenService.list().map { t ->
            AccountInfo(tokenId = t.tokenId, account = t.account, revoked = t.revoked)
        }

    override suspend fun submitRelayIntent(
        token: String, intent: Intent, sourceIp: String, nowUnix: Long
    ): String {
        val intentId = relayIntentId(token, intent.nonce)
        // Idempotent: if we already track this intent_id, don't re-dispatch.
        if (pendingStore.getByRelayIntentId(intentId) != null) return intentId
        // Concurrent-duplicate guard: only one racing POST for this intent_id launches
        // dispatch; the other returns the same intent_id and the POS polls the single row.
        if (!inFlightRelay.add(intentId)) return intentId

        gatewayScope.launch {
            try {
                val result = try {
                    dispatch(token, intent, sourceIp, nowUnix)
                } catch (e: Throwable) {
                    pendingStore.putTerminalByRelayIntent(
                        intentId, intent, sourceIp, nowUnix,
                        com.wyltek.wallet.agent.db.PENDING_FAILED, null, e.message ?: "dispatch error"
                    )
                    return@launch
                }
                when (result) {
                    is DispatchResult.Sent -> pendingStore.putTerminalByRelayIntent(
                        intentId, intent, sourceIp, nowUnix,
                        com.wyltek.wallet.agent.db.PENDING_SENT, result.txHash, null
                    )
                    is DispatchResult.Denied -> pendingStore.putTerminalByRelayIntent(
                        intentId, intent, sourceIp, nowUnix,
                        com.wyltek.wallet.agent.db.PENDING_DENIED, null, result.reason
                    )
                    is DispatchResult.Failed -> pendingStore.putTerminalByRelayIntent(
                        intentId, intent, sourceIp, nowUnix,
                        com.wyltek.wallet.agent.db.PENDING_FAILED, null, result.message
                    )
                    is DispatchResult.Approval ->
                        // The approval row already exists (dispatch created it); make it findable by
                        // intent_id so the merchant's later Approve updates the row the POS polls.
                        pendingStore.linkRelayIntent(result.pendingId, intentId)
                }
            } finally {
                inFlightRelay.remove(intentId)
            }
        }
        return intentId
    }

    override suspend fun relayIntentStatus(intentId: String): IntentStatusResponse? {
        val row = pendingStore.getByRelayIntentId(intentId) ?: return null
        return IntentStatusResponse(
            status = row.status, txHash = row.resultTxHash, error = row.resultError
        )
    }

    /**
     * Token-gated, method-whitelisted verbatim proxy of a CKB read RPC to the phone's own
     * active node — lets a Tier-1 POS confirm sales / read balance through the phone instead
     * of standing up its own indexer. Reads only; the token check here is a PRESENCE check
     * (registered + not revoked), not a full biscuit spend-authorization — nothing is spent.
     */
    override suspend fun proxyChainRead(token: String, method: String, rawBody: String): ChainProxyResult =
        proxyChainRead(token, method, rawBody, null)

    override suspend fun proxyChainRead(token: String, method: String, rawBody: String, terminalNetwork: String?): ChainProxyResult {
        val entry = db.agentDao().tokenByString(token)
        if (entry == null || entry.revoked) return ChainProxyResult.BadToken
        if (method != "get_cells_capacity" && method != "get_transactions") return ChainProxyResult.BadMethod
        val bound = accountByAddress(entry.account) ?: return ChainProxyResult.BadToken
        // Decided ONCE: the network that is checked against the terminal's claim is the network that is read.
        val servedNetwork = servedAccount(entry.tokenId, bound).network
        if (!chainReadNetworkOk(terminalNetwork, bound.network, servedNetwork)) return ChainProxyResult.WrongNetwork
        val nodeUrl = repositoryFor(servedNetwork).activeNodeUrl() ?: return ChainProxyResult.Upstream("no active node")
        return withContext(Dispatchers.IO) {
            try {
                OkHttpClient().newCall(
                    Request.Builder().url(nodeUrl)
                        .post(rawBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                ).execute().use { resp ->
                    if (!resp.isSuccessful) ChainProxyResult.Upstream("node HTTP ${resp.code}")
                    else ChainProxyResult.Ok(resp.body?.string() ?: "")
                }
            } catch (e: Exception) { ChainProxyResult.Upstream(e.message ?: "node error") }
        }
    }

    // ---- Prepaid cards (D3) ----
    /** Single instance: PrepaidKeys.kDebit() is unsynchronised, so every caller goes through this one. */
    private val prepaidKeys by lazy { PrepaidKeys(load = { secure.loadBlob(it) }, store = { k, v -> secure.storeBlob(k, v) }) }
    @Volatile var prepaidUnavailableReason: String? = null; private set
    /** Shown once on the Cards page (dismissable): K_debit was generated, so every terminal needs re-provisioning (I6). */
    @Volatile var prepaidWarning: String? = null; private set
    fun dismissPrepaidWarning() { prepaidWarning = null }

    /** The one place the TLS keystore is loaded for the app: raises the notice on regeneration.
     *
     *  Known limitation: if this regenerates while the service is already running (a healthy key
     *  crossing the under-a-year line mid-run, loaded by the ViewModel), the server stays bound to
     *  the old key until it next rebinds (Wi-Fi change or service restart), so the pin shown under
     *  the QR can briefly differ from the key served. The service's rebind is private to
     *  AgentGatewayService and re-sending ACTION_START would duplicate relay/network state. */
    fun loadTls(): AgentTls.Loaded = AgentTls.load(app).also {
        if (it.regenerated) {
            Log.w(TAG, "TLS keystore regenerated (weak or expiring): every terminal must re-provision")
            notices.noteTlsRegenerated()
        }
    }

    /** TLS-key regeneration notice (persisted via a marker file so it survives process death). */
    val notices = AgentGatewayNotices(
        markerExists = { AgentTls.regenMarker(app).exists() },
        clearMarker = { AgentTls.regenMarker(app).delete() },
    )
    @Volatile private var prepaidHolder: PrepaidService? = null
    /** Built on demand; a null/failed build is never cached, so adding a testnet account later works without restart. */
    val prepaid: PrepaidService?
        get() = prepaidHolder ?: synchronized(this) {
            prepaidHolder ?: buildPrepaid()?.also { core ->
                // Hooks are installed before the service is published, so no caller can see it without them.
                voucherHolder = wireVoucherService(core, voucherStore())
                prepaidHolder = core
            }
        }

    private fun buildPrepaid(): PrepaidService? = try {
        val accounts = repository.getAllAccounts()
        val seeds = com.wyltek.wallet.core.keystore.SeedVault(app)
        val stored = secure.loadBlob(PrepaidGatewayMapping.KEY_FUNDING_ACCOUNT)?.let { String(it, Charsets.UTF_8) }
        val candidates = accounts.map { PrepaidGatewayMapping.Candidate(it.id, it.network == NetworkType.TESTNET, it.addresses.firstOrNull()?.lockScript?.codeHash) }
        when (val choice = PrepaidGatewayMapping.chooseFundingAccount(stored, candidates) { id -> seeds.loadSeed(id) != null }) {
            is PrepaidGatewayMapping.FundingChoice.Unavailable -> { prepaidUnavailableReason = choice.reason; null }
            is PrepaidGatewayMapping.FundingChoice.Use -> {
                val account = accounts.first { it.id == choice.accountId }
                val address = account.addresses.firstOrNull()
                val seed = seeds.loadSeed(account.id)
                when {
                    account.network != NetworkType.TESTNET || address == null ||
                        !address.lockScript.codeHash.equals(PrepaidGatewayMapping.SECP256K1_BLAKE160_CODE_HASH, ignoreCase = true) -> {
                        prepaidUnavailableReason = "The prepaid funding account is not a testnet secp256k1 account"; null
                    }
                    seed == null -> { prepaidUnavailableReason = "Seed for the prepaid account is not available"; null }
                    else -> {
                        if (choice.persist) secure.storeBlob(PrepaidGatewayMapping.KEY_FUNDING_ACCOUNT, account.id.toByteArray(Charsets.UTF_8))
                        val store = RoomPrepaidStore(db)
                        noteKDebitGeneration(store)
                        val chainPort = RpcChainPort(repository.getChainManager()).also { it.cachedLock = address.lockScript }
                        PrepaidService(store, chainPort, SecpSigner(seed, address, account.network), NativeProtocol(), prepaidKeys, background = gatewayScope)
                            .also { prepaidUnavailableReason = null }
                    }
                }
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "prepaid init failed", e)
        prepaidUnavailableReason = "Prepaid service could not start"; null
    }

    /** I6: K_debit (re)generation is never silent. Generated here, before anything else can read it. */
    private fun noteKDebitGeneration(store: PrepaidStore) {
        if (!prepaidKeys.ensureKDebit()) return
        prepaidWarning = PrepaidGatewayMapping.WARNING_KEY_GENERATED
        val event = PrepaidGatewayMapping.keyGeneratedEvent(System.currentTimeMillis(), java.util.UUID.randomUUID().toString())
        gatewayScope.launch {
            try { store.event(event) } catch (e: Exception) { Log.w(TAG, "could not log K_debit generation", e) }
        }
    }

    fun prepaidStore(): PrepaidStore = RoomPrepaidStore(db)

    fun voucherStore(): VoucherStore = RoomVoucherStore(db)
    @Volatile private var voucherHolder: VoucherService? = null
    /** Created together with the prepaid service (see [prepaid]), which installs it as the settle hooks. */
    val vouchers: VoucherService?
        get() { prepaid; return voucherHolder }
    val staffKeys: StaffKeyService?
        get() = prepaid?.let { StaffKeyService(prepaidStore(), voucherStore(), NativeProtocol(), { it.kHex }) }

    suspend fun prepaidLiveCell(outpoint: String): com.wyltek.wallet.core.model.Utxo? =
        prepaid?.let { svc -> RpcChainPort(repository.getChainManager()).also { it.cachedLock = svc.lock } }?.cellAt(outpoint)

    fun prepaidBundleFields(): Pair<String, String>? = prepaid?.let { prepaidKeys.kDebitHex() to it.merchantIdHex }

    private suspend fun prepaidAuth(token: String, sourceIp: String, nowUnix: Long): Boolean {
        val reg = db.agentDao().tokenByString(token) ?: return false
        if (reg.revoked) return false
        return try { authorizeOp(token, keyStore.rootPublicHex(), "prepaid_settle", reg.account, sourceIp, nowUnix); true } catch (e: Exception) { false }
    }

    override suspend fun prepaidJournal(token: String, entriesHex: String, sourceIp: String, nowUnix: Long): PrepaidJournalResult {
        if (!prepaidAuth(token, sourceIp, nowUnix)) return PrepaidJournalResult.BadToken
        val svc = prepaid ?: return PrepaidJournalResult.BadRequest(prepaidUnavailableReason ?: "prepaid unavailable")
        val tokenId = try { tokenIdOf(token, keyStore.rootPublicHex()).take(8) } catch (e: Exception) { "?" }
        val r = svc.settle(entriesHex, "terminal token $tokenId") ?: return PrepaidJournalResult.BadRequest("entries must be hex and a multiple of 96 bytes")
        return PrepaidJournalResult.Ok(r.verdicts.mapIndexed { i, v -> JournalVerdictDto(i, v, r.txHashAt(i)) })
    }

    override suspend fun prepaidCards(token: String, sourceIp: String, nowUnix: Long): PrepaidCardsResult {
        if (!prepaidAuth(token, sourceIp, nowUnix)) return PrepaidCardsResult.BadToken
        return PrepaidCardsResult.Ok(db.prepaidDao().allCards().mapNotNull(PrepaidGatewayMapping::cardDtoOf).take(64))
    }

    override suspend fun prepaidStaff(token: String, sourceIp: String, nowUnix: Long): PrepaidStaffResult {
        if (!prepaidAuth(token, sourceIp, nowUnix)) return PrepaidStaffResult.BadToken
        return PrepaidStaffResult.Ok(PrepaidGatewayMapping.staffDtosOf(voucherStore().activeStaffKeys()))
    }

    // ── Merchant onboarding (terminal-facing) ───────────────────────────────────

    private val feedbackStore by lazy { com.wyltek.wallet.feedback.FeedbackStore(com.wyltek.wallet.feedback.SecureKeyValueBlobs(app)) }
    private val feedbackClient by lazy { com.wyltek.wallet.feedback.FeedbackClient(com.wyltek.wallet.feedback.OkHttpFeedbackTransport()) }

    private val _terminalHellos = kotlinx.coroutines.flow.MutableSharedFlow<com.wyltek.wallet.feedback.TerminalLink>(replay = 1)
    /** Every accepted terminal hello; replay = 1 so a wizard subscribing just after the hello still sees it. */
    val terminalHellos: kotlinx.coroutines.flow.SharedFlow<com.wyltek.wallet.feedback.TerminalLink> = _terminalHellos

    /**
     * Only the wizard's pairing token (id saved at minting); no scope check (that key is SEND_CKB only).
     * Returns the token's registry row when it is allowed, otherwise null.
     */
    private suspend fun terminalAuth(token: String): com.wyltek.wallet.agent.db.TokenRegistryEntity? {
        val reg = db.agentDao().tokenByString(token)
        val allowed = terminalTokenAllowed(reg != null, reg?.revoked ?: false, reg?.tokenId, feedbackStore.pairingTokenId())
        return reg?.takeIf { allowed }
    }

    override suspend fun merchantProfile(token: String, sourceIp: String, nowUnix: Long): MerchantProfileResult {
        val reg = terminalAuth(token) ?: return MerchantProfileResult.BadToken
        // Only the profile of the wallet this token is bound to (final review item 4).
        return merchantProfileReply(feedbackStore.profile(), firstAddressOfBoundAccount(reg.account, repository.getAllAccounts()))
    }

    override suspend fun terminalNetwork(token: String, sourceIp: String, nowUnix: Long): TerminalNetworkResult {
        val reg = terminalAuth(token) ?: return TerminalNetworkResult.BadToken
        val served = effectiveAccountFor(reg.account, repository.getAllAccounts(), repository.getCurrentNetwork())
            ?: return TerminalNetworkResult.BadToken
        // Only the paired terminal's token passes terminalAuth, so this is its check-in and no one else's.
        com.wyltek.wallet.terminal.TerminalContact.heard(nowUnix, sourceIp, reg.tokenId)
        return TerminalNetworkResult.Ok(served.network)
    }

    /** The merchant logo published to the terminal: the app's single instance, also used by the logo screen. */
    val logoStore: com.wyltek.wallet.logo.LogoStore get() = (app as com.wyltek.wallet.WyltekWalletApp).logoStore

    override suspend fun terminalLogoAnnounce(token: String, terminalLogo: String?, nowUnix: Long): String? =
        terminalLogoAnnounceReply(
            terminalAuth(token)?.tokenId,
            { id -> logoStore.terminalReported(terminalLogo, id, nowUnix) },
            { logoStore.announced() }
        )

    override suspend fun terminalLogo(token: String): TerminalLogoResult {
        val reg = terminalAuth(token)
        // Like /network: the token's bound account must still be on this phone.
        val accountHere = reg != null &&
            effectiveAccountFor(reg.account, repository.getAllAccounts(), repository.getCurrentNetwork()) != null
        return terminalLogoReply(reg?.tokenId, accountHere) { logoStore.publishedBlob() }
    }

    private val ownerPinStore: com.wyltek.wallet.ownerpin.OwnerPinStore get() = (app as com.wyltek.wallet.WyltekWalletApp).ownerPinStore

    /**
     * Checks only that [token] is a live terminal token, NOT that its bound account is still on this phone. So it must
     * only be called after terminalNetwork or merchantProfile returned Ok for the same request: that is where the
     * bound-account check happens.
     */
    override suspend fun terminalOwnerPinAnnounce(token: String, terminalPin: String?, nowUnix: Long, report: Boolean): String? =
        terminalPinAnnounceReply(
            terminalAuth(token)?.tokenId,
            { id -> if (report) ownerPinStore.terminalReported(terminalPin, id, nowUnix) },
            { ownerPinStore.announced() }
        )

    override suspend fun terminalOwnerPin(token: String): TerminalPinResult {
        val reg = terminalAuth(token)
        // Like /logo: the token's bound account must still be on this phone.
        val accountHere = reg != null &&
            effectiveAccountFor(reg.account, repository.getAllAccounts(), repository.getCurrentNetwork()) != null
        return terminalPinReply(reg?.tokenId, accountHere) { ownerPinStore.record() }
    }

    /** The address the terminal pairing token is bound to; null when no terminal is paired (or its key is revoked). */
    suspend fun pairedTerminalAccount(): String? {
        val id = feedbackStore.pairingTokenId() ?: return null
        return tokenService.list().firstOrNull { it.tokenId == id && !it.revoked }?.account
    }

    private val twinMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * Before the owner's switch to testnet: makes the testnet twin of the account the terminal is paired to,
     * when it is a mainnet account and has none yet. True = one was created now. Never throws; false on any
     * failure (the terminal then simply stays on mainnet, and the note says so).
     */
    suspend fun ensureTerminalTestnetTwin(): Boolean = twinMutex.withLock {
        try {
            val accounts = repository.getAllAccounts()
            val bound = pairedTerminalAccount()?.let { com.wyltek.wallet.agent.server.boundAccountOf(it, accounts) }
            if (bound == null || bound.network != com.wyltek.wallet.core.model.NetworkType.MAINNET) false
            else if (com.wyltek.wallet.agent.server.testnetSiblingOf(bound, accounts) != null) false
            else repository.createTestnetTwin(bound) is WalletResult.Success
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { false }
    }

    /** The note to show after the owner switches the app-wide network (see [networkSwitchNote]). */
    suspend fun networkSwitchNoteFor(newNetwork: NetworkType): String? =
        networkSwitchNote(pairedTerminalAccount(), repository.getAllAccounts(), newNetwork)

    override suspend fun terminalHello(token: String, hello: TerminalHello, sourceIp: String, nowUnix: Long): TerminalHelloResult {
        if (terminalAuth(token) == null) return TerminalHelloResult.BadToken
        if (!helloValid(hello)) return TerminalHelloResult.BadRequest
        val link = com.wyltek.wallet.feedback.TerminalLink(
            hello.label, hello.feedback_token, hello.fw, terminalIdToKeep(feedbackStore.link(), hello.feedback_token)
        )
        feedbackStore.saveLink(link)
        _terminalHellos.tryEmit(link)
        val profile = feedbackStore.profile()
        if (link.feedbackToken.isNotEmpty() && profile != null && com.wyltek.wallet.feedback.profileValid(profile)) {
            gatewayScope.launch {
                // Best effort: stage 2's view model retries. Never log the token or the exception text.
                try { feedbackClient.putProfile(link.feedbackToken, profile) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { }
            }
        }
        return TerminalHelloResult.Ok
    }

    // ── Private helpers ────────────────────────────────────────────────────────

    /**
     * Parse an asset ID of the form "codeHash:hashType:args" into a LockScript.
     * Returns null if the format is invalid.
     */
    private fun parseTypeScript(assetId: String): LockScript? {
        val parts = assetId.split(":")
        if (parts.size != 3) return null
        return LockScript(codeHash = parts[0], hashType = parts[1], args = parts[2])
    }

    /**
     * Resolve a "txHash:index" dao_ref to a DaoDeposit by scanning the account's live deposits.
     * Returns null if the ref is malformed or not found on chain.
     */
    private suspend fun resolveDeposit(acct: WalletAccount, daoRef: String): DaoDeposit? {
        val lock = acct.addresses.firstOrNull()?.lockScript ?: return null
        val scan = repositoryFor(acct.network).scanDaoDeposits(lock, acct.network)
        val list = (scan as? WalletResult.Success)?.data ?: return null
        return list.firstOrNull { matchesOutpoint(it, daoRef) }
    }

    /**
     * Match a DaoDeposit against a "txHash:index" reference string.
     * DaoDeposit.outPoint has txHash: String and index: UInt.
     */
    private fun matchesOutpoint(deposit: DaoDeposit, daoRef: String): Boolean {
        val parts = daoRef.split(":")
        if (parts.size != 2) return false
        val idx = parts[1].toUIntOrNull() ?: return false
        return deposit.outPoint.txHash == parts[0] && deposit.outPoint.index == idx
    }

    companion object {
        private const val TAG = "AgentGateway"
    }
}
