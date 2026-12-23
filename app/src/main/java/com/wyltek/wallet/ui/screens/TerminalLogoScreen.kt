package com.wyltek.wallet.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.wyltek.wallet.logo.LOGO_DAMAGED
import com.wyltek.wallet.logo.LOGO_THRESHOLD_MAX
import com.wyltek.wallet.logo.LOGO_THRESHOLD_MIN
import com.wyltek.wallet.logo.LogoBlob
import com.wyltek.wallet.logo.LogoImage
import com.wyltek.wallet.logo.LogoPreview
import com.wyltek.wallet.logo.LogoViewModel
import com.wyltek.wallet.logo.PrintStyle
import com.wyltek.wallet.logo.logoSendBlockedReason
import com.wyltek.wallet.ui.theme.CardBackground
import com.wyltek.wallet.ui.theme.CardBorder
import com.wyltek.wallet.ui.theme.DarkSurface
import com.wyltek.wallet.ui.theme.ErrorRed
import com.wyltek.wallet.ui.theme.TextSecondary
import kotlinx.coroutines.delay

private const val STATUS_POLL_MS = 5_000L

/** Style, button label, and the one line shown under the buttons for the chosen style. */
private val PRINT_STYLES = listOf(
    Triple(PrintStyle.SOLID, "Solid", "Every coloured part prints black. Best for most logos."),
    Triple(PrintStyle.THRESHOLD, "Light / dark", "Dark parts print, light parts do not. For a dark logo on a light background."),
)

private fun argbBitmap(argb: IntArray, w: Int, h: Int): ImageBitmap =
    Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888).asImageBitmap()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalLogoScreen(onBack: () -> Unit, viewModel: LogoViewModel) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    var confirmRemove by remember { mutableStateOf(false) }
    val waiting by rememberWaitingForTerminalText()

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) viewModel.pick { LogoImage.load(context.applicationContext, uri) }
    }

    val printPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) viewModel.pickPrint { LogoImage.load(context.applicationContext, uri) }
    }

    // The terminal reports through the server thread, so ask again every few seconds while visible.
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

    // Both previews come from the blob that Send would publish (or the published one when there is no draft).
    val shown: ByteArray? = state.draft ?: state.published
    val homePreview: ImageBitmap? = remember(shown) {
        shown?.let { argbBitmap(LogoPreview.screenArgb(it), LogoBlob.SCREEN_W, LogoBlob.SCREEN_H) }
    }
    val printPreview: ImageBitmap? = remember(shown) {
        shown?.let { argbBitmap(LogoPreview.printArgb(it), LogoBlob.PRINT_W, LogoPreview.printHeight(it)) }
    }
    val canRemove = state.published != null || state.damaged
    val printHeight: Int = shown?.let { LogoPreview.printHeight(it) } ?: LogoBlob.PRINT_H_MIN

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Terminal logo") },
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
            OutlinedButton(
                onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Choose image") }

            PreviewCard("On the terminal screen") {
                Box(
                    Modifier.fillMaxWidth().aspectRatio(LogoBlob.SCREEN_W.toFloat() / LogoBlob.SCREEN_H).background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    if (homePreview != null) {
                        Image(homePreview, contentDescription = "Home screen preview", filterQuality = FilterQuality.None,
                            contentScale = ContentScale.FillBounds, modifier = Modifier.matchParentSize())
                    } else Text("No logo yet", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
            }

            PreviewCard("On the receipt") {
                Box(
                    Modifier.fillMaxWidth().aspectRatio(LogoBlob.PRINT_W.toFloat() / printHeight).background(Color.White),
                    contentAlignment = Alignment.Center
                ) {
                    if (printPreview != null) {
                        Image(printPreview, contentDescription = "Receipt preview", filterQuality = FilterQuality.None,
                            contentScale = ContentScale.FillBounds, modifier = Modifier.matchParentSize())
                    } else Text("No logo yet", color = Color.DarkGray, style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(
                    onClick = { printPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    enabled = state.draft != null && !state.busy,
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (state.separatePrintImage) "Choose another receipt image" else "Use a different image on the receipt") }
                if (state.separatePrintImage) {
                    TextButton(onClick = viewModel::useSameImage, modifier = Modifier.fillMaxWidth()) {
                        Text("Use the same image as the screen")
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Receipt style", style = MaterialTheme.typography.labelLarge, color = TextSecondary)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    PRINT_STYLES.forEachIndexed { i, (style, label, _) ->
                        SegmentedButton(
                            selected = state.printStyle == style,
                            onClick = { viewModel.setPrintStyle(style) },
                            enabled = state.draft != null,
                            shape = SegmentedButtonDefaults.itemShape(i, PRINT_STYLES.size),
                        ) { Text(label) }
                    }
                }
                Text(
                    PRINT_STYLES.first { it.first == state.printStyle }.third,
                    style = MaterialTheme.typography.bodySmall, color = TextSecondary
                )
            }

            Column {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Lighter", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    Text("Darker", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                }
                // A higher threshold turns more dots black, so the right-hand end is "Darker".
                Slider(
                    value = state.threshold.toFloat(),
                    onValueChange = { viewModel.setThreshold(it.toInt()) },
                    valueRange = LOGO_THRESHOLD_MIN.toFloat()..LOGO_THRESHOLD_MAX.toFloat(),
                    enabled = state.draft != null,
                    modifier = Modifier.semantics { contentDescription = "Lighter or darker" }
                )
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Invert for print", style = MaterialTheme.typography.bodyLarge)
                Switch(checked = state.invert, onCheckedChange = viewModel::setInvert, enabled = state.draft != null)
            }

            if (state.nothingPrints) {
                Text(
                    "Almost nothing would print. Try another receipt style, the Lighter / Darker slider or Invert for print.",
                    color = ErrorRed, style = MaterialTheme.typography.bodyMedium
                )
            }
            state.error?.let { Text(it, color = ErrorRed, style = MaterialTheme.typography.bodyMedium) }

            Button(onClick = viewModel::send, enabled = state.canSend, modifier = Modifier.fillMaxWidth()) {
                Text("Send to terminal")
            }
            logoSendBlockedReason(state)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = TextSecondary) }
            // Straight under Send, where the eye is after tapping it.
            Text(
                com.wyltek.wallet.terminal.logoStatusLine(state.status, nothingPublished = state.published == null, waiting = waiting),
                style = MaterialTheme.typography.bodyMedium, color = TextSecondary
            )
            TextButton(
                onClick = { confirmRemove = true },
                enabled = canRemove,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Remove logo", color = if (canRemove) ErrorRed else TextSecondary) }

            if (state.damaged) {
                Text(LOGO_DAMAGED, color = ErrorRed, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Remove the logo?") },
            text = { Text("The terminal will stop showing and printing it the next time it checks in.") },
            confirmButton = {
                TextButton(onClick = { confirmRemove = false; viewModel.remove() }) { Text("Remove", color = ErrorRed) }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Keep it") } }
        )
    }
}

@Composable
private fun PreviewCard(title: String, content: @Composable () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CardBackground),
        border = BorderStroke(1.dp, CardBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = TextSecondary)
            content()
        }
    }
}
