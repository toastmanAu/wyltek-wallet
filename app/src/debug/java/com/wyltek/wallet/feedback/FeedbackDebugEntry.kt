package com.wyltek.wallet.feedback

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.wyltek.wallet.BuildConfig

/** Debug-only: enter a profile, terminal label and feedback token by hand (stage 3 will provision them). */
@Composable
internal fun FeedbackDebugEntry(onDismiss: () -> Unit, onSaved: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val store: FeedbackStore = remember { FeedbackStore(SecureKeyValueBlobs(context)) }
    var name by remember { mutableStateOf("") }
    var business by remember { mutableStateOf("") }
    var location by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("ckb1") }
    var label by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    val profile = MerchantProfile(name, business, location, address)
    val valid: Boolean = profileValid(profile) && label.isNotBlank() && token.isNotBlank()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Debug: enter pilot setup") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                val m = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, modifier = m, singleLine = true)
                OutlinedTextField(business, { business = it }, label = { Text("Business name") }, modifier = m, singleLine = true)
                OutlinedTextField(location, { location = it }, label = { Text("Location") }, modifier = m, singleLine = true)
                OutlinedTextField(address, { address = it }, label = { Text("CKB address (ckb1...)") }, modifier = m, singleLine = true)
                OutlinedTextField(label, { label = it }, label = { Text("Terminal label") }, modifier = m, singleLine = true)
                OutlinedTextField(
                    token, { token = it }, label = { Text("Feedback token") }, modifier = m,
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = {
                val old: TerminalLink? = store.link()
                store.saveProfile(profile.copy(name = name.trim(), business_name = business.trim(), location = location.trim()))
                store.saveLink(TerminalLink(label.trim(), token.trim(), old?.fw ?: BuildConfig.VERSION_NAME, old?.terminalId))
                onSaved()
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
