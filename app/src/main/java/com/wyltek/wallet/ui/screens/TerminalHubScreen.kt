package com.wyltek.wallet.ui.screens

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Feedback
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PointOfSale
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.wyltek.wallet.WyltekWalletApp
import com.wyltek.wallet.agent.service.AgentGatewayService
import com.wyltek.wallet.feedback.FeedbackStore
import com.wyltek.wallet.feedback.SecureKeyValueBlobs
import com.wyltek.wallet.feedback.SubmissionRecord
import com.wyltek.wallet.logo.LogoStatus
import com.wyltek.wallet.logo.logoStatusText
import com.wyltek.wallet.ownerpin.OwnerPinStatus
import com.wyltek.wallet.ownerpin.ownerPinStatusText
import com.wyltek.wallet.terminal.HubHeadline
import com.wyltek.wallet.terminal.Reach
import com.wyltek.wallet.terminal.probeTarget
import com.wyltek.wallet.terminal.TerminalContact
import com.wyltek.wallet.terminal.feedbackRowText
import com.wyltek.wallet.terminal.hubHeadline
import com.wyltek.wallet.terminal.headlineClock
import com.wyltek.wallet.terminal.logoRowText
import com.wyltek.wallet.terminal.HubTone
import com.wyltek.wallet.terminal.ProbeTrack
import com.wyltek.wallet.terminal.TerminalSighting
import com.wyltek.wallet.agent.server.LanAddress
import android.os.SystemClock
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import com.wyltek.wallet.terminal.setupRowText
import com.wyltek.wallet.terminal.waitingForTerminalText
import com.wyltek.wallet.ui.theme.CardBackground
import com.wyltek.wallet.ui.theme.DarkSurface
import com.wyltek.wallet.ui.theme.DarkSurfaceVariant
import com.wyltek.wallet.ui.theme.ErrorRed
import com.wyltek.wallet.ui.theme.NeonCyan
import com.wyltek.wallet.ui.theme.SuccessGreen
import com.wyltek.wallet.ui.theme.TextPrimary
import com.wyltek.wallet.ui.theme.TextSecondary
import com.wyltek.wallet.ui.theme.WarningOrange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val HUB_REFRESH_MS = 3_000L
private const val PROBE_TIMEOUT_MS = 1_500

/** What the stores say about the terminal, read together off the main thread. */
private data class HubSnapshot(
    val paired: Boolean = false,
    /** The id (not the key) of the pairing key the terminal holds: whose check-ins count. */
    val tokenId: String? = null,
    val linkUpSeconds: Long? = null,
    val shopName: String? = null,
    val pin: OwnerPinStatus? = null,
    val logo: LogoStatus? = null,
    val logoPublished: Boolean = false,
    val lastFeedback: SubmissionRecord? = null,
    val gatewayRunning: Boolean = false,
    val hasLan: Boolean = false,
    val nowUnix: Long = System.currentTimeMillis() / 1000,
    val reach: Reach = Reach.UNKNOWN,
)

private suspend fun readHub(app: Context, store: FeedbackStore): HubSnapshot = withContext(Dispatchers.IO) {
    val now = System.currentTimeMillis() / 1000
    try {
        val wallet = app as WyltekWalletApp
        val tokenId = store.pairingTokenId()
        HubSnapshot(
            paired = tokenId != null,
            tokenId = tokenId,
            shopName = store.profile()?.business_name?.takeIf { it.isNotBlank() },
            pin = wallet.ownerPinStore.status(tokenId, now),
            logo = wallet.logoStore.status(tokenId),
            logoPublished = wallet.logoStore.hasAnnouncedLogo(),
            lastFeedback = store.lastSubmission(),
            gatewayRunning = AgentGatewayService.isRunning(),
            hasLan = AgentGatewayService.hasBindAddress(),
            nowUnix = now,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        // An unreadable store shows as "no terminal": the rows still open their screens, which report their own errors.
        HubSnapshot(nowUnix = now)
    }
}

/**
 * Is the terminal on the Wi-Fi right now? An echo to its last address: a powered terminal answers (or refuses) within
 * milliseconds, a switched-off one does neither. This is what lets the screen say "not responding" in seconds instead
 * of waiting out missed 30-second check-ins, and what tells a sale in progress from a terminal that is off.
 */
private suspend fun lookFor(ip: String?): Boolean = withContext(Dispatchers.IO) {
    val bytes = probeTarget(ip) ?: return@withContext false
    try { java.net.InetAddress.getByAddress(bytes).isReachable(PROBE_TIMEOUT_MS) } catch (_: java.io.IOException) { false }
}

/**
 * The one reader behind every screen that shows the terminal's state. It runs only while one of them is on screen
 * (and for a few seconds after, so moving between them does not restart it), builds the encrypted store once, and
 * keeps the run of looks across screens, so opening a screen cannot forget that the terminal answered before.
 */
private object HubMonitor {
    private const val STOP_AFTER_MS = 5_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var shared: StateFlow<HubSnapshot?>? = null

    // Touched only from the one running loop.
    private var store: FeedbackStore? = null
    private var track = ProbeTrack()
    private var lastBind: String? = null
    private var linkUpSinceMs: Long? = null

    fun snapshots(app: Context): StateFlow<HubSnapshot?> = shared ?: synchronized(this) {
        shared ?: flow {
            while (true) {
                emit(readOnce(app))
                delay(HUB_REFRESH_MS)
            }
        }.stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS, replayExpirationMillis = 0), null).also { shared = it }
    }

    private suspend fun readOnce(app: Context): HubSnapshot {
        val blobs = store ?: withContext(Dispatchers.IO) { FeedbackStore(SecureKeyValueBlobs(app)) }.also { store = it }
        val snap = readHub(app, blobs)
        // The phone moved to another network: the terminal's old address there is some other device.
        val bind = withContext(Dispatchers.IO) { try { LanAddress.bindAddress() } catch (_: Exception) { null } }
        if (bind != null) {
            if (lastBind != null && bind != lastBind) TerminalContact.forget()
            lastBind = bind
        }
        val nowMs = SystemClock.elapsedRealtime()
        val up = snap.paired && snap.gatewayRunning && snap.hasLan
        val since = if (up) (linkUpSinceMs ?: nowMs) else null
        linkUpSinceMs = since
        val ip = if (snap.paired && snap.hasLan) TerminalContact.contactFor(snap.tokenId)?.ip else null
        track = track.next(ip.takeIf { probeTarget(it) != null }, lookFor(ip))
        return snap.copy(
            reach = track.reach(),
            nowUnix = System.currentTimeMillis() / 1000,
            linkUpSeconds = since?.let { (nowMs - it) / 1000 },
        )
    }
}

/** The shared reading, collected only while this screen is started: nothing runs once the app is in the background. */
@Composable
private fun rememberHub(): State<HubSnapshot?> {
    val app = LocalContext.current.applicationContext
    return HubMonitor.snapshots(app).collectAsStateWithLifecycle()
}

@Composable
private fun rememberSighting(): State<TerminalSighting?> = TerminalContact.sighting.collectAsStateWithLifecycle()

/**
 * [waitingForTerminalText] for the PIN and logo screens, from the same reading as the Terminal screen. A State, so
 * those screens redraw only when the sentence changes, not on every read. Before the first read: the general wording.
 */
@Composable
fun rememberWaitingForTerminalText(): State<String> {
    val snap = rememberHub()
    val sighting = rememberSighting()
    return remember(snap, sighting) {
        derivedStateOf {
            val s = snap.value
            if (s == null) waitingForTerminalText(paired = true, hasLan = true, tone = HubTone.WAITING)
            else waitingForTerminalText(s.paired, s.hasLan, headlineFor(s, sighting.value).tone)
        }
    }
}

private fun headlineFor(snap: HubSnapshot, sighting: TerminalSighting?): HubHeadline {
    // Only the terminal paired now counts; an earlier pairing's check-in is not this terminal.
    val lastHeard = sighting?.takeIf { snap.tokenId != null && it.tokenId == snap.tokenId }?.unix
    return hubHeadline(
        snap.paired, snap.gatewayRunning, snap.hasLan, lastHeard, headlineClock(snap.nowUnix, lastHeard), snap.reach,
        snap.linkUpSeconds,
    )
}

private fun toneColor(tone: HubTone): Color = when (tone) {
    HubTone.GOOD -> SuccessGreen
    HubTone.WAITING -> WarningOrange
    HubTone.PROBLEM -> ErrorRed
    HubTone.NONE -> TextSecondary
}

@Composable
private fun StatusDot(tone: HubTone) {
    Box(Modifier.size(12.dp).clip(CircleShape).background(toneColor(tone)))
}

/** The terminal's status in one line, on Home. Opens the Terminal screen. */
@Composable
fun TerminalHomeCard(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val snap by rememberHub()
    val sighting by rememberSighting()
    val s = snap ?: return
    val headline = headlineFor(s, sighting)
    Card(
        modifier = modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onOpen),
        colors = CardDefaults.cardColors(containerColor = CardBackground),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StatusDot(headline.tone)
            Column(Modifier.weight(1f)) {
                Text(headline.title, style = MaterialTheme.typography.titleSmall, color = TextPrimary)
                Text(
                    if (s.paired) "Terminal PIN, logo, set-up and feedback" else "Tap to set up your Blackbox terminal",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                )
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = TextSecondary)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalHubScreen(
    onSetup: () -> Unit,
    onPin: () -> Unit,
    onLogo: () -> Unit,
    onFeedback: () -> Unit,
) {
    val snap by rememberHub()
    val sighting by rememberSighting()
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Terminal") },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = DarkSurface),
        )
        val s = snap ?: return@Column
        val headline = headlineFor(s, sighting)
        Column(
            modifier = Modifier.padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = CardBackground)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        StatusDot(headline.tone)
                        Text(headline.title, style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                    }
                    if (s.paired && s.shopName != null) {
                        Text(s.shopName, style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
                    }
                    Text(headline.detail, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                    if (!s.paired) {
                        Button(onClick = onSetup, modifier = Modifier.fillMaxWidth()) { Text("Set up terminal") }
                    }
                }
            }

            HubRow(Icons.Default.PointOfSale, if (s.paired) "Set-up" else "Set up terminal", setupRowText(s.paired), onSetup)
            HubRow(
                Icons.Default.Lock, "Terminal PIN",
                when (s.pin) {
                    OwnerPinStatus.NotSet -> "Not set. Anyone at the terminal can open its Settings"
                    else -> ownerPinStatusText(s.pin)
                },
                onPin,
                warn = s.pin == OwnerPinStatus.NotSet,
            )
            HubRow(Icons.Default.Image, "Terminal logo", logoRowText(s.logo, s.logoPublished), onLogo)
            HubRow(Icons.Default.Feedback, "Pilot feedback", feedbackRowText(s.lastFeedback), onFeedback)
        }
    }
}


@Composable
private fun HubRow(icon: ImageVector, title: String, status: String, onClick: () -> Unit, warn: Boolean = false) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(status, color = if (warn) WarningOrange else TextSecondary) },
        leadingContent = { Icon(icon, contentDescription = null, tint = NeonCyan) },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = TextSecondary) },
        modifier = Modifier.clip(MaterialTheme.shapes.medium).clickable(role = Role.Button, onClick = onClick),
        colors = ListItemDefaults.colors(containerColor = DarkSurfaceVariant),
    )
}
