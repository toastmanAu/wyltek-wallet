package com.wyltek.wallet.ui.screens

import android.Manifest
import android.app.Activity
import android.app.Application
import android.util.Log
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.wyltek.wallet.core.model.NetworkType
import com.wyltek.wallet.data.WalletUiState
import com.wyltek.wallet.data.WalletViewModel
import com.wyltek.wallet.feedback.FeedbackStore
import com.wyltek.wallet.feedback.SecureKeyValueBlobs
import com.wyltek.wallet.onboarding.AppOnboardingPorts
import com.wyltek.wallet.onboarding.FIELD_BUSINESS_NAME
import com.wyltek.wallet.onboarding.FIELD_LOCATION
import com.wyltek.wallet.onboarding.FIELD_NAME
import com.wyltek.wallet.onboarding.OnboardingUiState
import com.wyltek.wallet.onboarding.OnboardingViewModel
import com.wyltek.wallet.onboarding.SharedPrefsWizardFlags
import com.wyltek.wallet.onboarding.WizardEntry
import com.wyltek.wallet.ownerpin.OPIN_CHANGE_IN_SETTINGS
import com.wyltek.wallet.ownerpin.PinReveal
import com.wyltek.wallet.ownerpin.decidePinReveal
import com.wyltek.wallet.ownerpin.ownerPinProblem
import com.wyltek.wallet.ui.security.SecureWindowEffect
import com.wyltek.wallet.ui.security.rememberBiometricAuth
import com.wyltek.wallet.ui.security.findActivity
import com.wyltek.wallet.WyltekWalletApp
import com.wyltek.wallet.onboarding.WizardStep
import com.wyltek.wallet.onboarding.WifiChoice
import com.wyltek.wallet.onboarding.WifiScanner
import com.wyltek.wallet.onboarding.PAIR_AGAIN_WARNING
import com.wyltek.wallet.onboarding.PAIR_HINTS
import com.wyltek.wallet.onboarding.PAIR_SLOW_NOTE
import com.wyltek.wallet.onboarding.PAIR_SLOW_SECONDS
import com.wyltek.wallet.onboarding.pairWaitCounts
import com.wyltek.wallet.onboarding.wifiMismatchNote
import com.wyltek.wallet.onboarding.manualEntryOffered
import com.wyltek.wallet.onboarding.preselectedSsid
import com.wyltek.wallet.onboarding.selectJoinableNetworks
import com.wyltek.wallet.onboarding.signalBars
import com.wyltek.wallet.onboarding.groupsOfFour
import com.wyltek.wallet.onboarding.pendingBelongsToMode
import com.wyltek.wallet.ui.components.QrCodeImage
import com.wyltek.wallet.ui.theme.*

private fun merchantPhrasePending(w: WalletUiState): Boolean =
    w.pendingMnemonic != null && pendingBelongsToMode(true, w.pendingWalletNetwork, w.pendingWalletType, merchantMode = true)

/**
 * The merchant setup wizard. A thin host: every decision is in [OnboardingViewModel]. Secrets (pairing key,
 * Wi-Fi password, the codes) live only in that view model's memory; nothing here uses rememberSaveable.
 */
@Composable
fun OnboardingScreen(
    entry: WizardEntry,
    walletViewModel: WalletViewModel,
    onExit: () -> Unit,
) {
    val app = LocalContext.current.applicationContext as Application
    val vm: OnboardingViewModel = viewModel(
        factory = viewModelFactory {
            initializer {
                OnboardingViewModel(
                    store = FeedbackStore(SecureKeyValueBlobs(app)),
                    ports = AppOnboardingPorts(app, walletViewModel::readMainnetTip),
                    flags = SharedPrefsWizardFlags(app),
                    ownerPin = (app as WyltekWalletApp).ownerPinStore,
                    log = { Log.w("Onboarding", it) },
                )
            }
        }
    )
    val s by vm.state.collectAsState()
    val w by walletViewModel.uiState.collectAsState()

    LaunchedEffect(Unit) {
        val ws = walletViewModel.uiState.value
        vm.start(entry, ws.currentAccount, ws.accounts, merchantPhrasePending(ws))
    }
    LaunchedEffect(w.accounts, w.isLoading, w.error) { vm.onWalletState(w.accounts, w.isLoading, w.error) }
    // The phone's chain reads follow the app-wide network; a shop wallet is on the main network.
    LaunchedEffect(s.address) {
        if (s.address != null && walletViewModel.uiState.value.currentNetwork != NetworkType.MAINNET) {
            walletViewModel.switchNetwork(NetworkType.MAINNET)
        }
    }
    // Once the wallet exists, the phrase leaves memory.
    LaunchedEffect(s.step) {
        if (s.step == WizardStep.DETAILS && walletViewModel.uiState.value.createdMnemonic != null) {
            walletViewModel.clearCreatedMnemonic()
        }
    }

    val exit: () -> Unit = { vm.finish(); onExit() }
    val back: () -> Unit = { if (!vm.back()) exit() }
    BackHandler(onBack = back)

    if (!s.started) return
    when (s.step) {
        WizardStep.WELCOME -> WelcomeStep(
            onSetUp = vm::beginSetup,
            onJustWallet = { vm.justTheWallet(); onExit() },
        )
        WizardStep.CREATE_WALLET -> Column(Modifier.fillMaxSize()) {
            s.accountNote?.let { NoteCard(it, WarningOrange) }
            s.error?.let { NoteCard(it, ErrorRed) }
            Box(Modifier.weight(1f)) {
                WalletCreateScreen(onBack = back, onVerify = vm::showVerify, viewModel = walletViewModel, merchantMode = true)
            }
        }
        WizardStep.VERIFY_PHRASE -> when {
            s.creating && s.creationStalled -> Column(
                Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                s.error?.let { Text(it, color = WarningOrange, textAlign = TextAlign.Center) }
                Spacer(Modifier.height(16.dp))
                OutlinedButton(onClick = back) { Text("Back", color = TextPrimary) }
            }
            s.creating -> CenteredProgress("Creating your shop wallet…")
            !merchantPhrasePending(w) -> LaunchedEffect(Unit) {
                // Never verify a phrase from another mode; no phrase at all means back to create.
                if (w.pendingMnemonic != null) walletViewModel.discardPendingCreation()
                back()
            }
            else -> MnemonicVerifyScreen(
                viewModel = walletViewModel,
                onVerified = {
                    val ws = walletViewModel.uiState.value
                    vm.phraseVerified(ws.accounts.map { it.id }.toSet())
                    // confirmWalletCreation returns silently without these; then nothing is being created.
                    if (ws.pendingMnemonic == null || ws.pendingWalletName == null || ws.pendingWalletType == null) {
                        vm.creationNotStarted()
                    } else {
                        walletViewModel.clearError()
                        walletViewModel.confirmWalletCreation()
                    }
                },
                onBack = back,
            )
        }
        WizardStep.DETAILS -> DetailsStep(s, onEdit = vm::editDetails, onSave = vm::saveDetails, onClose = exit)
        WizardStep.WIFI -> WifiStep(s, onEdit = vm::editWifi, onContinue = vm::submitWifi, onBack = back)
        WizardStep.OWNER_PIN -> OwnerPinStep(s, onKeep = vm::keepOwnerPin, onUnlocked = vm::ownerPinUnlocked, onSubmit = vm::submitOwnerPin, onBack = back)
        WizardStep.PAIR -> PairStep(s, vm = vm, onBack = back)
        WizardStep.DONE -> DoneStep(s, onFinish = exit)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StepScaffold(
    title: String,
    onBack: (() -> Unit)?,
    page: Color? = null,
    backLabel: String = "Back",
    content: @Composable ColumnScope.() -> Unit,
) {
    Scaffold(
        containerColor = page ?: MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(title, color = if (page != null) QrInk else Color.Unspecified) },
                navigationIcon = {
                    if (onBack != null) TextButton(onClick = onBack) { Text(backLabel, color = if (page != null) QrLink else NeonCyan) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = page ?: DarkSurface)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(STEP_PADDING),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            content = content,
        )
    }
}

private val STEP_PADDING = 16.dp

/** Text colours for the white page the pairing code is shown on. */
private val QrInk = Color(0xFF111111)
private val QrSoft = Color(0xFF444444)
private val QrLink = Color(0xFF00606E)

/** Lets a child ignore the step's side padding, so the pairing code runs edge to edge (largest whole-pixel modules). */
private fun Modifier.bleed(side: Dp): Modifier = layout { measurable, constraints ->
    val extra = side.roundToPx() * 2
    val placeable = measurable.measure(constraints.copy(minWidth = constraints.minWidth + extra, maxWidth = constraints.maxWidth + extra))
    layout(placeable.width - extra, placeable.height) { placeable.place(-extra / 2, 0) }
}

@Composable
private fun NoteCard(text: String, color: Color) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = color.copy(alpha = 0.1f))
    ) {
        Text(text, modifier = Modifier.padding(12.dp), color = color, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun CenteredProgress(text: String) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator(color = NeonCyan)
        Spacer(Modifier.height(16.dp))
        Text(text, color = TextSecondary, textAlign = TextAlign.Center)
    }
}

@Composable
private fun WelcomeStep(onSetUp: () -> Unit, onJustWallet: () -> Unit) {
    StepScaffold(title = "Welcome", onBack = null) {
        Text("Set up your shop terminal", style = MaterialTheme.typography.headlineSmall, color = TextPrimary)
        Text(
            "This creates a wallet for your shop on the CKB main network, saves your shop details, " +
                "and pairs your Blackbox terminal with this phone. It takes about five minutes.",
            style = MaterialTheme.typography.bodyMedium, color = TextSecondary
        )
        Spacer(Modifier.height(8.dp))
        Button(onClick = onSetUp, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = NeonCyan)) {
            Text("Set up a terminal", color = DarkBackground)
        }
        OutlinedButton(onClick = onJustWallet, modifier = Modifier.fillMaxWidth()) {
            Text("Just the wallet", color = TextPrimary)
        }
    }
}

@Composable
private fun WizardField(label: String, value: String, error: String?, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        isError = error != null,
        supportingText = error?.let { { Text(it, color = ErrorRed) } },
        modifier = Modifier.fillMaxWidth(),
        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = NeonCyan, unfocusedBorderColor = CardBorder)
    )
}

@Composable
private fun DetailsStep(s: OnboardingUiState, onEdit: (String, String, String) -> Unit, onSave: () -> Unit, onClose: () -> Unit) {
    val d = s.details
    // No Back into wallet creation from here: the only way out is closing the wizard.
    StepScaffold(title = "Shop details", onBack = onClose, backLabel = "Close") {
        Text("The terminal shows these on its screen and receipts.", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
        s.addressChangeNote?.let { Text(it, color = WarningOrange, style = MaterialTheme.typography.bodyMedium) }
        WizardField("Your name", d.name, s.detailsErrors[FIELD_NAME]) { onEdit(it, d.businessName, d.location) }
        WizardField("Business name", d.businessName, s.detailsErrors[FIELD_BUSINESS_NAME]) { onEdit(d.name, it, d.location) }
        WizardField("Location (town or area)", d.location, s.detailsErrors[FIELD_LOCATION]) { onEdit(d.name, d.businessName, it) }
        s.address?.let {
            Text("Receiving address", style = MaterialTheme.typography.labelLarge, color = TextSecondary)
            Text(groupsOfFour(it), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = TextPrimary)
        }
        s.error?.let { Text(it, color = ErrorRed, style = MaterialTheme.typography.bodySmall) }
        Button(onClick = onSave, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = NeonCyan)) {
            Text("Continue", color = DarkBackground)
        }
    }
}

/** Rows of nearby networks the terminal can join, with "Enter network name" as the last row and the fallback. */
@Composable
private fun WifiNetworkPicker(ssid: String, onPick: (String) -> Unit) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(WifiScanner.hasPermission(context)) }
    var choices by remember { mutableStateOf<List<WifiChoice>>(emptyList()) }
    var manual by remember { mutableStateOf(false) }
    var preselected by remember { mutableStateOf(false) }
    val locationOk = WifiScanner.locationServicesOk(context)
    fun refresh(scan: Boolean) {
        if (scan) WifiScanner.requestScan(context) // false = throttled; the cached results below still show
        // null = Android refused the read: show the permission prompt, never an empty "nothing found" list.
        val rows = WifiScanner.results(context) ?: run { granted = false; return }
        val list = selectJoinableNetworks(rows)
        choices = list
        if (!preselected && ssid.isEmpty()) {
            preselected = true
            preselectedSsid(list, WifiScanner.currentSsid(context))?.let(onPick)
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = WifiScanner.hasPermission(context) // "approximate only" leaves fine location off: still not granted
        if (granted) refresh(scan = true)
    }
    // Ask once on arrival; a refusal leaves the manual field and an "Allow" button.
    var asked by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!granted && !asked) { asked = true; launcher.launch(WifiScanner.permissionsToRequest()) }
    }
    LaunchedEffect(granted) { if (granted) refresh(scan = true) }
    // startScan() finishes in the background: re-read the list when Android says fresh results are in.
    DisposableEffect(granted) {
        if (!granted) return@DisposableEffect onDispose {}
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: android.content.Intent) { refresh(scan = false) }
        }
        ContextCompat.registerReceiver(
            context, receiver, android.content.IntentFilter(android.net.wifi.WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose { context.unregisterReceiver(receiver) }
    }

    if (!granted || !locationOk) {
        Text(
            if (!granted) "Android only lists nearby Wi-Fi networks to apps with precise location access. Blackbox does not use your location. You can also type the name."
            else "Turn on location services to list the Wi-Fi networks near you (Android needs it to scan). You can also type the name.",
            style = MaterialTheme.typography.bodyMedium, color = TextSecondary
        )
        if (!granted) TextButton(onClick = { launcher.launch(WifiScanner.permissionsToRequest()) }) { Text("Allow", color = NeonCyan) }
        WizardField("Network name", ssid, null) { onPick(it) }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Networks near you (2.4 GHz)", style = MaterialTheme.typography.labelLarge, color = TextSecondary, modifier = Modifier.weight(1f))
            TextButton(onClick = { refresh(scan = true) }) { Text("Scan again", color = NeonCyan) }
        }
        choices.forEach { c ->
            val selected = !manual && c.ssid == ssid
            Row(
                Modifier.fillMaxWidth().clickable { manual = false; onPick(c.ssid) }
                    .background(if (selected) DarkSurface else Color.Transparent).padding(vertical = 12.dp, horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(c.ssid, color = if (selected) NeonCyan else TextPrimary, modifier = Modifier.weight(1f))
                if (c.secured) Icon(Icons.Filled.Lock, contentDescription = "Secured", tint = TextSecondary, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text("▂▄▆█".take(signalBars(c.level)).padEnd(4, '·'), color = TextSecondary, fontFamily = FontFamily.Monospace)
            }
        }
        if (manualEntryOffered(choices)) {
            Text("No joinable 2.4 GHz networks found. Scan again or type the name.", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        }
        Row(
            Modifier.fillMaxWidth().clickable { manual = true }.padding(vertical = 12.dp, horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) { Text("Enter network name", color = if (manual) NeonCyan else TextPrimary) }
        if (manual || manualEntryOffered(choices)) WizardField("Network name", ssid, null) { onPick(it) }
    }
}

@Composable
private fun WifiStep(s: OnboardingUiState, onEdit: (String, String) -> Unit, onContinue: () -> Unit, onBack: () -> Unit) {
    SecureWindowEffect() // the Show toggle puts the password on screen
    val context = LocalContext.current
    var showPassword by remember { mutableStateOf(false) }
    // Approval requests for refunds arrive as notifications, as on the Agent screen; continue either way.
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { onContinue() }
    StepScaffold(title = "Shop Wi-Fi", onBack = onBack) {
        Text(
            "The terminal joins this network to reach this phone. The password stays on this phone only until the terminal is paired.",
            style = MaterialTheme.typography.bodyMedium, color = TextSecondary
        )
        if (s.alreadyPaired) Text(PAIR_AGAIN_WARNING, style = MaterialTheme.typography.bodyMedium, color = WarningOrange)
        WifiNetworkPicker(ssid = s.wifi.ssid, onPick = { onEdit(it, s.wifi.password) })
        // Read again whenever the choice changes; null (not on Wi-Fi, or not readable) shows nothing.
        val phoneSsid = remember(s.wifi.ssid) { WifiScanner.currentSsid(context) }
        wifiMismatchNote(s.wifi.ssid, phoneSsid)?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = WarningOrange)
        }
        OutlinedTextField(
            value = s.wifi.password,
            onValueChange = { onEdit(s.wifi.ssid, it) },
            label = { Text("Password (empty for an open network)") },
            singleLine = true,
            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            trailingIcon = { TextButton(onClick = { showPassword = !showPassword }) { Text(if (showPassword) "Hide" else "Show") } },
            modifier = Modifier.fillMaxWidth(),
            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = NeonCyan, unfocusedBorderColor = CardBorder)
        )
        s.wifiError?.let { Text(it, color = ErrorRed, style = MaterialTheme.typography.bodySmall) }
        Button(
            onClick = {
                val needsAsk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                if (needsAsk) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) else onContinue()
            },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = NeonCyan)
        ) {
            Text("Continue", color = DarkBackground)
        }
    }
}

/**
 * The terminal PIN. The typed digits live only in this composable's memory (plain remember: never saved with the
 * instance state, never in the view model's state), are hidden, and are cleared as soon as they are handed over.
 * Replacing a stored PIN, or a stored value that cannot be read, first needs the same biometric or screen-lock check as
 * the Terminal PIN screen; a first PIN and "Keep it" need none. The view model refuses a replace without that check.
 */
@Composable
private fun OwnerPinStep(
    s: OnboardingUiState,
    onKeep: () -> Unit,
    onUnlocked: (PinReveal) -> Unit,
    onSubmit: (String, String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val biometric = rememberBiometricAuth()
    var pin by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    fun unlock() {
        biometric.authenticate(title = "Terminal PIN", subtitle = "Confirm it is you to change the PIN") { result ->
            val secure = (context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isDeviceSecure ?: true
            onUnlocked(decidePinReveal(result, secure))
        }
    }
    StepScaffold(title = "Choose a terminal PIN", onBack = onBack) {
        when {
            // A paired terminal keeps the PIN it knows; the view model refuses a change here as well.
            s.ownerPinChangeInSettings -> {
                Text("This Vault already has a terminal PIN", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                Text(OPIN_CHANGE_IN_SETTINGS, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                Button(onClick = onKeep, enabled = !s.busy, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = NeonCyan)) {
                    Text("Keep it", color = DarkBackground)
                }
            }
            s.ownerPinLocked && s.ownerPinExists -> {
                Text("This Vault already has a terminal PIN", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                Text(
                    "The terminal asks for it before its settings open. Keep it, or choose a new one.",
                    style = MaterialTheme.typography.bodyMedium, color = TextSecondary
                )
                Button(onClick = onKeep, enabled = !s.busy, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = NeonCyan)) {
                    Text("Keep it", color = DarkBackground)
                }
                OutlinedButton(onClick = { unlock() }, enabled = !s.busy, modifier = Modifier.fillMaxWidth()) {
                    Text("Choose a new one", color = TextPrimary)
                }
            }
            s.ownerPinLocked -> {
                Text("The saved PIN cannot be read", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                Text(
                    "Confirm it is you, then choose a new one.",
                    style = MaterialTheme.typography.bodyMedium, color = TextSecondary
                )
                Button(onClick = { unlock() }, enabled = !s.busy, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = NeonCyan)) {
                    Text("Choose a new one", color = DarkBackground)
                }
            }
            else -> {
                Text(
                    "The terminal asks for this 6-digit PIN before its settings open. Sales never need it.",
                    style = MaterialTheme.typography.bodyMedium, color = TextSecondary
                )
                val problem = ownerPinProblem(pin, repeat)
                // Say what is wrong with a field only once something has been typed into it.
                val pinError = if (pin.isNotEmpty()) ownerPinProblem(pin, pin) else null
                val repeatError = if (repeat.isNotEmpty() && pinError == null) problem else null
                OwnerPinField("PIN", pin, pinError) { pin = it.filter(Char::isDigit).take(6) }
                OwnerPinField("Repeat the PIN", repeat, repeatError) { repeat = it.filter(Char::isDigit).take(6) }
                Button(
                    onClick = {
                        val a = pin
                        val b = repeat
                        pin = ""
                        repeat = ""
                        onSubmit(a, b)
                    },
                    enabled = problem == null && !s.busy,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = NeonCyan)
                ) {
                    Text("Continue", color = DarkBackground)
                }
            }
        }
        s.ownerPinError?.let { Text(it, color = ErrorRed, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun OwnerPinField(label: String, value: String, error: String?, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        isError = error != null,
        supportingText = error?.let { { Text(it, color = ErrorRed) } },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = NeonCyan, unfocusedBorderColor = CardBorder)
    )
}

/**
 * While the Pair step is composed (combined code and both split codes): screen kept on, and FLAG_SECURE so
 * screenshots and the recent-apps thumbnail cannot capture the Wi-Fi password or pairing key. Both are restored
 * when it leaves. Brightness is left to the user: forced full brightness read worst on the bench (2026-11-20).
 */
@Composable
private fun PairWindowEffects() {
    val activity = LocalContext.current.findActivity() ?: return
    DisposableEffect(activity) {
        val window = activity.window
        val hadKeepOn = (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        val hadSecure = (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            if (!hadKeepOn) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (!hadSecure) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}

@Composable
private fun PairStep(s: OnboardingUiState, vm: OnboardingViewModel, onBack: () -> Unit) {
    PairWindowEffects()
    var trouble by remember { mutableStateOf(false) }
    // Counted from when this code went on show; a new code (Back, then Continue) starts the wait again.
    val counting = pairWaitCounts(s.qr != null, s.splitQr, s.splitPage)
    var slow by remember(s.qr) { mutableStateOf(false) }
    LaunchedEffect(s.qr, counting) {
        if (counting) { kotlinx.coroutines.delay(PAIR_SLOW_SECONDS * 1000); slow = true }
    }
    // A code on show turns the whole page white: on the dark page the scanner exposed for the dark surround and the
    // fine modules washed out (bench 2026-11-20: white page read first pass, dark page needed several).
    StepScaffold(title = "Pair the terminal", onBack = onBack, page = if (s.qr != null) Color.White else null) {
        val qr = s.qr
        when {
            qr != null -> {
                val content = when {
                    !s.splitQr -> qr.combined
                    s.splitPage == 0 -> qr.wifiOnly
                    else -> qr.pairingOnly
                }
                if (s.splitQr) {
                    Text(
                        if (s.splitPage == 0) "Code 1 of 2: Wi-Fi. Scan it on the terminal, then tap Next."
                        else "Code 2 of 2: pairing. Scan it on the terminal.",
                        style = MaterialTheme.typography.titleSmall, color = QrInk
                    )
                } else {
                    Text("Hold this code up to the terminal's scanner.", style = MaterialTheme.typography.titleSmall, color = QrInk)
                }
                Box(Modifier.bleed(STEP_PADDING).fillMaxWidth().background(Color.White), contentAlignment = Alignment.Center) {
                    QrCodeImage(content = content, modifier = Modifier.fillMaxWidth().aspectRatio(1f))
                }
                if (!s.splitQr || s.splitPage == 0) {
                    Text("Wi-Fi: ${s.wifi.ssid}", style = MaterialTheme.typography.bodyMedium, color = QrInk)
                }
                if (s.splitQr) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (s.splitPage == 0) {
                            Button(onClick = vm::nextSplitQr, colors = ButtonDefaults.buttonColors(containerColor = NeonCyan)) {
                                Text("Next", color = DarkBackground)
                            }
                        }
                        if (s.combinedOffered) {
                            TextButton(onClick = vm::showCombinedQr) { Text("Back to a single code", color = QrLink) }
                        }
                    }
                } else {
                    TextButton(onClick = vm::showSplitQr) { Text("Code won't scan?", color = QrLink) }
                }
                s.address?.let {
                    Text(groupsOfFour(it), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium, color = QrInk)
                }
                Text(
                    "Check this address matches the one the terminal shows, then tap Confirm on the terminal.",
                    style = MaterialTheme.typography.bodyMedium, color = QrSoft
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), color = QrLink, strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Waiting for the terminal…", style = MaterialTheme.typography.bodySmall, color = QrSoft)
                }
                if (slow) Text(PAIR_SLOW_NOTE, style = MaterialTheme.typography.bodyMedium, color = QrInk)
                else TextButton(onClick = { trouble = !trouble }) { Text("Having trouble?", color = QrLink) }
                if (slow || trouble) {
                    PAIR_HINTS.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = QrSoft) }
                }
            }
            s.error != null -> {
                Text(s.error, color = ErrorRed, style = MaterialTheme.typography.bodyMedium)
                Button(onClick = vm::retryPair, colors = ButtonDefaults.buttonColors(containerColor = NeonCyan)) {
                    Text("Try again", color = DarkBackground)
                }
            }
            else -> CenteredProgress("Preparing the pairing code…")
        }
    }
}

@Composable
private fun DoneStep(s: OnboardingUiState, onFinish: () -> Unit) {
    StepScaffold(title = "Done", onBack = null) {
        Text("Terminal ready", style = MaterialTheme.typography.headlineSmall, color = SuccessGreen)
        s.doneNote?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = TextPrimary) }
        s.terminalLabel?.let { Text("Terminal: ${it.ifBlank { "(no name)" }}", color = TextPrimary) }
        s.terminalFw?.let { Text("Firmware: $it", color = TextSecondary, style = MaterialTheme.typography.bodySmall) }
        Text(
            "Refunds and sweeps the terminal asks for will appear on this phone for you to approve.",
            style = MaterialTheme.typography.bodyMedium, color = TextSecondary
        )
        Button(onClick = onFinish, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = SuccessGreen)) {
            Text("Finish", color = DarkBackground)
        }
    }
}
