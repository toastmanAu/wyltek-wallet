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
    val printStyle: PrintStyle = LOGO_DEFAULT_STYLE,
    /** The receipt is made from its own picked image, not from the screen image. */
    val separatePrintImage: Boolean = false,
    val nothingPrints: Boolean = false,
    /** Null until the first read of the store has finished. */
    val status: LogoStatus?,
    val error: String? = null,
    val published: ByteArray? = null,
    val busy: Boolean = false,
    val sending: Boolean = false,
    /** True from the moment a (re)encode is requested until its result is in [draft]. */
    val encoding: Boolean = false,
    /** A logo is announced but its file is missing or does not match. */
    val damaged: Boolean = false,
) {
    // Generated equals/hashCode compare the byte arrays by reference; canSend compares their contents.
    /** A draft exists, differs from what is already published, and no publish is under way. */
    val canSend: Boolean get() = !busy && !sending && !encoding && draft != null && !draft.contentEquals(published)
}

/** A coloured logo prints whole in this style; the others are a choice on the screen. */
val LOGO_DEFAULT_STYLE = PrintStyle.SOLID
const val LOGO_THRESHOLD_MIN = 32
const val LOGO_THRESHOLD_MAX = 224
const val LOGO_UNREADABLE = "That image could not be read."
const val LOGO_SEND_FAILED = "The logo could not be saved. Try again."
const val LOGO_REMOVE_FAILED = "The logo could not be removed. Try again."
const val LOGO_READ_FAILED = "The saved logo could not be read."
const val LOGO_DAMAGED = "The logo saved on this phone is damaged. Send it again."
const val LOGO_STATUS_LOADING = "…"
const val LOGO_CHOOSE_FIRST = "Choose an image first."
const val LOGO_ALREADY_SENT = "This logo is already sent. Change something to send it again."

/** Why Send is greyed out, when the reason will not pass by itself; null when Send works or work is under way. */
fun logoSendBlockedReason(s: LogoUiState): String? = when {
    s.canSend || s.busy || s.sending || s.encoding -> null
    s.draft == null -> LOGO_CHOOSE_FIRST
    else -> LOGO_ALREADY_SENT
}

private val HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** [status] null: not known yet. [nothingPublished]: the previews say there is no logo, so a report is the terminal's none. */
fun logoStatusText(status: LogoStatus?, zone: ZoneId = ZoneId.systemDefault(), nothingPublished: Boolean = false): String = when (status) {
    null -> LOGO_STATUS_LOADING
    LogoStatus.NotSent -> "Not sent"
    LogoStatus.Waiting -> "Waiting for terminal…"
    is LogoStatus.OnTerminal -> {
        val at = HH_MM.format(Instant.ofEpochSecond(status.sinceUnix).atZone(zone))
        if (nothingPublished) "Removed from the terminal at $at" else "On the terminal since $at"
    }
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
    /** A second image picked for the receipt only; null = the receipt is made from [source]. */
    private var printSource: LogoImage.Scaled? = null
    private var screenBytes: ByteArray? = null
    private var encodeJob: Job? = null

    private val _state = MutableStateFlow(LogoUiState(draft = null, status = null))
    val state: StateFlow<LogoUiState> = _state.asStateFlow()

    init {
        runScope.launch {
            try {
                val (published, status, damaged) = withContext(worker) { readStore() }
                _state.update { it.copy(published = published, status = status, damaged = damaged) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A read failure is shown, never turned into "nothing published"; the store itself keeps throwing.
                logLogoFailure("open", e)
                _state.update { it.copy(error = LOGO_READ_FAILED) }
            }
        }
    }

    private data class StoreRead(val published: ByteArray?, val status: LogoStatus, val damaged: Boolean)

    private fun readStore(): StoreRead {
        val published = store.publishedBlob()
        val damaged = published == null && store.hasAnnouncedLogo()
        return StoreRead(published, store.status(pairingTokenId()), damaged)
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

    /** Picks an image for the receipt only. Ignored until a screen image has been chosen. */
    fun pickPrint(load: () -> LogoImage.Scaled?) {
        if (source == null) return
        runScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val scaled = withContext(worker) {
                try { load() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            }
            if (scaled == null) {
                _state.update { it.copy(busy = false, error = LOGO_UNREADABLE) }
                return@launch
            }
            printSource = scaled
            _state.update { it.copy(busy = false, separatePrintImage = true) }
            reencode()
        }
    }

    /** Back to one image: the receipt is made from the screen image again. */
    fun useSameImage() {
        printSource = null
        _state.update { it.copy(separatePrintImage = false, error = null) }
        reencode()
    }

    fun setThreshold(value: Int) {
        _state.update { it.copy(threshold = value.coerceIn(LOGO_THRESHOLD_MIN, LOGO_THRESHOLD_MAX), error = null) }
        reencode()
    }

    fun setInvert(value: Boolean) {
        _state.update { it.copy(invert = value, error = null) }
        reencode()
    }

    fun setPrintStyle(value: PrintStyle) {
        _state.update { it.copy(printStyle = value, error = null) }
        reencode()
    }

    /** Only the print rows change: the screen bytes are kept. A newer request cancels an older one. */
    private fun reencode() {
        val src = printSource ?: source ?: return
        val screen = screenBytes ?: return
        // Captured now, so each request encodes the values it was made with.
        val threshold = _state.value.threshold
        val invert = _state.value.invert
        val style = _state.value.printStyle
        encodeJob?.cancel()
        // Until this request's result is in the state, the previews show an older draft and Send must not publish it.
        _state.update { it.copy(encoding = true) }
        encodeJob = runScope.launch {
            try {
                val result = withContext(worker) {
                    val print = LogoBlob.printRows(src.print, src.pw, src.ph, threshold, invert, style)
                    val area = src.pw * src.ph
                    val dots = LogoBlob.blackDots(print)
                    val nothing = dots * 100 < area || dots * 100 > area * 95
                    LogoBlob.assemble(screen, print) to nothing
                }
                // Defensive: cancel() already stops a superseded job before this line.
                if (isActive) _state.update { it.copy(draft = result.first, nothingPrints = result.second, encoding = false) }
            } catch (e: CancellationException) {
                throw e // a newer request owns the flag now
            } catch (e: Exception) {
                logLogoFailure("encode", e)
                _state.update { it.copy(encoding = false, error = LOGO_UNREADABLE) }
            }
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
                    _state.update { it.copy(published = blob, status = status, error = null, damaged = false) }
                } else {
                    _state.update { it.copy(error = LOGO_SEND_FAILED) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logLogoFailure("send", e)
                _state.update { it.copy(error = LOGO_SEND_FAILED) }
            } finally {
                // Only once `published` is updated, so a tap in between cannot republish the same blob.
                _state.update { it.copy(sending = false) }
            }
        }
    }

    fun remove() {
        runScope.launch {
            try {
                val status = withContext(worker) { store.publishNone(); store.status(pairingTokenId()) }
                _state.update { it.copy(published = null, status = status, error = null, damaged = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logLogoFailure("remove", e)
                _state.update { it.copy(error = LOGO_REMOVE_FAILED) }
            }
        }
    }

    /** The terminal reports through the server thread; the screen polls this while visible. */
    fun refreshStatus() {
        runScope.launch {
            try {
                val read = withContext(worker) { readStore() }
                _state.update { it.copy(status = read.status, damaged = read.damaged) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Polled every few seconds: keep what is shown rather than flash an error each time.
                logLogoFailure("refresh", e)
            }
        }
    }
}
