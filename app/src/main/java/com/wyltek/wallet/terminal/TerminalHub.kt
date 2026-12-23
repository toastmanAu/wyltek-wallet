package com.wyltek.wallet.terminal

import com.wyltek.wallet.feedback.SubmissionRecord
import com.wyltek.wallet.logo.LogoStatus
import com.wyltek.wallet.logo.logoStatusText
import com.wyltek.wallet.ownerpin.OwnerPinStatus
import com.wyltek.wallet.ownerpin.ownerPinStatusText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * When the paired terminal's check-in was last answered. Kept in memory only: the terminal asks every 30 seconds,
 * and that must not turn into a storage write each time. Empty after the app restarts, until the next check-in.
 */
class TerminalContactClock {
    private val last = MutableStateFlow<TerminalSighting?>(null)
    val sighting: StateFlow<TerminalSighting?> = last

    /**
     * A check-in of the terminal holding pairing key [tokenId], answered at [nowUnix] from [ip]. A reading a few
     * seconds older than the one held is two check-ins answered out of order and is dropped. One older than that
     * means the phone's clock was set back, and one from another key is a newly paired terminal: both replace it.
     */
    fun heard(nowUnix: Long, ip: String?, tokenId: String?) {
        last.update { cur ->
            val reordered = cur != null && cur.tokenId == tokenId && nowUnix <= cur.unix &&
                cur.unix - nowUnix <= CONTACT_REORDER_SECONDS
            if (reordered) cur else TerminalSighting(nowUnix, ip, tokenId)
        }
    }

    /** The last check-in of the terminal paired now ([tokenId]); an earlier pairing's contact is not this terminal's. */
    fun contactFor(tokenId: String?): TerminalSighting? = tokenId?.let { id -> last.value?.takeIf { it.tokenId == id } }

    /** The phone changed network: the address held belongs to the old one. */
    fun forget() { last.value = null }
}

/** One answered check-in: when, from which address (where to look for the terminal between check-ins), which pairing key. */
data class TerminalSighting(val unix: Long, val ip: String?, val tokenId: String?)

/** Check-ins answered out of order are at most this far apart; a bigger step back is the phone's clock being corrected. */
const val CONTACT_REORDER_SECONDS = 5L

/** A check-in can land after the screen last read the time; up to this far "ahead" it is simply "just now". */
const val CONTACT_TICK_SLACK_SECONDS = 10L

/** The time to measure a check-in's age from: [snapshotNow], or [lastHeard] itself when it landed just after that read. */
fun headlineClock(snapshotNow: Long, lastHeard: Long?): Long =
    if (lastHeard != null && lastHeard - snapshotNow in 0..CONTACT_TICK_SLACK_SECONDS) lastHeard else snapshotNow

/** The app's one clock: written by the gateway, read by the Terminal screen and the Home card. */
val TerminalContact = TerminalContactClock()

/** Three missed 30-second check-ins: past this, with no other sign of life, the terminal no longer counts as connected. */
const val TERMINAL_FRESH_SECONDS = 90L

/** A check-in this recent outranks a failed look on the Wi-Fi (the two can cross on the way). */
const val TERMINAL_JUST_HEARD_SECONDS = 10L

/** On the Wi-Fi but silent this long is no longer "busy with a sale": something is wrong with the pairing. */
const val TERMINAL_SILENT_SECONDS = 300L

/** Paired, link up, and no check-in at all for this long (four missed check-ins): the terminal is off or elsewhere. */
const val TERMINAL_NO_SHOW_SECONDS = 120L

/** What looking for the terminal on the Wi-Fi between check-ins says. */
enum class Reach { UNKNOWN, REACHABLE, UNREACHABLE }

/**
 * The run of looks at one address. A terminal counts as gone only after it answered at this address before
 * (so a network where looks never work cannot raise a false alarm) and then missed [PROBE_FAILS_FOR_GONE] in a row.
 */
data class ProbeTrack(val ip: String? = null, val everOk: Boolean = false, val fails: Int = 0) {
    fun next(ip: String?, ok: Boolean): ProbeTrack = when {
        ip == null -> ProbeTrack()
        ip != this.ip -> ProbeTrack(ip, everOk = ok, fails = if (ok) 0 else 1)
        ok -> ProbeTrack(ip, everOk = true, fails = 0)
        else -> copy(fails = fails + 1)
    }

    fun reach(): Reach = when {
        ip == null || !everOk -> Reach.UNKNOWN
        fails == 0 -> Reach.REACHABLE
        fails >= PROBE_FAILS_FOR_GONE -> Reach.UNREACHABLE
        else -> Reach.REACHABLE // one miss is not news
    }
}

const val PROBE_FAILS_FOR_GONE = 2

/** The four bytes to look for, only for a private IPv4 address written as digits: never a name, never the internet. */
fun probeTarget(ip: String?): ByteArray? {
    val parts = ip?.split('.') ?: return null
    if (parts.size != 4) return null
    val b = parts.map { p -> p.takeIf { it.length in 1..3 && it.all { c -> c in '0'..'9' } }?.toInt()?.takeIf { it in 0..255 } ?: return null }
    val private = b[0] == 10 || (b[0] == 172 && b[1] in 16..31) || (b[0] == 192 && b[1] == 168)
    return if (private) ByteArray(4) { b[it].toByte() } else null
}

enum class HubTone { GOOD, WAITING, PROBLEM, NONE }

data class HubHeadline(val title: String, val detail: String, val tone: HubTone)

private const val CHECK_TERMINAL = "Check it is switched on and on the same Wi-Fi as this phone."

/**
 * The one line a merchant needs first: is my terminal talking to my phone, and if not, what do I check.
 * Order matters: the cause nearest the merchant's hand (no terminal, phone off Wi-Fi) is named before the terminal.
 */
fun hubHeadline(
    paired: Boolean, gatewayRunning: Boolean, hasLan: Boolean, lastHeardUnix: Long?, nowUnix: Long,
    reach: Reach = Reach.UNKNOWN,
    /** How long the phone's link has been up while this screen could see it; null when not known. */
    linkUpSeconds: Long? = null,
): HubHeadline {
    if (!paired) return HubHeadline("No terminal set up", "Set up a terminal to take payments with it.", HubTone.NONE)
    if (!hasLan) return HubHeadline(
        "This phone is not on Wi-Fi",
        "The terminal reaches this phone over the shop Wi-Fi. PIN, logo and network changes wait until the phone is back on it.",
        HubTone.PROBLEM,
    )
    if (!gatewayRunning) return HubHeadline("Starting the terminal link…", "This takes a few seconds.", HubTone.WAITING)
    val age = lastHeardUnix?.let { nowUnix - it }
    return when {
        (age == null || age < 0) && linkUpSeconds != null && linkUpSeconds >= TERMINAL_NO_SHOW_SECONDS ->
            HubHeadline("Terminal not responding", "No check-in since this app started. $CHECK_TERMINAL", HubTone.PROBLEM)
        age == null || age < 0 ->
            HubHeadline("Looking for the terminal…", "It checks in every 30 seconds. $CHECK_TERMINAL", HubTone.WAITING)
        age <= TERMINAL_JUST_HEARD_SECONDS ->
            HubHeadline("Terminal connected", "Last heard from it ${agoText(age)}.", HubTone.GOOD)
        reach == Reach.UNREACHABLE ->
            HubHeadline("Terminal not responding", "It has gone from the Wi-Fi. Last heard from it ${agoText(age)}. $CHECK_TERMINAL", HubTone.PROBLEM)
        age <= TERMINAL_FRESH_SECONDS ->
            HubHeadline("Terminal connected", "Last heard from it ${agoText(age)}.", HubTone.GOOD)
        reach == Reach.REACHABLE && age <= TERMINAL_SILENT_SECONDS ->
            // The terminal does not check in while a sale is on its screen; it is still there.
            HubHeadline("Terminal connected", "It is on the Wi-Fi. Last check-in ${agoText(age)}; check-ins pause during a sale.", HubTone.GOOD)
        reach == Reach.REACHABLE ->
            HubHeadline(
                "Terminal is on, but not checking in",
                "Last check-in ${agoText(age)}. If no sale is on its screen, run Set-up again to pair it.",
                HubTone.WAITING,
            )
        else ->
            HubHeadline("Terminal not responding", "Last heard from it ${agoText(age)}. $CHECK_TERMINAL", HubTone.PROBLEM)
    }
}

fun agoText(seconds: Long): String = when {
    seconds < 5 -> "just now"
    seconds < 60 -> "$seconds seconds ago"
    seconds < 3600 -> (seconds / 60).let { if (it == 1L) "1 minute ago" else "$it minutes ago" }
    else -> (seconds / 3600).let { if (it == 1L) "1 hour ago" else "$it hours ago" }
}

fun setupRowText(paired: Boolean): String =
    if (paired) "Change its Wi-Fi or shop details, or pair it again" else "Pair your terminal with one code"

private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

fun feedbackRowText(last: SubmissionRecord?, zone: ZoneId = ZoneId.systemDefault()): String =
    if (last == null) "Not sent yet. Tell the team how the terminal worked for you"
    else "Sent on ${DAY.format(Instant.ofEpochSecond(last.submittedAt).atZone(zone))}. You can send it again"

const val TERMINAL_NOT_PAIRED = "No terminal is paired yet. Pair one from Set-up on the Terminal screen."
const val PIN_OLD_STILL_WORKS = "Until then the terminal keeps the PIN it had."

/**
 * What "waiting" means right now, for a PIN or logo the terminal has not collected yet. [tone] is the Terminal
 * screen's headline tone ([hubHeadline]): GOOD = connected, PROBLEM = not responding.
 */
fun waitingForTerminalText(paired: Boolean, hasLan: Boolean, tone: HubTone): String = when {
    !paired -> TERMINAL_NOT_PAIRED
    !hasLan -> "Waiting for the terminal. This phone is not on Wi-Fi, so the terminal cannot reach it."
    tone == HubTone.GOOD ->
        "Waiting for the terminal. It collects this within about a minute while it shows its home screen, not during a sale."
    tone == HubTone.PROBLEM ->
        "Waiting for the terminal. It is off or not on the Wi-Fi, and will collect this when it is back."
    else -> "Waiting for the terminal. It collects this the next time it checks in."
}

/** The Terminal PIN screen's status line; [waiting] is [waitingForTerminalText]. */
fun pinStatusLine(status: OwnerPinStatus?, waiting: String, zone: ZoneId = ZoneId.systemDefault()): String = when (status) {
    OwnerPinStatus.Waiting -> "$waiting $PIN_OLD_STILL_WORKS"
    OwnerPinStatus.NotOnTerminal -> TERMINAL_NOT_PAIRED
    else -> ownerPinStatusText(status, zone)
}

/** The Terminal logo screen's status line; [waiting] is [waitingForTerminalText]. */
fun logoStatusLine(
    status: LogoStatus?, nothingPublished: Boolean, waiting: String, zone: ZoneId = ZoneId.systemDefault(),
): String = when (status) {
    LogoStatus.Waiting -> waiting
    else -> logoStatusText(status, zone, nothingPublished)
}

/** The Terminal screen's logo row. Announced "none" and still waiting is a removal the terminal has not collected. */
fun logoRowText(status: LogoStatus?, published: Boolean): String = when {
    status == LogoStatus.NotSent -> "Not sent. Put your logo on the terminal's screen and receipts"
    !published && status == LogoStatus.Waiting -> "Removing it from the terminal…"
    else -> logoStatusText(status, nothingPublished = !published)
}
