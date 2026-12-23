package com.wyltek.wallet.ui.navigation

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Mail
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PointOfSale
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.wyltek.wallet.ui.screens.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.wyltek.wallet.BuildConfig
import com.wyltek.wallet.data.WalletViewModel
import com.wyltek.wallet.feedback.FeedbackClient
import com.wyltek.wallet.feedback.FeedbackStore
import com.wyltek.wallet.feedback.FeedbackViewModel
import com.wyltek.wallet.feedback.OkHttpFeedbackTransport
import com.wyltek.wallet.logo.LogoViewModel
import com.wyltek.wallet.ownerpin.OwnerPinViewModel
import com.wyltek.wallet.WyltekWalletApp
import com.wyltek.wallet.feedback.SecureKeyValueBlobs
import com.wyltek.wallet.onboarding.SharedPrefsWizardFlags
import com.wyltek.wallet.onboarding.WizardEntry
import com.wyltek.wallet.onboarding.shouldAutoStart

sealed class Screen(val route: String, val label: String) {
    data object Home : Screen("home", "Home")
    data object Assets : Screen("assets", "Assets")
    data object Marketplace : Screen("marketplace", "Market")
    data object Messages : Screen("messages", "Messages")
    data object Settings : Screen("settings", "Settings")
    data object Terminal : Screen("terminal", "Terminal")
    data object Skins : Screen("skins", "Skins")
    data object PasskeySettings : Screen("passkey-settings", "Passkeys")
    data object WatchOnly : Screen("watch-only", "Watch-Only")
    data object Security : Screen("security", "Security")
    data object RpcHealth : Screen("rpc-health", "RPC Health")
    data object Send : Screen("send", "Send")
    data object Receive : Screen("receive", "Receive")
    data object QrScanner : Screen("qr-scanner", "Scan QR")
    data object TransactionHistory : Screen("transaction-history", "History")
    data object TransactionDetail : Screen("transaction-detail/{txHash}", "Detail")
    data object SendToken : Screen("send-token", "Send Token")
    data object InternalTransfer : Screen("internal-transfer", "Transfer")
    data object WalletCreate : Screen("wallet-create", "Create Wallet")
    data object WalletImport : Screen("wallet-import", "Import Wallet")
    data object MnemonicVerify : Screen("mnemonic-verify", "Verify Mnemonic")
    data object Dao : Screen("dao", "DAO")
    data object Agent : Screen("agent", "Agent")
    data object Feedback : Screen("feedback", "Pilot feedback")
    data object TerminalLogo : Screen("terminal-logo", "Terminal logo")
    data object TerminalPin : Screen("terminal-pin", "Terminal PIN")
    data object Onboarding : Screen("onboarding", "Set up terminal")
    data object AgentApproval : Screen("agent-approval", "Approvals")
    data object Prepaid : Screen("prepaid", "Prepaid")
    data object PrepaidCard : Screen("prepaid-card/{reserveId}", "Prepaid card") {
        fun route(reserveId: String) = "prepaid-card/$reserveId"
    }
    data object PrepaidAudit : Screen("prepaid-audit", "Prepaid audit")
    data object PrepaidStaff : Screen("prepaid-staff", "Staff keys")
    data object PrepaidVoucher : Screen("prepaid-voucher/{voucherId}", "Voucher") {
        fun route(voucherId: String) = "prepaid-voucher/$voucherId"
    }
}

private val bottomBarScreens = listOf(
    Screen.Home,
    Screen.Terminal,
    Screen.Assets,
    Screen.Messages,
    Screen.Settings
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppNavigation(
    approvalDeepLinkId: Long = -1L,
    onApprovalDeepLinkConsumed: () -> Unit = {}
) {
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    val viewModel: WalletViewModel = viewModel()
    val context = LocalContext.current
    // Accounts load synchronously in WalletViewModel's init, so this is decided before Home is ever shown.
    // Saveable (a plain Boolean) so a recreated activity keeps the same graph start.
    val autoStartWizard = rememberSaveable {
        val flags = SharedPrefsWizardFlags(context)
        val inProgress = flags.setupInProgress()
        // The encrypted store is opened only when a setup is in progress; if it cannot be read, offering the wizard is harmless.
        val linked = inProgress && try { FeedbackStore(SecureKeyValueBlobs(context)).link() != null } catch (e: Exception) { false }
        shouldAutoStart(viewModel.uiState.value.accounts.size, flags.dismissed(), inProgress, hasTerminalLink = linked)
    }

    // Navigate to the approval screen when a notification deep-link fires.
    LaunchedEffect(approvalDeepLinkId) {
        if (approvalDeepLinkId != -1L) {
            navController.navigate(Screen.AgentApproval.route) {
                launchSingleTop = true
            }
            onApprovalDeepLinkConsumed()
        }
    }

    val showBottomBar = bottomBarScreens.any { screen ->
        currentDestination?.hierarchy?.any { it.route == screen.route } == true
    }

    Scaffold(
        bottomBar = {
            if (showBottomBar) {
                NavigationBar {
                    bottomBarScreens.forEach { screen ->
                        NavigationBarItem(
                            icon = {
                                Icon(
                                    imageVector = when (screen) {
                                        Screen.Home -> Icons.Default.Home
                                        Screen.Assets -> Icons.Default.Image
                                        Screen.Terminal -> Icons.Default.PointOfSale
                                        Screen.Messages -> Icons.Default.Mail
                                        Screen.Settings -> Icons.Default.Settings
                                        else -> Icons.Default.Home
                                    },
                                    contentDescription = screen.label
                                )
                            },
                            label = { Text(screen.label) },
                            selected = currentDestination?.hierarchy?.any { it.route == screen.route } == true,
                            onClick = {
                                navController.navigate(screen.route) {
                                    // Home, not the graph start: when the wizard auto-started, the graph
                                    // starts at Onboarding, which is no longer on the back stack.
                                    popUpTo(Screen.Home.route) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = if (autoStartWizard) Screen.Onboarding.route else Screen.Home.route,
            modifier = Modifier.padding(innerPadding)
        ) {
            composable(Screen.Home.route) {
                HomeScreen(
                    onSend = { navController.navigate(Screen.Send.route) },
                    onReceive = { navController.navigate(Screen.Receive.route) },
                    onInternalTransfer = { navController.navigate(Screen.InternalTransfer.route) },
                    onTransactionHistory = { navController.navigate(Screen.TransactionHistory.route) },
                    onCreateWallet = { navController.navigate(Screen.WalletCreate.route) },
                    onImportWallet = { navController.navigate(Screen.WalletImport.route) },
                    onSettings = {
                        navController.navigate(Screen.Settings.route) {
                            popUpTo(Screen.Home.route) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                    onDao = { navController.navigate(Screen.Dao.route) },
                    onTerminal = {
                        navController.navigate(Screen.Terminal.route) {
                            popUpTo(Screen.Home.route) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                    viewModel = viewModel
                )
            }
            composable(Screen.Terminal.route) {
                TerminalHubScreen(
                    onSetup = { navController.navigate(Screen.Onboarding.route) },
                    onPin = { navController.navigate(Screen.TerminalPin.route) },
                    onLogo = { navController.navigate(Screen.TerminalLogo.route) },
                    onFeedback = { navController.navigate(Screen.Feedback.route) },
                )
            }
            composable(Screen.Assets.route) {
                AssetsScreen(
                    onSendToken = { navController.navigate(Screen.SendToken.route) },
                    viewModel = viewModel
                )
            }
            composable(Screen.Marketplace.route) {
                MarketplaceScreen(viewModel = viewModel)
            }
            composable(Screen.Messages.route) {
                MessagesScreen(viewModel = viewModel)
            }
            composable(Screen.Settings.route) {
                SettingsScreen(
                    onSkins = { navController.navigate(Screen.Skins.route) },
                    onPasskeys = { navController.navigate(Screen.PasskeySettings.route) },
                    onWatchOnly = { navController.navigate(Screen.WatchOnly.route) },
                    onSecurity = { navController.navigate(Screen.Security.route) },
                    onRpcHealth = { navController.navigate(Screen.RpcHealth.route) },
                    onAgent = { navController.navigate(Screen.Agent.route) },
                    onPrepaid = { navController.navigate(Screen.Prepaid.route) },
                    onMarketplace = { navController.navigate(Screen.Marketplace.route) },
                    onTerminal = {
                        navController.navigate(Screen.Terminal.route) {
                            popUpTo(Screen.Home.route) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                    viewModel = viewModel
                )
            }
            composable(Screen.Onboarding.route) {
                // The auto-started wizard is the graph start (nothing below it); from the Terminal screen it sits on top.
                val fromSettings = navController.previousBackStackEntry != null
                OnboardingScreen(
                    entry = if (fromSettings) WizardEntry.SETTINGS else WizardEntry.AUTO,
                    walletViewModel = viewModel,
                    onExit = {
                        if (fromSettings) {
                            navController.popBackStack()
                        } else {
                            navController.navigate(Screen.Home.route) {
                                popUpTo(Screen.Onboarding.route) { inclusive = true }
                            }
                        }
                    }
                )
            }
            composable(Screen.Feedback.route) {
                val appContext = LocalContext.current.applicationContext
                val feedbackViewModel: FeedbackViewModel = viewModel(
                    factory = viewModelFactory {
                        initializer {
                            FeedbackViewModel(
                                store = FeedbackStore(SecureKeyValueBlobs(appContext)),
                                client = FeedbackClient(OkHttpFeedbackTransport()),
                                appVersion = BuildConfig.VERSION_NAME,
                            )
                        }
                    }
                )
                FeedbackScreen(
                    onBack = { navController.popBackStack() },
                    viewModel = feedbackViewModel
                )
            }
            composable(Screen.TerminalLogo.route) {
                val appContext = LocalContext.current.applicationContext
                val logoViewModel: LogoViewModel = viewModel(
                    factory = viewModelFactory {
                        initializer {
                            val tokens = FeedbackStore(SecureKeyValueBlobs(appContext))
                            LogoViewModel(
                                store = (appContext as WyltekWalletApp).logoStore,
                                pairingTokenId = { tokens.pairingTokenId() },
                            )
                        }
                    }
                )
                TerminalLogoScreen(onBack = { navController.popBackStack() }, viewModel = logoViewModel)
            }
            composable(Screen.TerminalPin.route) {
                val appContext = LocalContext.current.applicationContext
                val pinViewModel: OwnerPinViewModel = viewModel(
                    factory = viewModelFactory {
                        initializer {
                            val tokens = FeedbackStore(SecureKeyValueBlobs(appContext))
                            OwnerPinViewModel(
                                store = (appContext as WyltekWalletApp).ownerPinStore,
                                pairingTokenId = { tokens.pairingTokenId() },
                            )
                        }
                    }
                )
                TerminalPinScreen(onBack = { navController.popBackStack() }, viewModel = pinViewModel)
            }
            composable(Screen.Skins.route) {
                SkinsScreen(onBack = { navController.popBackStack() }, viewModel = viewModel)
            }
            composable(Screen.PasskeySettings.route) {
                PasskeySettingsScreen(onBack = { navController.popBackStack() }, viewModel = viewModel)
            }
            composable(Screen.WatchOnly.route) {
                WatchOnlyScreen(onBack = { navController.popBackStack() }, viewModel = viewModel)
            }
            composable(Screen.Security.route) {
                SecuritySettingsScreen(onBack = { navController.popBackStack() }, viewModel = viewModel)
            }
            composable(Screen.RpcHealth.route) {
                RpcHealthScreen(onBack = { navController.popBackStack() }, viewModel = viewModel)
            }
            composable(Screen.Send.route) { backStackEntry ->
                val scannedAddress = backStackEntry.savedStateHandle.get<String>("scannedAddress")
                backStackEntry.savedStateHandle.remove<String>("scannedAddress")
                SendScreen(
                    onBack = { navController.popBackStack() },
                    onScanQr = { navController.navigate(Screen.QrScanner.route) },
                    scannedAddress = scannedAddress,
                    viewModel = viewModel
                )
            }
            composable(Screen.Receive.route) {
                ReceiveScreen(
                    onBack = { navController.popBackStack() },
                    viewModel = viewModel
                )
            }
            composable(Screen.QrScanner.route) {
                QrScannerScreen(
                    onBack = { navController.popBackStack() },
                    onScanned = { address ->
                        navController.previousBackStackEntry
                            ?.savedStateHandle
                            ?.set("scannedAddress", address)
                        navController.popBackStack()
                    }
                )
            }
            composable(Screen.TransactionHistory.route) {
                TransactionHistoryScreen(
                    onBack = { navController.popBackStack() },
                    onDetail = { txHash ->
                        navController.navigate("transaction-detail/$txHash")
                    },
                    viewModel = viewModel
                )
            }
            composable(Screen.TransactionDetail.route) { backStackEntry ->
                val txHash = backStackEntry.arguments?.getString("txHash") ?: ""
                TransactionDetailScreen(
                    txHash = txHash,
                    onBack = { navController.popBackStack() },
                    viewModel = viewModel
                )
            }
            composable(Screen.SendToken.route) {
                val token = viewModel.uiState.value.selectedToken
                if (token != null) {
                    SendTokenScreen(
                        token = token,
                        onBack = {
                            viewModel.clearSelectedToken()
                            navController.popBackStack()
                        },
                        viewModel = viewModel
                    )
                } else {
                    navController.popBackStack()
                }
            }
            composable(Screen.InternalTransfer.route) {
                InternalTransferScreen(
                    onBack = { navController.popBackStack() },
                    viewModel = viewModel
                )
            }
            composable(Screen.Dao.route) {
                DaoScreen(
                    onBack = { navController.popBackStack() },
                    viewModel = viewModel
                )
            }
            composable(Screen.WalletCreate.route) {
                WalletCreateScreen(
                    onBack = { navController.popBackStack() },
                    onVerify = {
                        navController.navigate(Screen.MnemonicVerify.route)
                    },
                    viewModel = viewModel
                )
            }
            composable(Screen.MnemonicVerify.route) {
                MnemonicVerifyScreen(
                    viewModel = viewModel,
                    onVerified = {
                        viewModel.confirmWalletCreation()
                        navController.popBackStack(Screen.Home.route, false)
                    },
                    onBack = { navController.popBackStack() }
                )
            }
            composable(Screen.WalletImport.route) {
                WalletImportScreen(
                    onBack = { navController.popBackStack() },
                    viewModel = viewModel
                )
            }
            composable(Screen.Agent.route) {
                AgentScreen(
                    onBack = { navController.popBackStack() },
                    onApprovals = { navController.navigate(Screen.AgentApproval.route) },
                    onPrepaid = { navController.navigate(Screen.Prepaid.route) }
                )
            }
            composable(Screen.Prepaid.route) { backStackEntry ->
                val scanned by backStackEntry.savedStateHandle.getStateFlow<String?>("scannedAddress", null).collectAsState()
                com.wyltek.wallet.prepaid.ui.PrepaidScreen(
                    onBack = { navController.popBackStack() },
                    onCard = { navController.navigate(Screen.PrepaidCard.route(it)) },
                    onAudit = { navController.navigate(Screen.PrepaidAudit.route) },
                    onVoucher = { navController.navigate(Screen.PrepaidVoucher.route(it)) },
                    onStaff = { navController.navigate(Screen.PrepaidStaff.route) },
                    onScanAddress = { navController.navigate(Screen.QrScanner.route) },
                    scannedAddress = scanned,
                    onConsumeScannedAddress = { backStackEntry.savedStateHandle.remove<String>("scannedAddress") })
            }
            composable(Screen.PrepaidCard.route) { backStackEntry ->
                val reserveId = backStackEntry.arguments?.getString("reserveId")
                if (reserveId != null) com.wyltek.wallet.prepaid.ui.PrepaidCardDetailScreen(reserveId = reserveId, onBack = { navController.popBackStack() })
            }
            composable(Screen.PrepaidAudit.route) {
                com.wyltek.wallet.prepaid.ui.PrepaidAuditScreen(onBack = { navController.popBackStack() })
            }
            composable(Screen.PrepaidStaff.route) {
                com.wyltek.wallet.prepaid.ui.StaffKeysScreen(onBack = { navController.popBackStack() })
            }
            composable(Screen.PrepaidVoucher.route) { backStackEntry ->
                val voucherId = backStackEntry.arguments?.getString("voucherId")
                if (voucherId != null) com.wyltek.wallet.prepaid.ui.VoucherDetailScreen(voucherId = voucherId, onBack = { navController.popBackStack() })
            }
            composable(Screen.AgentApproval.route) {
                AgentApprovalScreen(
                    onBack = { navController.popBackStack() }
                )
            }
        }
    }
}
