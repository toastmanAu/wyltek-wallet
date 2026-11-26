package com.wyltek.wallet.ownerpin

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val OPIN_SCREEN_SAVE_FAILED = "Could not save the PIN. Try again."
const val OPIN_SCREEN_READ_FAILED = "Could not read the PIN. Try again."
const val OPIN_NEEDS_UNLOCK = "Confirm it is you first."
const val OPIN_SCREEN_DAMAGED = "The saved PIN cannot be read. Choose a new one."
/** The set-up wizard's PIN step when a terminal is already paired: it keeps the PIN that terminal knows. */
const val OPIN_CHANGE_IN_SETTINGS = "To change the PIN, use Terminal PIN in Settings. The terminal picks it up by itself."

enum class UnlockPurpose { Show, Change }

/** [revealed] is the PIN on show; it never leaves memory and [toString] hides it. */
data class OwnerPinUiState(
    /** Null until the first read of the store has finished. */
    val hasPin: Boolean? = null,
    val status: OwnerPinStatus? = null,
    val revealed: String? = null,
    val noLockWarning: Boolean = false,
    val editing: Boolean = false,
    val saving: Boolean = false,
    /** True after a change was saved while the screen was still open. */
    val saved: Boolean = false,
    val error: String? = null,
) {
    override fun toString(): String =
        "OwnerPinUiState(hasPin=$hasPin, status=$status, shown=${revealed != null}, editing=$editing, saving=$saving)"
}

class OwnerPinViewModel(
    private val store: OwnerPinStore,
    private val pairingTokenId: () -> String?,
    private val worker: CoroutineDispatcher = Dispatchers.Default,
    scope: CoroutineScope? = null,
    /** Wall-clock seconds; "On the terminal" holds only while the terminal keeps checking in. */
    private val nowUnix: () -> Long = { System.currentTimeMillis() / 1000 },
) : ViewModel() {
    private val runScope: CoroutineScope by lazy { scope ?: viewModelScope }

    /** Set only by a successful unlock for Change; dropped on cancel, on stop and after a save. */
    @Volatile private var grant = false
    /** Bumped by [hide], so a Show read that was already running cannot put the PIN back on screen. */
    @Volatile private var showGen = 0

    private val _state = MutableStateFlow(OwnerPinUiState())
    val state: StateFlow<OwnerPinUiState> = _state.asStateFlow()

    init {
        runScope.launch {
            try {
                val (has, status) = withContext(worker) { readPresence() }
                _state.update { it.copy(hasPin = has, status = status) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logOwnerPinFailure("open", e)
                _state.update { it.copy(error = OPIN_SCREEN_READ_FAILED) }
            }
        }
    }

    /** hasPin false only when nothing at all is stored: a damaged value counts as a PIN that needs an unlock. */
    private fun readPresence(): Pair<Boolean, OwnerPinStatus> =
        (store.presence() != PinPresence.Absent) to store.status(pairingTokenId(), nowUnix())

    /** The unlock prompt finished with [decision]; nothing is shown or opened unless it allows it. */
    fun unlocked(purpose: UnlockPurpose, decision: PinReveal) {
        when (decision) {
            is PinReveal.Refuse -> _state.update { it.copy(error = decision.message) }
            PinReveal.Show -> proceed(purpose, warning = false)
            PinReveal.ShowWithWarning -> proceed(purpose, warning = true)
        }
    }

    private fun proceed(purpose: UnlockPurpose, warning: Boolean) {
        when (purpose) {
            UnlockPurpose.Change -> {
                grant = true
                showGen++
                _state.update { it.copy(editing = true, revealed = null, noLockWarning = false, error = null, saved = false) }
            }
            UnlockPurpose.Show -> {
                val gen = showGen // taken now: a hide() before the read starts must win too
                runScope.launch {
                try {
                    val pin = withContext(worker) { store.pin() }
                    if (gen != showGen) return@launch // hidden (or stopped) meanwhile
                    if (pin == null) {
                        // Nothing whole to show (a damaged value): the unlock just passed, so open the change editor.
                        grant = true
                        _state.update { it.copy(editing = true, revealed = null, noLockWarning = false, error = OPIN_SCREEN_DAMAGED, saved = false) }
                    } else {
                        _state.update { it.copy(revealed = pin, noLockWarning = warning, error = null) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logOwnerPinFailure("show", e)
                    _state.update { it.copy(error = OPIN_SCREEN_READ_FAILED) }
                }
                }
            }
        }
    }

    /** The screen left the foreground (or the user tapped Hide). */
    fun hide() {
        showGen++
        _state.update { it.copy(revealed = null, noLockWarning = false) }
    }

    fun cancelEdit() {
        grant = false
        _state.update { it.copy(editing = false, error = null) }
    }

    /** The screen left the foreground: hide the PIN and close any change editor (the first-PIN editor stays). */
    fun stopped() {
        hide()
        cancelEdit()
    }

    /** Saves [pin] with the wizard's rules; the digits are used for this call only and are never put in the state. */
    fun save(pin: String, repeat: String) {
        if (_state.value.saving) return
        ownerPinProblem(pin, repeat)?.let { problem ->
            _state.update { it.copy(error = problem) }
            return
        }
        // An existing (or damaged) PIN is only replaced after an unlock; the first PIN needs none.
        if (!grant && _state.value.hasPin != false) {
            _state.update { it.copy(error = OPIN_NEEDS_UNLOCK) }
            return
        }
        _state.update { it.copy(saving = true, error = null) }
        runScope.launch {
            try {
                val ok = withContext(worker) { store.setPin(pin) }
                if (!ok) {
                    _state.update { it.copy(error = OPIN_SCREEN_SAVE_FAILED) }
                } else {
                    grant = false
                    // The PIN is saved; a failed status read must not be reported as a failed save.
                    val status = try {
                        withContext(worker) { store.status(pairingTokenId(), nowUnix()) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logOwnerPinFailure("status after save", e)
                        null
                    }
                    _state.update {
                        it.copy(
                            hasPin = true, status = status ?: it.status, editing = false, revealed = null, saved = true,
                            error = if (status == null) OPIN_SCREEN_READ_FAILED else null,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logOwnerPinFailure("save", e)
                _state.update { it.copy(error = OPIN_SCREEN_SAVE_FAILED) }
            } finally {
                _state.update { it.copy(saving = false) }
            }
        }
    }

    /** The terminal reports through the server thread; the screen polls this while visible. */
    fun refreshStatus() {
        runScope.launch {
            try {
                val (has, status) = withContext(worker) { readPresence() }
                _state.update {
                    it.copy(hasPin = has, status = status, error = if (it.error == OPIN_SCREEN_READ_FAILED) null else it.error)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logOwnerPinFailure("refresh", e)
            }
        }
    }
}

/** Class name only: never a message, which could carry the digits. */
internal fun logOwnerPinFailure(what: String, e: Throwable) {
    try { android.util.Log.w("OwnerPin", "$what: ${e.javaClass.simpleName}") } catch (_: Throwable) { /* plain JVM tests */ }
}
