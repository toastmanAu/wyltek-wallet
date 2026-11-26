package com.wyltek.wallet.ownerpin

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.wyltek.wallet.onboarding.ownerPinProblem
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
) : ViewModel() {
    private val runScope: CoroutineScope by lazy { scope ?: viewModelScope }

    @Volatile private var left = false

    private val _state = MutableStateFlow(OwnerPinUiState())
    val state: StateFlow<OwnerPinUiState> = _state.asStateFlow()

    init {
        runScope.launch {
            try {
                val (has, status) = withContext(worker) { store.hasPin() to store.status(pairingTokenId()) }
                _state.update { it.copy(hasPin = has, status = status) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logOwnerPinFailure("open", e)
                _state.update { it.copy(error = OPIN_SCREEN_READ_FAILED) }
            }
        }
    }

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
            UnlockPurpose.Change -> _state.update { it.copy(editing = true, revealed = null, noLockWarning = false, error = null, saved = false) }
            UnlockPurpose.Show -> runScope.launch {
                try {
                    val pin = withContext(worker) { store.pin() }
                    _state.update { it.copy(revealed = pin, noLockWarning = pin != null && warning, error = null) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logOwnerPinFailure("show", e)
                    _state.update { it.copy(error = OPIN_SCREEN_READ_FAILED) }
                }
            }
        }
    }

    /** The screen left the foreground (or the user tapped Hide). */
    fun hide() = _state.update { it.copy(revealed = null, noLockWarning = false) }

    fun cancelEdit() = _state.update { it.copy(editing = false, error = null) }

    /** The screen is gone: a save still finishes on the store, but nothing is signalled afterwards. */
    fun leave() { left = true }

    /** Saves [pin] with the wizard's rules; the digits are used for this call only and are never put in the state. */
    fun save(pin: String, repeat: String) {
        if (_state.value.saving) return
        ownerPinProblem(pin, repeat)?.let { problem ->
            _state.update { it.copy(error = problem) }
            return
        }
        _state.update { it.copy(saving = true, error = null) }
        runScope.launch {
            try {
                val ok = withContext(worker) { store.setPin(pin) }
                if (!ok) {
                    _state.update { it.copy(error = OPIN_SCREEN_SAVE_FAILED) }
                } else if (!left) {
                    val status = withContext(worker) { store.status(pairingTokenId()) }
                    _state.update { it.copy(hasPin = true, status = status, editing = false, revealed = null, saved = true) }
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
                val (has, status) = withContext(worker) { store.hasPin() to store.status(pairingTokenId()) }
                _state.update { it.copy(hasPin = has, status = status) }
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
