package com.wyltek.wallet.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wyltek.wallet.ui.theme.*
import com.wyltek.wallet.data.WalletViewModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onSkins: () -> Unit = {},
    onPasskeys: () -> Unit = {},
    onWatchOnly: () -> Unit = {},
    onSecurity: () -> Unit = {},
    onRpcHealth: () -> Unit = {},
    onAgent: () -> Unit = {},
    onPrepaid: () -> Unit = {},
    onFeedback: () -> Unit = {},
    onSetupTerminal: () -> Unit = {},
    onTerminalPin: () -> Unit = {},
    onTerminalLogo: () -> Unit = {},
    terminalPinMissing: Boolean = false,
    viewModel: WalletViewModel
) {
    val uiState by viewModel.uiState.collectAsState()
    var showRpcDialog by remember { mutableStateOf(false) }
    var showNetworkDialog by remember { mutableStateOf(false) }
    var terminalNote by remember { mutableStateOf<String?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Settings") },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = DarkSurface)
        )

        Column(
            modifier = Modifier
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            SettingsSection(title = "Network") {
                SettingsItem(
                    icon = Icons.Default.Language,
                    title = "Network",
                    subtitle = uiState.currentNetwork.name,
                    onClick = { showNetworkDialog = true }
                )
                SettingsItem(
                    icon = Icons.Default.Cloud,
                    title = "RPC Provider",
                    subtitle = uiState.activeRpc ?: "Not configured",
                    onClick = { showRpcDialog = true }
                )
                SettingsItem(
                    icon = Icons.Default.MonitorHeart,
                    title = "RPC Health",
                    subtitle = "${uiState.rpcHealthStatuses.size} providers monitored",
                    onClick = onRpcHealth
                )
                SettingsItem(
                    icon = Icons.Default.Storage,
                    title = "Light Client",
                    subtitle = "Not running"
                )
                SettingsItem(
                    icon = Icons.Default.Sync,
                    title = "Tip Block",
                    subtitle = if (uiState.isConnected) "#${uiState.tipBlockNumber}" else "Disconnected"
                )
            }

            SettingsSection(title = "Security") {
                SettingsItem(
                    icon = Icons.Default.Security,
                    title = "StrongBox",
                    subtitle = if (uiState.securityInfo?.strongBoxEnabled == true) "Enabled" else "Disabled",
                    onClick = onSecurity
                )
                SettingsItem(
                    icon = Icons.Default.Lock,
                    title = "Biometric Lock",
                    subtitle = "Disabled"
                )
                SettingsItem(
                    icon = Icons.Default.Key,
                    title = "Passkeys & JoyID",
                    subtitle = "${uiState.passkeyCredentials.size} passkeys, ${uiState.joyIdAccounts.size} JoyID accounts",
                    onClick = onPasskeys
                )
            }

            SettingsSection(title = "Appearance") {
                SettingsItem(
                    icon = Icons.Default.Palette,
                    title = "Theme",
                    subtitle = uiState.currentTheme?.name ?: "Cyberpunk",
                    onClick = onSkins
                )
                SettingsItem(
                    icon = Icons.Default.Image,
                    title = "Custom Skin",
                    subtitle = "Default",
                    onClick = onSkins
                )
            }

            SettingsSection(title = "Advanced") {
                SettingsItem(
                    icon = Icons.Default.Visibility,
                    title = "Watch-Only Wallets",
                    subtitle = "${uiState.watchOnlyAccounts.size} accounts",
                    onClick = onWatchOnly
                )
                SettingsItem(
                    icon = Icons.Default.Info,
                    title = "About",
                    subtitle = "v0.1.0-dev"
                )
            }

            SettingsSection(title = "Agent") {
                SettingsItem(
                    icon = Icons.Default.SmartToy,
                    title = "Agent Gateway",
                    subtitle = "Tokens & server",
                    onClick = onAgent
                )
                SettingsItem(
                    icon = Icons.Default.CreditCard,
                    title = "Prepaid Cards (DEMO)",
                    subtitle = "NFC cards backed by testnet reserves",
                    onClick = onPrepaid
                )
            }

            SettingsSection(title = "Blackbox pilot") {
                SettingsItem(
                    icon = Icons.Default.PointOfSale,
                    title = "Set up terminal",
                    subtitle = "Pair a Blackbox terminal, or change its Wi-Fi and shop details",
                    onClick = onSetupTerminal
                )
                SettingsItem(
                    icon = Icons.Default.Lock,
                    title = "Terminal PIN",
                    subtitle = if (terminalPinMissing) "Set a PIN to protect the terminal's Settings"
                    else "Show or change the PIN that opens the terminal's Settings",
                    onClick = onTerminalPin
                )
                SettingsItem(
                    icon = Icons.Default.Image,
                    title = "Terminal logo",
                    subtitle = "Your logo on the terminal's screen and receipts",
                    onClick = onTerminalLogo
                )
                SettingsItem(
                    icon = Icons.Default.Feedback,
                    title = "Pilot feedback",
                    subtitle = "Tell the team how the terminal worked for you",
                    onClick = onFeedback
                )
            }
        }
    }

    if (showRpcDialog) {
        RpcSelectionDialog(
            currentRpc = uiState.activeRpc,
            onDismiss = { showRpcDialog = false },
            onSelect = { rpc ->
                viewModel.setActiveRpc(rpc)
                showRpcDialog = false
            }
        )
    }

    if (showNetworkDialog) {
        NetworkSelectionDialog(
            currentNetwork = uiState.currentNetwork,
            onDismiss = { showNetworkDialog = false },
            onSelect = { network ->
                val changed = network != uiState.currentNetwork
                showNetworkDialog = false
                if (!changed) viewModel.switchNetwork(network)
                else scope.launch {
                    // The terminal's testnet twin must exist BEFORE the switch, so the wallet and the terminal land on it.
                    val added = network == com.wyltek.wallet.core.model.NetworkType.TESTNET &&
                        terminalTestnetTwin(context.applicationContext)
                    if (added) viewModel.reloadAccounts()
                    viewModel.switchNetwork(network)
                    val note = terminalNetworkNote(context.applicationContext, network)
                    terminalNote = if (added && note != null) "$note ${com.wyltek.wallet.agent.server.NOTE_TWIN_ADDED}" else note
                }
            }
        )
    }

    terminalNote?.let { note ->
        AlertDialog(
            onDismissRequest = { terminalNote = null },
            containerColor = DarkSurface,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            title = { Text("Terminal") },
            text = { Text(note) },
            confirmButton = { TextButton(onClick = { terminalNote = null }) { Text("OK") } }
        )
    }
}

/** Makes the paired terminal's testnet twin account if it is missing (see AgentGateway). True = added now. */
private suspend fun terminalTestnetTwin(app: android.content.Context): Boolean =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            val store = com.wyltek.wallet.feedback.FeedbackStore(com.wyltek.wallet.feedback.SecureKeyValueBlobs(app))
            store.pairingTokenId() != null && (app as com.wyltek.wallet.WyltekWalletApp).agentGateway.ensureTerminalTestnetTwin()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { false }
    }

/**
 * The note about a paired terminal after a network switch; null when there is none to show. The agent gateway is
 * only touched when a terminal pairing exists, and any failure reads as "no note".
 */
private suspend fun terminalNetworkNote(app: android.content.Context, network: com.wyltek.wallet.core.model.NetworkType): String? =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            val store = com.wyltek.wallet.feedback.FeedbackStore(com.wyltek.wallet.feedback.SecureKeyValueBlobs(app))
            if (store.pairingTokenId() == null) null
            else (app as com.wyltek.wallet.WyltekWalletApp).agentGateway.networkSwitchNoteFor(network)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { null }
    }

@Composable
private fun RpcSelectionDialog(
    currentRpc: String?,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Select RPC Provider") },
        text = {
            Column {
                RpcOption(
                    name = "CKB Testnet (public)",
                    url = "https://testnet.ckbapp.dev",
                    isSelected = currentRpc == "CKB Testnet (public)",
                    onClick = onSelect
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Private RPC endpoints can be added in a future update.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = TextSecondary)
            }
        }
    )
}

@Composable
private fun NetworkSelectionDialog(
    currentNetwork: com.wyltek.wallet.core.model.NetworkType,
    onDismiss: () -> Unit,
    onSelect: (com.wyltek.wallet.core.model.NetworkType) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DarkSurface,
        titleContentColor = TextPrimary,
        textContentColor = TextSecondary,
        title = { Text("Select Network") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NetworkOption(
                    name = "Mainnet",
                    description = "CKB Mainnet — real assets",
                    isSelected = currentNetwork == com.wyltek.wallet.core.model.NetworkType.MAINNET,
                    onClick = { onSelect(com.wyltek.wallet.core.model.NetworkType.MAINNET) }
                )
                NetworkOption(
                    name = "Testnet",
                    description = "CKB Testnet — development & testing",
                    isSelected = currentNetwork == com.wyltek.wallet.core.model.NetworkType.TESTNET,
                    onClick = { onSelect(com.wyltek.wallet.core.model.NetworkType.TESTNET) }
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = TextSecondary)
            }
        }
    )
}

@Composable
private fun NetworkOption(
    name: String,
    description: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Card(
        onClick = onClick,
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) NeonCyan.copy(alpha = 0.1f) else DarkSurfaceVariant
        )
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyLarge,
                color = if (isSelected) NeonCyan else TextPrimary
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )
        }
    }
}

@Composable
private fun RpcOption(
    name: String,
    url: String,
    isSelected: Boolean,
    onClick: (String) -> Unit
) {
    Card(
        onClick = { onClick(name) },
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) NeonCyan.copy(alpha = 0.1f) else DarkSurfaceVariant
        )
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyLarge,
                color = if (isSelected) NeonCyan else TextPrimary
            )
            Text(
                text = url,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )
        }
    }
}

@Composable
private fun SettingsSection(
    title: String,
    content: @Composable () -> Unit
) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = NeonCyan,
        modifier = Modifier.padding(vertical = 8.dp)
    )
    content()
}

@Composable
private fun SettingsItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit = {}
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle, color = TextSecondary) },
        leadingContent = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = NeonCyan
            )
        },
        modifier = Modifier.clickable(onClick = onClick),
        colors = ListItemDefaults.colors(containerColor = DarkSurfaceVariant)
    )
}
