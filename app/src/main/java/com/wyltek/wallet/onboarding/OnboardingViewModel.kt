package com.wyltek.wallet.onboarding

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.wyltek.wallet.WyltekWalletApp
import com.wyltek.wallet.agent.MintedToken
import com.wyltek.wallet.agent.provisioning.WifiCreds
import com.wyltek.wallet.agent.provisioning.buildProvisioningBundle
import com.wyltek.wallet.agent.provisioning.buildWifiBundle
import com.wyltek.wallet.agent.provisioning.wifiValid
import com.wyltek.wallet.agent.relay.RelayPairing
import com.wyltek.wallet.agent.server.AgentTls
import com.wyltek.wallet.agent.service.AgentGatewayService
import com.wyltek.wallet.core.chain.NetworkConfig
import com.wyltek.wallet.core.model.NetworkType
import com.wyltek.wallet.core.model.WalletAccount
import com.wyltek.wallet.core.native.TokenSpec
import com.wyltek.wallet.feedback.FeedbackStore
import com.wyltek.wallet.feedback.MerchantProfile
import com.wyltek.wallet.feedback.TerminalLink
import com.wyltek.wallet.feedback.WizardTokenRef
import com.wyltek.wallet.feedback.profileValid
import com.wyltek.wallet.ownerpin.OPIN_CHANGE_IN_SETTINGS
import com.wyltek.wallet.ownerpin.OPIN_NEEDS_UNLOCK
import com.wyltek.wallet.ownerpin.OPIN_SAVED_FOR_TERMINAL
import com.wyltek.wallet.ownerpin.OPIN_SAVE_FAILED
import com.wyltek.wallet.ownerpin.OwnerPinStore
import com.wyltek.wallet.ownerpin.PinPresence
import com.wyltek.wallet.ownerpin.PinReveal
import com.wyltek.wallet.ownerpin.ownerPinProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Everything the wizard needs from outside the JVM: the phone's gateway, chain and token minting. */
interface OnboardingPorts {
    /** True when the phone's gateway service is running, starting it first if it is not. */
    suspend fun ensureGatewayRunning(): Boolean
    suspend fun deviceId(): String
    /** SHA-256 of this phone's TLS public key, 64 lowercase hex. */
    suspend fun tlsPinHex(): String
    suspend fun mint(spec: TokenSpec): MintedToken
    /** Revokes a registered pairing key (the same registry revoke the Agent screen uses). May throw. */
    suspend fun revoke(tokenId: String)
    /** The CKB main-network tip, or null when it cannot be read from a main-network node. */
    suspend fun mainnetTip(): Long?
    /** Accepted terminal hellos (replay = 1). */
    val hellos: SharedFlow<TerminalLink>
}

/** The persisted "Just the wallet" choice and the "setup in progress" mark. Neither is a secret. */
interface WizardFlags {
    fun dismissed(): Boolean
    fun setDismissed()
    /** True from the wizard creating the shop wallet until a terminal says hello or "Just the wallet" is chosen. */
    fun setupInProgress(): Boolean
    fun setSetupInProgress(on: Boolean)
}

enum class WizardEntry { AUTO, SETTINGS }

const val FIELD_NAME: String = "name"
const val FIELD_BUSINESS_NAME: String = "business_name"
const val FIELD_LOCATION: String = "location"

data class DetailsForm(val name: String = "", val businessName: String = "", val location: String = "")

/** The pairing codes. They carry the pairing key and the Wi-Fi password: never printed, held in memory only. */
class PairingQr(val combined: String, val wifiOnly: String, val pairingOnly: String) {
    override fun toString(): String = "PairingQr(<redacted>)"
}

/** Secret-bearing members ([wifi], [qr]) redact themselves, so the default toString is safe. */
data class OnboardingUiState(
    val started: Boolean = false,
    val step: WizardStep = WizardStep.WELCOME,
    val entry: WizardEntry = WizardEntry.AUTO,
    /** Why the active account cannot be used, shown on the create step. */
    val accountNote: String? = null,
    /** The eligible account's first address; null until there is one. */
    val address: String? = null,
    val details: DetailsForm = DetailsForm(),
    val detailsErrors: Map<String, String> = emptyMap(),
    val wifi: WifiCreds = WifiCreds("", ""),
    val wifiError: String? = null,
    /** The Vault already holds a terminal PIN (the digits themselves are never in this state). */
    val ownerPinExists: Boolean = false,
    val ownerPinError: String? = null,
    /** A PIN (or a value that cannot be read) is stored: replacing it needs the phone's unlock first. */
    val ownerPinLocked: Boolean = false,
    /**
     * A terminal is already paired and a whole PIN is held: the step offers only "Keep it" (cross-repo review I2). Showing a
     * new code retires the terminal's key, so a PIN changed here would never reach it while it still asks for the old one.
     */
    val ownerPinChangeInSettings: Boolean = false,
    val qr: PairingQr? = null,
    /** False when the combined code is too long for the terminal's scanner ([combinedCodeOffered]): split mode only. */
    val combinedOffered: Boolean = true,
    val splitQr: Boolean = false,
    /** In split mode: 0 = the Wi-Fi code, 1 = the pairing code. */
    val splitPage: Int = 0,
    val busy: Boolean = false,
    /** A verified phrase is being turned into a wallet. */
    val creating: Boolean = false,
    /** Creation has taken longer than [CREATION_STALL_MS]: show an error and allow Back (a late wallet is still accepted). */
    val creationStalled: Boolean = false,
    /** Shown on Details when the chosen wallet's address differs from the address the terminal was given before. */
    val addressChangeNote: String? = null,
    val error: String? = null,
    val terminalLabel: String? = null,
    val terminalFw: String? = null,
    /** Shown on Done when this run only set the PIN of an already paired terminal. */
    val doneNote: String? = null,
    /** A terminal was paired before this run: the Wi-Fi step warns that a new code cuts it off ([PAIR_AGAIN_WARNING]). */
    val alreadyPaired: Boolean = false,
)

private const val MAX_PROFILE_FIELD: Int = 64

private fun describeChar(cp: Int): String = when {
    cp == '"'.code -> "a double quote (\")"
    cp == '\\'.code -> "a backslash (\\)"
    cp < 0x20 || cp == 0x7f -> "a control character such as a tab or line break"
    else -> "\"" + String(Character.toChars(cp)) + "\""
}

/**
 * Plain message for a profile text field that [profileValid] would refuse, naming the first unsupported
 * character; null when the field is fine. Same rule: trimmed, 1..64 printable ASCII without `"` or `\`.
 */
fun profileFieldProblem(label: String, value: String): String? {
    val t = value.trim()
    if (t.isEmpty()) return "$label is required."
    var i = 0
    while (i < t.length) {
        val cp = t.codePointAt(i)
        if (cp !in 0x20..0x7e || cp == '"'.code || cp == '\\'.code) {
            return "$label cannot contain ${describeChar(cp)}. The terminal can only show plain English letters, numbers and punctuation."
        }
        i += Character.charCount(cp)
    }
    if (t.length > MAX_PROFILE_FIELD) return "$label must be $MAX_PROFILE_FIELD characters or fewer."
    return null
}

/** Plain message for Wi-Fi details that [wifiValid] would refuse; null when they are fine. Never quotes the password. */
fun wifiProblem(w: WifiCreds): String? {
    if (w.ssid.contains('\u0000') || w.password.contains('\u0000')) {
        return "The network name or password contains an unsupported character."
    }
    val ssidBytes = w.ssid.toByteArray(Charsets.UTF_8).size
    val passBytes = w.password.toByteArray(Charsets.UTF_8).size
    return when {
        ssidBytes == 0 -> "Enter the Wi-Fi network name."
        ssidBytes > 32 -> "The network name is too long (32 bytes at most)."
        passBytes in 1..7 -> "The password must be at least 8 characters. Leave it empty for an open network."
        passBytes > 63 -> "The password is too long (63 characters at most)."
        !wifiValid(w) -> "These Wi-Fi details are not valid."
        else -> null
    }
}

/**
 * [tip] only when the node it came from was the main-network node both before and after the read;
 * a testnet height would make the terminal skip the shop's real payments.
 */
fun mainnetTipFrom(activeNodeBefore: String?, activeNodeAfter: String?, tip: Long?): Long? {
    val mainnet = NetworkConfig.forNetwork(NetworkType.MAINNET).rpcName
    return tip?.takeIf { activeNodeBefore == mainnet && activeNodeAfter == mainnet && it >= 0 }
}

/** Blocks subtracted from the tip so a payment made just before the height was read is still scanned. */
const val START_BLOCK_MARGIN: Long = 100L

/** How long a wallet creation may run before the wizard offers a way back. */
const val CREATION_STALL_MS: Long = 30_000L

const val ADDRESS_CHANGE_NOTE: String = "This will change the address your terminal receives payments to."

/** start_block for a guarded mainnet [tip]: [START_BLOCK_MARGIN] blocks earlier, never below 0; null without a tip. */
fun startBlockFromTip(tip: Long?): Long? = tip?.takeIf { it >= 0 }?.let { (it - START_BLOCK_MARGIN).coerceAtLeast(0L) }

/**
 * The shop wallet: the eligible account the saved profile points at (the live terminal's receiving address);
 * otherwise the active account if it is eligible; otherwise none, and the wizard creates one.
 */
fun chooseMerchantAccount(accounts: List<WalletAccount>, active: WalletAccount?, savedAddress: String?): WalletAccount? =
    savedAddress?.let { saved -> accounts.firstOrNull { merchantEligible(it) && it.addresses.first().bech32m == saved } }
        ?: active?.takeIf(::merchantEligible)

private fun addressChangeNote(savedAddress: String?, chosenAddress: String?): String? =
    if (savedAddress != null && chosenAddress != null && savedAddress != chosenAddress) ADDRESS_CHANGE_NOTE else null

/**
 * The longest combined code the wizard shows. The terminal's scan buffer holds 1023 characters and truncates the rest
 * silently, so this leaves a margin below it.
 */
const val MAX_COMBINED_QR_CHARS: Int = 1000

/** True when [combined] fits the terminal's scanner; otherwise the Pair step shows only the two split codes. */
fun combinedCodeOffered(combined: String): Boolean = combined.length <= MAX_COMBINED_QR_CHARS

/** "ckb1qzda0cr" -> "ckb1 qzda 0cr": easier to compare by eye with the terminal's screen. */
fun groupsOfFour(s: String): String = s.chunked(4).joinToString(" ")

private fun detailsProblems(d: DetailsForm, includeEmpty: Boolean): Map<String, String> = buildMap {
    fun check(key: String, label: String, value: String) {
        if (!includeEmpty && value.isBlank()) return
        profileFieldProblem(label, value)?.let { put(key, it) }
    }
    check(FIELD_NAME, "Your name", d.name)
    check(FIELD_BUSINESS_NAME, "Business name", d.businessName)
    check(FIELD_LOCATION, "Location", d.location)
}

/**
 * The setup wizard from wallet creation to a paired terminal. All decisions live here; the screens only
 * render [state] and forward events. The pairing key and the Wi-Fi password are held in this object's
 * memory only and are dropped when the terminal says hello, on [finish] and when the view model is cleared.
 */
class OnboardingViewModel(
    private val store: FeedbackStore,
    private val ports: OnboardingPorts,
    private val flags: WizardFlags,
    private val ownerPin: OwnerPinStore,
    scope: CoroutineScope? = null,
    /** Where minting and the encrypted store run, off the main thread. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Wall-clock seconds; the pairing key's expiry is taken from it, which makes each run's key id unique. */
    private val nowUnixSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    /** Diagnostics for a failed key retirement; never given the key, only its id. */
    private val log: (String) -> Unit = {},
) : ViewModel() {
    private val runScope: CoroutineScope by lazy { scope ?: viewModelScope }

    private val _state = MutableStateFlow(OnboardingUiState())
    val state: StateFlow<OnboardingUiState> = _state.asStateFlow()

    private var startedOnce = false
    private var resumeTarget: WizardStep = WizardStep.CREATE_WALLET
    private var eligible: WalletAccount? = null
    /** True only when [eligible] was created by this run; only then does the bundle carry start_block. */
    private var createdInRun = false
    private var awaitingCreation = false
    private var accountsBeforeCreation: Set<String> = emptySet()
    private var startBlock: Long? = null
    /** The guarded tip read when the wallet was created, with the margin applied (I2). */
    private var creationStartBlock: Deferred<Long?>? = null
    private var stallJob: Job? = null

    private var minted: MintedToken? = null
    /** True once the terminal for this run said hello: from then on the run's key belongs to that terminal. */
    private var helloSeen = false
    /** Retiring keys must outlive the view model's own scope, which is cancelled when it is cleared. */
    /**
     * Guards [left], [minted], [pairingIdReplaced] and [priorPairingId] so that leaving and a mint completing see one
     * consistent state: exactly one of them revokes a key (clearSecrets sees [minted], or the mint sees [left]).
     */
    private val stateLock = Any()
    /** Set when the wizard is left before the hello; a mint still in flight then revokes its own key. */
    private var left = false
    /** The saved pairing id before this run replaced it (null = there was none), and whether this run saved one. */
    private var priorPairingId: String? = null
    private var pairingIdReplaced = false
    /** Back left the code screen and the code has not been shown again; guarded by [stateLock]. */
    private var backedOut = false
    private val retireLock = Mutex()
    private val retireScope = CoroutineScope(SupervisorJob() + io)
    private var helloBaselineTaken = false
    /** The hello already in the replay cache when Pair was first reached; compared by identity, never by value. */
    private var helloBaseline: TerminalLink? = null
    private var pairJob: Job? = null
    private var helloJob: Job? = null
    /**
     * Set only by a passed unlock on the PIN step (the Terminal PIN screen's rule): without it a stored PIN, or a
     * stored value that cannot be read, is never replaced. Dropped after a save and whenever the step is left.
     */
    private var ownerPinGrant = false
    /** The wizard resumed on the PIN step for a shop already linked to a terminal: saving the PIN finishes it. */
    private var ownerPinOnlyRun = false
    /**
     * A terminal was paired before this run (a saved link or pairing key id), read once at [start]: this run's own code
     * does not count, since no terminal holds its key until the hello, which ends the run.
     */
    private var terminalPaired = false

    /** Called once per wizard; later calls are ignored. */
    fun start(entry: WizardEntry, activeAccount: WalletAccount?, accounts: List<WalletAccount>, merchantPhrasePending: Boolean) {
        if (startedOnce) return
        startedOnce = true
        val saved = store.profile()
        terminalPaired = store.link() != null || store.pairingTokenId() != null
        eligible = chooseMerchantAccount(accounts, activeAccount, saved?.ckb_address)
        val address = eligible?.addresses?.first()?.bech32m
        val step = resumeStep(
            WizardInputs(
                hasEligibleAccount = eligible != null,
                hasOtherAccounts = accounts.isNotEmpty(),
                pendingMnemonic = merchantPhrasePending,
                // Details saved for another wallet would send the terminal the wrong receiving address.
                profile = saved?.takeIf { it.ckb_address == address },
                paired = store.link() != null,
                hasOwnerPin = ownerPinHeld(),
            )
        )
        // A finished setup reopens at Wi-Fi, so details and Wi-Fi can be changed and a fresh code produced.
        resumeTarget = if (step == WizardStep.DONE) WizardStep.WIFI else step
        // resumeStep reaches the PIN step only for a paired shop: there is no Wi-Fi to send, only the PIN to set.
        ownerPinOnlyRun = step == WizardStep.OWNER_PIN
        val note = if (eligible == null && activeAccount != null) {
            "\"${activeAccount.name}\" can't be paired with a terminal: the terminal needs a classic account on " +
                "the CKB main network. Create a shop wallet for it below; your other wallets stay as they are."
        } else null
        _state.value = OnboardingUiState(
            started = true,
            step = if (entry == WizardEntry.AUTO) WizardStep.WELCOME else resumeTarget,
            ownerPinExists = ownerPinHeld(),
            ownerPinLocked = ownerPinStored(),
            ownerPinChangeInSettings = ownerPinChangeInSettings(),
            entry = entry,
            alreadyPaired = terminalPaired,
            accountNote = note,
            address = address,
            addressChangeNote = addressChangeNote(saved?.ckb_address, address),
            details = saved?.let { DetailsForm(it.name, it.business_name, it.location) } ?: DetailsForm(),
        )
    }

    fun beginSetup() = setStep(WizardStep.WELCOME, resumeTarget)

    /** "Just the wallet": remember the choice so the wizard never starts on its own again. */
    fun justTheWallet() {
        flags.setDismissed()
        flags.setSetupInProgress(false)
        clearSecrets()
    }

    fun showVerify() = setStep(WizardStep.CREATE_WALLET, WizardStep.VERIFY_PHRASE)

    /** The phrase was re-entered correctly; the wallet is being created from it. */
    fun phraseVerified(existingAccountIds: Set<String>) {
        if (_state.value.step != WizardStep.VERIFY_PHRASE) return
        awaitingCreation = true
        accountsBeforeCreation = existingAccountIds
        _state.update { it.copy(creating = true, creationStalled = false, error = null) }
        stallJob?.cancel()
        stallJob = runScope.launch {
            delay(CREATION_STALL_MS)
            if (awaitingCreation) {
                _state.update {
                    it.copy(creationStalled = true,
                        error = "Creating the wallet is taking longer than expected. You can go back and try again.")
                }
            }
        }
    }

    /** The wallet refused to start creating (its pending phrase was gone): nothing is being created. */
    fun creationNotStarted() {
        if (!awaitingCreation) return
        awaitingCreation = false
        stallJob?.cancel()
        _state.update {
            it.copy(step = WizardStep.CREATE_WALLET, creating = false, creationStalled = false,
                error = "The wallet could not be created. Tap Create Wallet to start again.")
        }
    }

    /** Fed from the wallet's state; resolves a creation started by [phraseVerified]. */
    fun onWalletState(accounts: List<WalletAccount>, creating: Boolean, error: String?) {
        if (!awaitingCreation) return
        val fresh = accounts.firstOrNull { it.id !in accountsBeforeCreation }
        if (fresh != null) {
            awaitingCreation = false
            stallJob?.cancel()
            if (!merchantEligible(fresh)) {
                _state.update {
                    it.copy(step = WizardStep.CREATE_WALLET, creating = false,
                        error = "The new wallet is not a classic main-network account, so it cannot be paired.")
                }
                return
            }
            eligible = fresh
            createdInRun = true
            // A shop wallet now exists: if the app closes before a terminal pairs, the next launch offers to finish.
            flags.setSetupInProgress(true)
            // Read the height now, not at Pair: a payment made in between must still be scanned (I2).
            creationStartBlock = runScope.async { startBlockFromTip(guarded { ports.mainnetTip() }) }
            val address = fresh.addresses.first().bech32m
            _state.update {
                it.copy(step = WizardStep.DETAILS, creating = false, creationStalled = false, accountNote = null,
                    address = address, addressChangeNote = addressChangeNote(store.profile()?.ckb_address, address), error = null)
            }
            return
        }
        if (!creating && error != null) {
            // The create screen shows the wallet's own error message.
            awaitingCreation = false
            stallJob?.cancel()
            _state.update { it.copy(step = WizardStep.CREATE_WALLET, creating = false, creationStalled = false) }
        }
    }

    fun editDetails(name: String, businessName: String, location: String) {
        val d = DetailsForm(name, businessName, location)
        _state.update { it.copy(details = d, detailsErrors = detailsProblems(d, includeEmpty = false), error = null) }
    }

    fun saveDetails() {
        val s = _state.value
        if (s.step != WizardStep.DETAILS) return
        val address = s.address ?: return
        val problems = detailsProblems(s.details, includeEmpty = true)
        if (problems.isNotEmpty()) {
            _state.update { it.copy(detailsErrors = problems) }
            return
        }
        val p = MerchantProfile(s.details.name.trim(), s.details.businessName.trim(), s.details.location.trim(), address)
        if (!profileValid(p)) {
            _state.update { it.copy(error = "These details cannot be saved. Check each field.") }
            return
        }
        try {
            store.saveProfile(p)
        } catch (e: Exception) {
            _state.update { it.copy(error = "Your shop details could not be saved on this phone. Try again.") }
            return
        }
        _state.update { it.copy(step = WizardStep.WIFI, detailsErrors = emptyMap(), error = null) }
    }

    fun editWifi(ssid: String, password: String) {
        _state.update { it.copy(wifi = WifiCreds(ssid, password), wifiError = null) }
    }

    fun submitWifi() {
        val s = _state.value
        if (s.step != WizardStep.WIFI) return
        val problem = wifiProblem(s.wifi)
        if (problem != null) {
            _state.update { it.copy(wifiError = problem) }
            return
        }
        ownerPinOnlyRun = false // going through Wi-Fi means a new set-up code
        enterOwnerPin()
    }

    /**
     * A whole PIN is held ("Keep it" is offered, a code may be shown). A store that cannot be read counts as no PIN, so
     * no code is shown; replacing it still needs the unlock ([ownerPinStored]).
     */
    private fun ownerPinHeld(): Boolean = try { ownerPin.hasPin() } catch (e: Exception) { false }

    /**
     * True when anything is stored, whole or not, or the store cannot be read: replacing it then needs the unlock.
     * Only a store that reads as empty lets a first PIN through without one. A read failure is logged by class name.
     */
    private fun ownerPinStored(): Boolean = try {
        ownerPin.presence() != PinPresence.Absent
    } catch (e: Exception) {
        log("owner pin not read: ${e.javaClass.simpleName}")
        true
    }

    /**
     * The paired terminal asks for the PIN it holds before it can scan a new code, and showing that code retires its
     * key, so a PIN changed here would strand it: only the Terminal PIN screen changes it (the terminal follows by
     * check-in). A Damaged or absent value is still set here.
     */
    private fun ownerPinChangeInSettings(): Boolean = terminalPaired && ownerPinHeld()

    private fun enterOwnerPin() {
        ownerPinGrant = false
        _state.update {
            it.copy(step = WizardStep.OWNER_PIN, ownerPinExists = ownerPinHeld(), ownerPinLocked = ownerPinStored(),
                ownerPinChangeInSettings = ownerPinChangeInSettings(), ownerPinError = null, error = null)
        }
    }

    /** "Keep it": the Vault's existing PIN stays and the wizard goes on to the set-up code. Changes nothing, so no unlock. */
    fun keepOwnerPin() {
        if (_state.value.step != WizardStep.OWNER_PIN) return
        ownerPinGrant = false
        enterPair() // the Pair step itself refuses, and returns here, when there is no PIN
    }

    /** The unlock prompt for "Choose a new one" finished with [decision] (from decidePinReveal). */
    fun ownerPinUnlocked(decision: PinReveal) {
        if (_state.value.step != WizardStep.OWNER_PIN) return
        when (decision) {
            is PinReveal.Refuse -> _state.update { it.copy(ownerPinError = decision.message) }
            PinReveal.Show, PinReveal.ShowWithWarning -> {
                ownerPinGrant = true
                _state.update { it.copy(ownerPinLocked = false, ownerPinError = null) }
            }
        }
    }

    /**
     * Saves [pin] (the Vault's own check, then the store) and only then moves on to the set-up code. The digits are
     * used for this call only: they are never put in [state], and a failure leaves the wizard on this step.
     */
    fun submitOwnerPin(pin: String, repeat: String) {
        if (_state.value.step != WizardStep.OWNER_PIN || _state.value.busy) return
        ownerPinProblem(pin, repeat)?.let { problem ->
            _state.update { it.copy(ownerPinError = problem) }
            return
        }
        // Refused even with the unlock: the UI not offering it is not enough (cross-repo review I2).
        if (ownerPinChangeInSettings()) {
            ownerPinGrant = false
            _state.update {
                it.copy(ownerPinLocked = true, ownerPinChangeInSettings = true, ownerPinError = OPIN_CHANGE_IN_SETTINGS)
            }
            return
        }
        // Only a first PIN goes through without the unlock; a stored or unreadable value is never overwritten blind.
        val replacing = ownerPinStored()
        if (!ownerPinGrant && replacing) {
            _state.update { it.copy(ownerPinLocked = true, ownerPinError = OPIN_NEEDS_UNLOCK) }
            return
        }
        _state.update { it.copy(busy = true, ownerPinError = null) }
        runScope.launch {
            val saved = try {
                withContext(io) { ownerPin.setPin(pin) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("owner pin not saved: ${e.javaClass.simpleName}")
                false
            }
            if (!saved) {
                _state.update { it.copy(busy = false, ownerPinError = OPIN_SAVE_FAILED) }
                return@launch
            }
            ownerPinGrant = false
            _state.update { it.copy(busy = false, ownerPinExists = true, ownerPinLocked = true) }
            // Back was pressed while saving: stay where Back went.
            if (_state.value.step != WizardStep.OWNER_PIN) return@launch
            // A repaired value reaches a paired terminal by its check-in; a new code would retire the key it uses.
            if (ownerPinOnlyRun || (terminalPaired && replacing)) {
                _state.update { it.copy(step = WizardStep.DONE, doneNote = OPIN_SAVED_FOR_TERMINAL, error = null) }
                return@launch
            }
            enterPair()
        }
    }

    /** Try the Pair step again after an error. */
    fun retryPair() {
        if (_state.value.step == WizardStep.PAIR && _state.value.qr == null) enterPair()
    }

    fun showSplitQr() = _state.update { if (it.qr == null) it else it.copy(splitQr = true, splitPage = 0) }
    fun nextSplitQr() = _state.update { if (it.splitQr) it.copy(splitPage = 1) else it }
    fun showCombinedQr() = _state.update { if (it.combinedOffered) it.copy(splitQr = false, splitPage = 0) else it }

    /**
     * One step back. False means "leave the wizard": there is no way back from Details into wallet creation,
     * and Back is ignored while a verified phrase is being turned into a wallet.
     */
    fun back(): Boolean {
        val s = _state.value
        return when (s.step) {
            WizardStep.WELCOME, WizardStep.DETAILS, WizardStep.DONE -> false
            WizardStep.CREATE_WALLET -> if (s.entry == WizardEntry.AUTO) { setStep(s.step, WizardStep.WELCOME); true } else false
            WizardStep.VERIFY_PHRASE -> {
                when {
                    !awaitingCreation -> setStep(s.step, WizardStep.CREATE_WALLET)
                    // Still listening: a wallet that appears later moves the wizard on to Details.
                    s.creationStalled -> _state.update { it.copy(step = WizardStep.CREATE_WALLET, creating = false) }
                }
                true
            }
            WizardStep.WIFI -> { setStep(s.step, WizardStep.DETAILS); true }
            WizardStep.OWNER_PIN -> { ownerPinGrant = false; setStep(s.step, WizardStep.WIFI); true }
            WizardStep.PAIR -> {
                pairJob?.cancel()
                helloJob?.cancel()
                restorePairingIdOnBack()
                _state.update {
                    it.copy(step = WizardStep.WIFI, qr = null, busy = false, error = null, splitQr = false, splitPage = 0)
                }
                true
            }
        }
    }

    /**
     * Back from the code screen: the code is gone and nothing can scan it, so the terminal already paired is served
     * again at once, not only when the wizard is closed (bench 2026-12-15). The run keeps its key; returning to the
     * code swaps the id again. Done on the caller's thread so a quick return cannot save before this has restored.
     */
    private fun restorePairingIdOnBack() {
        var own: String? = null
        var prior: String? = null
        synchronized(stateLock) {
            // A save still in flight has not set pairingIdReplaced yet: it sees this flag and restores itself.
            backedOut = true
            if (!helloSeen && pairingIdReplaced) { own = minted?.tokenId; prior = priorPairingId }
        }
        val id = own ?: return
        try { store.restorePairingTokenIdIf(id, prior) }
        catch (e: Exception) {
            // The record of what to restore is kept, so leaving the wizard tries again.
            log("pairing id not restored on back: ${e.javaClass.simpleName}")
            return
        }
        synchronized(stateLock) { pairingIdReplaced = false; priorPairingId = null }
    }

    /** The wizard is closing: drop the pairing key, the codes and the Wi-Fi details. */
    fun finish() = clearSecrets()

    /** For tests: whether the pairing key is still held in memory. */
    internal val holdsPairingKey: Boolean get() = minted != null

    /** For tests: whether a passed unlock currently allows replacing the stored PIN. */
    internal val holdsOwnerPinGrant: Boolean get() = ownerPinGrant

    override fun onCleared() {
        clearSecrets()
        super.onCleared()
    }

    private fun setStep(from: WizardStep, to: WizardStep) {
        _state.update { if (it.step == from) it.copy(step = to, error = null) else it }
    }

    private fun clearSecrets() {
        ownerPinGrant = false
        pairJob?.cancel()
        helloJob?.cancel()
        // Left before the terminal said hello: nobody holds this run's key, so retire it.
        var retire: MintedToken? = null
        var restore: Restore? = null
        synchronized(stateLock) {
            if (!helloSeen) {
                left = true
                retire = minted
                if (pairingIdReplaced) restore = Restore(priorPairingId)
            }
            minted = null
        }
        retire?.let { retireKey(it.tokenId, restore) }
        _state.update { it.copy(wifi = WifiCreds("", ""), qr = null, busy = false) }
    }

    private fun enterPair() {
        if (pairJob?.isActive == true) return
        _state.update { it.copy(step = WizardStep.PAIR, busy = true, error = null, qr = null, splitQr = false, splitPage = 0) }
        // A cancelled earlier attempt may still be finishing its (non-cancellable) mint: wait for it, so the
        // key it registers is the one reused here rather than a second mint.
        val previous = pairJob
        pairJob = runScope.launch {
            previous?.join()
            synchronized(stateLock) { backedOut = false }
            preparePair()
        }
    }

    private fun failPair(message: String) {
        _state.update { if (it.step == WizardStep.PAIR) it.copy(busy = false, error = message) else it }
    }

    private suspend fun preparePair() {
        val account = eligible ?: return failPair("No shop wallet is selected.")
        val address = account.addresses.first().bech32m
        val profile = withContext(io) { store.profile() }
        if (profile == null || !profileValid(profile) || profile.ckb_address != address) {
            _state.update { it.copy(step = WizardStep.DETAILS, busy = false, error = "Check your shop details, then continue.") }
            return
        }
        // No set-up code without a terminal PIN, whichever way this step was reached.
        if (!ownerPinHeld()) {
            ownerPinGrant = false
            _state.update {
                it.copy(step = WizardStep.OWNER_PIN, busy = false, ownerPinExists = false, ownerPinLocked = ownerPinStored(),
                    ownerPinChangeInSettings = false, ownerPinError = null)
            }
            return
        }
        val wifi = _state.value.wifi
        if (wifiProblem(wifi) != null) {
            _state.update { it.copy(step = WizardStep.WIFI, busy = false) }
            return
        }
        if (guarded { ports.ensureGatewayRunning() } != true) {
            return failPair("The phone's terminal service could not start. Connect this phone to the shop Wi-Fi, then try again.")
        }
        val token = minted ?: run {
            // Not cancellable: a Back during the mint must not leave a registered token we no longer hold (M3).
            val m = withContext(NonCancellable + io) {
                val fresh = guarded { ports.mint(wizardTokenSpec(address, nowUnixSeconds())) }
                if (fresh != null && fresh.tokenId.isNotBlank()) {
                    // Recorded here, before this block can end: a cancelled caller must not strand a registered key.
                    try { store.recordWizardToken(WizardTokenRef(address, fresh.tokenId)) } catch (e: Exception) { log("wizard key not recorded") }
                    val abandoned = synchronized(stateLock) {
                        if (!left) {
                            minted = fresh; helloSeen = false
                            pairingIdReplaced = false; priorPairingId = null
                        }
                        left
                    }
                    if (abandoned) revokeAndForget(fresh.tokenId)
                }
                fresh
            } ?: return failPair("The terminal's pairing key could not be created. Try again.")
            if (synchronized(stateLock) { left }) return
            if (m.tokenId.isBlank()) return failPair("The pairing key came back without an ID, so it cannot be used. Try again.")
            m
        }
        // The terminal routes answer only the token whose id is saved here; this replaces any earlier pairing.
        val saved = withContext(io) {
            try {
                // The record as it stood before the write: a Back during a re-save restores and drops it, and this
                // write then lands on top of that restore, so the record is put back below (second review, race R).
                val (first, priorBefore) = synchronized(stateLock) { !pairingIdReplaced to priorPairingId }
                val before = if (first) store.swapPairingTokenId(token.tokenId) else { store.savePairingTokenId(token.tokenId); null }
                // One block: record the replaced id and see whether the wizard was left while the save ran.
                val (wasLeft, wasBackedOut, prior) = synchronized(stateLock) {
                    if (first) { priorPairingId = before; pairingIdReplaced = true }
                    else if (!pairingIdReplaced) { priorPairingId = priorBefore; pairingIdReplaced = true }
                    Triple(left, backedOut, priorPairingId)
                }
                // Left meanwhile: clearSecrets saw no saved id to restore, so put the earlier one back here.
                if (wasLeft) store.restorePairingTokenIdIf(token.tokenId, prior)
                // Back meanwhile: restorePairingIdOnBack saw nothing to restore either. The record is dropped only
                // once the earlier id is back; if this throws it stays for the wizard's close to retry.
                else if (wasBackedOut) {
                    store.restorePairingTokenIdIf(token.tokenId, prior)
                    synchronized(stateLock) { pairingIdReplaced = false; priorPairingId = null }
                }
                true
            } catch (e: Exception) { false }
        }
        if (!saved) return failPair("The pairing key could not be saved on this phone. Try again.")
        // Taken only now: a hello the old terminal sends during the mint window is not this terminal (M1).
        if (!helloBaselineTaken) {
            helloBaseline = ports.hellos.replayCache.lastOrNull()
            helloBaselineTaken = true
        }
        val deviceId = guarded { ports.deviceId() } ?: return failPair("This phone's device ID could not be read. Try again.")
        val pin = guarded { ports.tlsPinHex() }
            ?: return failPair("This phone's secure-link key is unavailable. Restart the app and try again.")
        if (createdInRun && startBlock == null) {
            // Prefer the height read at creation; read now (same guard, same margin) only if that is missing.
            startBlock = guarded { creationStartBlock?.await() } ?: startBlockFromTip(guarded { ports.mainnetTip() })
        }
        val qr = try {
            val combined = buildProvisioningBundle(deviceId, token.token, pin, wifi = wifi, startBlock = startBlock)
            val pairingOnly = buildProvisioningBundle(deviceId, token.token, pin, startBlock = startBlock)
            if (combined == null || pairingOnly == null) null else PairingQr(combined, buildWifiBundle(wifi), pairingOnly)
        } catch (e: IllegalArgumentException) {
            null
        } ?: return failPair("The pairing code could not be built. Try again.")
        if (_state.value.step != WizardStep.PAIR) return
        // A combined code longer than the scanner's buffer would be cut off without a word: open on the split codes.
        val offered = combinedCodeOffered(qr.combined)
        _state.update {
            it.copy(qr = qr, busy = false, error = null, combinedOffered = offered, splitQr = !offered, splitPage = 0)
        }
        listenForHello()
    }

    private fun listenForHello() {
        helloJob?.cancel()
        val baseline = helloBaseline
        helloJob = runScope.launch {
            val link = ports.hellos.first { it !== baseline }
            onHello(link)
        }
    }

    private fun onHello(link: TerminalLink) {
        if (_state.value.step != WizardStep.PAIR) return
        helloJob = null
        helloSeen = true
        val own = minted?.tokenId
        val account = eligible?.addresses?.firstOrNull()?.bech32m
        flags.setSetupInProgress(false)
        clearSecrets()
        // The new terminal owns its key; every earlier wizard key for this shop wallet is now dead weight.
        if (own != null && account != null) retireEarlierKeys(account, own)
        _state.update { it.copy(step = WizardStep.DONE, terminalLabel = link.label, terminalFw = link.fw, error = null) }
    }

    /** Revokes one key off the main thread. A failure is logged (id only) and leaves the record, so it is retried later. */
    private class Restore(val prior: String?)

    private fun retireKey(tokenId: String, restore: Restore? = null) {
        retireScope.launch {
            // Compare-and-set: a newer run's saved id is left alone; only this run's own id is put back.
            if (restore != null) {
                try { store.restorePairingTokenIdIf(tokenId, restore.prior) }
                catch (e: Exception) { log("pairing id not restored: ${e.javaClass.simpleName}") }
            }
            revokeAndForget(tokenId)
        }
    }

    private fun retireEarlierKeys(account: String, keep: String) {
        retireScope.launch {
            val earlier = try { store.wizardTokens() } catch (e: Exception) { emptyList() }
            earlier.filter { it.account == account && it.tokenId != keep }.forEach { revokeAndForget(it.tokenId) }
        }
    }

    private suspend fun revokeAndForget(tokenId: String) = retireLock.withLock {
        try {
            ports.revoke(tokenId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("wizard key ${tokenId.take(8)} not revoked: ${e.javaClass.simpleName}")
            return@withLock
        }
        try { store.forgetWizardToken(tokenId) } catch (e: Exception) { log("wizard key record not cleared") }
    }

    /**
     * Runs [block]; any failure other than cancellation reads as null. Exception text is never shown or logged (it
     * may carry key material); the class name is logged so a failure is diagnosable.
     */
    private suspend fun <T> guarded(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("wizard step failed: ${e.javaClass.simpleName}")
        null
    }
}

/** Plain SharedPreferences: neither flag is a secret. */
class SharedPrefsWizardFlags(context: Context) : WizardFlags {
    private val prefs = context.applicationContext.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
    override fun dismissed(): Boolean = prefs.getBoolean(KEY_DISMISSED, false)
    override fun setDismissed() { prefs.edit().putBoolean(KEY_DISMISSED, true).apply() }
    override fun setupInProgress(): Boolean = prefs.getBoolean(KEY_IN_PROGRESS, false)
    override fun setSetupInProgress(on: Boolean) { prefs.edit().putBoolean(KEY_IN_PROGRESS, on).apply() }

    private companion object {
        const val KEY_DISMISSED = "wizard_dismissed"
        const val KEY_IN_PROGRESS = "wizard_setup_in_progress"
    }
}

/** Production ports: the same gateway, service start, device id and TLS pin the Agent screen uses. */
class AppOnboardingPorts(
    private val app: Application,
    private val readMainnetTip: suspend () -> Long?,
) : OnboardingPorts {
    private val gateway = (app as WyltekWalletApp).agentGateway

    override val hellos: SharedFlow<TerminalLink> get() = gateway.terminalHellos

    override suspend fun ensureGatewayRunning(): Boolean {
        if (AgentGatewayService.isRunning()) return true
        try {
            AgentGatewayService.start(app)
        } catch (e: Exception) { // e.g. a foreground-service start refused by the system
            Log.w(TAG, "gateway service start refused: ${e.javaClass.simpleName}")
            return false
        }
        // The service starts asynchronously and stops itself when it cannot bind (no LAN or Tailnet address).
        repeat(START_POLLS) {
            if (AgentGatewayService.isRunning()) return true
            delay(START_POLL_MS)
        }
        return AgentGatewayService.isRunning()
    }

    override suspend fun deviceId(): String = withContext(Dispatchers.IO) { RelayPairing.ensureDeviceId(gateway.secure) }

    override suspend fun tlsPinHex(): String = withContext(Dispatchers.IO) { AgentTls.pinHex(gateway.loadTls().keyStore) }

    override suspend fun mint(spec: TokenSpec): MintedToken = gateway.tokenService.mint(spec)

    override suspend fun revoke(tokenId: String) = gateway.tokenService.revoke(tokenId)

    override suspend fun mainnetTip(): Long? = readMainnetTip()

    private companion object {
        const val TAG = "Onboarding"
        const val START_POLLS = 50
        const val START_POLL_MS = 100L
    }
}
