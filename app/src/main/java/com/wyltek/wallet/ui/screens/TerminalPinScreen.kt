package com.wyltek.wallet.ui.screens

import android.app.KeyguardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.wyltek.wallet.ownerpin.ownerPinProblem
import com.wyltek.wallet.ownerpin.OwnerPinViewModel
import com.wyltek.wallet.ownerpin.UnlockPurpose
import com.wyltek.wallet.ownerpin.decidePinReveal
import com.wyltek.wallet.ui.security.SecureWindowEffect
import com.wyltek.wallet.ui.security.rememberBiometricAuth
import com.wyltek.wallet.ui.theme.CardBorder
import com.wyltek.wallet.ui.theme.DarkSurface
import com.wyltek.wallet.ui.theme.ErrorRed
import com.wyltek.wallet.ui.theme.NeonCyan
import com.wyltek.wallet.ui.theme.TextPrimary
import com.wyltek.wallet.ui.theme.TextSecondary
import kotlinx.coroutines.delay

private const val STATUS_POLL_MS = 5_000L
private const val HIDDEN_PIN = "••••••"

/**
 * Shows and changes the terminal PIN. The shown PIN is hidden again whenever the screen leaves the foreground;
 * the typed digits live only in this composable's memory (plain remember, never saved) and are cleared as they are
 * handed over.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalPinScreen(onBack: () -> Unit, viewModel: OwnerPinViewModel) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val biometric = rememberBiometricAuth()
    var pin by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }

    var visible by remember { mutableStateOf(true) }
    LifecycleResumeEffect(Unit) {
        visible = true
        onPauseOrDispose { visible = false }
    }
    LaunchedEffect(visible) {
        while (visible) {
            viewModel.refreshStatus()
            delay(STATUS_POLL_MS)
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        viewModel.stopped()
        pin = ""
        repeat = ""
    }
    SecureWindowEffect() // the shown PIN must not reach screenshots or the recents thumbnail

    fun unlock(purpose: UnlockPurpose) {
        biometric.authenticate(
            title = "Terminal PIN",
            subtitle = if (purpose == UnlockPurpose.Show) "Confirm it is you to see the PIN" else "Confirm it is you to change the PIN",
        ) { result ->
            val secure = (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isDeviceSecure ?: true
            viewModel.unlocked(purpose, decidePinReveal(result, secure))
        }
    }

    val waiting by rememberWaitingForTerminalText()
    val noPinYet = state.hasPin == false
    val editorOpen = state.editing || noPinYet

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(if (noPinYet) "Set a terminal PIN" else "Terminal PIN") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = DarkSurface)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                "The terminal asks for this 6-digit PIN before its settings open. Sales never need it.",
                style = MaterialTheme.typography.bodyMedium, color = TextSecondary
            )
            if (!editorOpen) {
                Text(state.revealed ?: HIDDEN_PIN, style = MaterialTheme.typography.headlineMedium, color = TextPrimary)
                if (state.noLockWarning) Text(com.wyltek.wallet.ownerpin.OPIN_NO_LOCK_WARNING, color = ErrorRed, style = MaterialTheme.typography.bodyMedium)
                if (state.revealed == null) {
                    OutlinedButton(onClick = { unlock(UnlockPurpose.Show) }, enabled = state.hasPin == true, modifier = Modifier.fillMaxWidth()) {
                        Text("Show PIN", color = TextPrimary)
                    }
                } else {
                    OutlinedButton(onClick = viewModel::hide, modifier = Modifier.fillMaxWidth()) { Text("Hide PIN", color = TextPrimary) }
                }
                Button(onClick = { unlock(UnlockPurpose.Change) }, enabled = state.hasPin == true, modifier = Modifier.fillMaxWidth()) { Text("Change PIN") }
            } else {
                val problem = ownerPinProblem(pin, repeat)
                val pinError = if (pin.isNotEmpty()) ownerPinProblem(pin, pin) else null
                val repeatError = if (repeat.isNotEmpty() && pinError == null) problem else null
                PinField("PIN", pin, pinError) { pin = it.filter(Char::isDigit).take(6) }
                PinField("Repeat the PIN", repeat, repeatError) { repeat = it.filter(Char::isDigit).take(6) }
                Button(
                    onClick = {
                        val a = pin
                        val b = repeat
                        pin = ""
                        repeat = ""
                        viewModel.save(a, b)
                    },
                    enabled = problem == null && !state.saving,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Save PIN") }
                if (!noPinYet) {
                    TextButton(
                        onClick = { pin = ""; repeat = ""; viewModel.cancelEdit() },
                        enabled = !state.saving,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Cancel") }
                }
            }
            state.error?.let { Text(it, color = ErrorRed, style = MaterialTheme.typography.bodyMedium) }
            Text(com.wyltek.wallet.terminal.pinStatusLine(state.status, waiting), style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
        }
    }
}

@Composable
private fun PinField(label: String, value: String, error: String?, onChange: (String) -> Unit) {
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
