package com.wyltek.wallet.logo

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * [draft] is the blob both previews are drawn from and the only thing Send can publish.
 * [published] is what the terminal is being offered now (null: none).
 */
data class LogoUiState(
    val draft: ByteArray?,
    val threshold: Int = 128,
    val invert: Boolean = false,
    val nothingPrints: Boolean = false,
    val status: LogoStatus,
    val error: String? = null,
    val published: ByteArray? = null,
    val busy: Boolean = false,
    val sending: Boolean = false,
) {
    // Generated equals/hashCode compare the byte arrays by reference; canSend compares their contents.
    /** A draft exists, differs from what is already published, and no publish is under way. */
    val canSend: Boolean get() = !busy && !sending && draft != null && !draft.contentEquals(published)
}

const val LOGO_THRESHOLD_MIN = 32
const val LOGO_THRESHOLD_MAX = 224
const val LOGO_UNREADABLE = "That image could not be read."
const val LOGO_SEND_FAILED = "The logo could not be saved. Try again."

private val HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

fun logoStatusText(status: LogoStatus, zone: ZoneId = ZoneId.systemDefault()): String = when (status) {
    LogoStatus.NotSent -> "Not sent"
    LogoStatus.Waiting -> "Waiting for terminal…"
    is LogoStatus.OnTerminal -> "On the terminal since " + HH_MM.format(Instant.ofEpochSecond(status.sinceUnix).atZone(zone))
}

class LogoViewModel(
    private val store: LogoStore,
    private val pairingTokenId: () -> String?,
    private val worker: CoroutineDispatcher = Dispatchers.Default,
    scope: CoroutineScope? = null,
) : ViewModel() {
    private val runScope: CoroutineScope by lazy { scope ?: viewModelScope }

    // The scaled source and its screen bytes stay in memory while the screen is open.
    private var source: LogoImage.Scaled? = null
    private var screenBytes: ByteArray? = null
    private var encodeJob: Job? = null

    private val _state = MutableStateFlow(LogoUiState(draft = null, status = LogoStatus.NotSent))
    val state: StateFlow<LogoUiState> = _state.asStateFlow()

    init {
        runScope.launch {
            val (published, status) = withContext(worker) { store.publishedBlob() to store.status(pairingTokenId()) }
            _state.update { it.copy(published = published, status = status) }
        }
    }

    /** [load] reads and scales the picked image; it runs off the main thread. */
    fun pick(load: () -> LogoImage.Scaled?) {
        runScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val scaled = withContext(worker) {
                try { load() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            }
            val screen = scaled?.let { s ->
                withContext(worker) {
                    try { LogoBlob.screenPixels(s.screen, s.sw, s.sh) } catch (_: IllegalArgumentException) { null }
                }
            }
            if (scaled == null || screen == null) {
                _state.update { it.copy(busy = false, error = LOGO_UNREADABLE) }
                return@launch
            }
            source = scaled
            screenBytes = screen
            _state.update { it.copy(busy = false) }
            reencode()
        }
    }

    fun setThreshold(value: Int) {
        _state.update { it.copy(threshold = value.coerceIn(LOGO_THRESHOLD_MIN, LOGO_THRESHOLD_MAX), error = null) }
        reencode()
    }

    fun setInvert(value: Boolean) {
        _state.update { it.copy(invert = value, error = null) }
        reencode()
    }

    /** Only the print rows change: the screen bytes are kept. A newer request cancels an older one. */
    private fun reencode() {
        val src = source ?: return
        val screen = screenBytes ?: return
        // Captured now, so each request encodes the values it was made with.
        val threshold = _state.value.threshold
        val invert = _state.value.invert
        encodeJob?.cancel()
        encodeJob = runScope.launch {
            val result = withContext(worker) {
                val print = LogoBlob.printRows(src.print, src.pw, src.ph, threshold, invert)
                val area = src.pw * src.ph
                val dots = LogoBlob.blackDots(print)
                val nothing = dots * 100 < area || dots * 100 > area * 95
                LogoBlob.assemble(screen, print) to nothing
            }
            // Defensive: cancel() already stops a superseded job before this line.
            if (isActive) _state.update { it.copy(draft = result.first, nothingPrints = result.second) }
        }
    }

    /** Publishes exactly the blob the previews show. */
    fun send() {
        val blob = _state.value.draft ?: return
        if (!_state.value.canSend) return
        _state.update { it.copy(sending = true) }
        runScope.launch {
            try {
                val ok = withContext(worker) { store.publish(blob) }
                if (ok) {
                    val status = withContext(worker) { store.status(pairingTokenId()) }
                    _state.update { it.copy(published = blob, status = status, error = null) }
                } else {
                    _state.update { it.copy(error = LOGO_SEND_FAILED) }
                }
            } finally {
                // Only once `published` is updated, so a tap in between cannot republish the same blob.
                _state.update { it.copy(sending = false) }
            }
        }
    }

    fun remove() {
        runScope.launch {
            val status = withContext(worker) { store.publishNone(); store.status(pairingTokenId()) }
            _state.update { it.copy(published = null, status = status, error = null) }
        }
    }

    /** The terminal reports through the server thread; the screen polls this while visible. */
    fun refreshStatus() {
        runScope.launch {
            val status = withContext(worker) { store.status(pairingTokenId()) }
            _state.update { it.copy(status = status) }
        }
    }
}
