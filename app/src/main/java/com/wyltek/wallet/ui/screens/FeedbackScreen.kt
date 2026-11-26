package com.wyltek.wallet.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.wyltek.wallet.feedback.Answer
import com.wyltek.wallet.feedback.FeedbackAnswers
import com.wyltek.wallet.feedback.FeedbackDebugHooks
import com.wyltek.wallet.feedback.FeedbackSchema
import com.wyltek.wallet.feedback.FeedbackUiState
import com.wyltek.wallet.feedback.FeedbackViewModel
import com.wyltek.wallet.feedback.MerchantProfile
import com.wyltek.wallet.feedback.QType
import com.wyltek.wallet.feedback.Question
import com.wyltek.wallet.feedback.blockReason
import com.wyltek.wallet.feedback.capText
import com.wyltek.wallet.feedback.submitLabel
import com.wyltek.wallet.feedback.submittedLine
import com.wyltek.wallet.ui.theme.CardBackground
import com.wyltek.wallet.ui.theme.CardBorder
import com.wyltek.wallet.ui.theme.DarkSurface
import com.wyltek.wallet.ui.theme.ErrorRed
import com.wyltek.wallet.ui.theme.NeonCyan
import com.wyltek.wallet.ui.theme.TextSecondary

private const val MAX_TEXT: Int = 2000
private const val COMMENT_SUFFIX: String = "_comment"
private val RATING_CHIPS: List<String> = listOf("1", "2", "3", "4", "5", "N/O")

/** One entry in the scrolling list; questions are keyed by id so a rejected one can be scrolled to. */
private sealed interface ListEntry {
    val key: String
    data class Header(val schema: FeedbackSchema) : ListEntry { override val key = "header" }
    data object ProfileCard : ListEntry { override val key = "profile" }
    data class SectionTitle(val index: Int, val title: String, val intro: String?) : ListEntry { override val key = "section-$index" }
    data class Ask(val question: Question) : ListEntry { override val key = "q-${question.id}" }
}

private fun rowsFor(schema: FeedbackSchema): List<ListEntry> = buildList {
    add(ListEntry.Header(schema))
    add(ListEntry.ProfileCard)
    schema.sections.forEachIndexed { i, s ->
        add(ListEntry.SectionTitle(i, s.title, s.intro))
        s.questions.forEach { add(ListEntry.Ask(it)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedbackScreen(onBack: () -> Unit, viewModel: FeedbackViewModel, onTerminalLogo: () -> Unit = {}, onTerminalPin: () -> Unit = {}, terminalPinMissing: Boolean = false) {
    val state: FeedbackUiState by viewModel.state.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val rows: List<ListEntry> = remember(state.schema) { rowsFor(state.schema) }
    val listState = rememberLazyListState()
    var showDebug by remember { mutableStateOf(false) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }
    LaunchedEffect(state.message) {
        val m: String? = state.message
        if (m != null) {
            snackbar.showSnackbar(m)
            viewModel.messageShown()
        }
    }
    LaunchedEffect(state.badKey) {
        val bad: String? = state.badKey
        if (bad != null) {
            val index: Int = rows.indexOfFirst { it is ListEntry.Ask && it.question.id == bad }
            if (index >= 0) listState.animateScrollToItem(index)
        }
    }

    Scaffold(
        modifier = Modifier.imePadding(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Pilot feedback") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = DarkSurface)
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { SubmitBar(state, onSubmit = viewModel::submit) }
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(rows.size, key = { rows[it].key }) { i ->
                when (val row = rows[i]) {
                    is ListEntry.Header -> HeaderBlock(row.schema)
                    ListEntry.ProfileCard -> Column {
                        ProfileCard(state.profile, onLongPress = { if (FeedbackDebugHooks.ENABLED) showDebug = true })
                        TextButton(onClick = onTerminalLogo, modifier = Modifier.fillMaxWidth()) { Text("Terminal logo") }
                        TextButton(onClick = onTerminalPin, modifier = Modifier.fillMaxWidth()) {
                            Text(if (terminalPinMissing) "Terminal PIN  ·  Set a PIN" else "Terminal PIN")
                        }
                    }
                    is ListEntry.SectionTitle -> SectionHeader(row.title, row.intro)
                    is ListEntry.Ask -> QuestionCard(
                        question = row.question,
                        schema = state.schema,
                        answers = state.answers,
                        invalid = state.badKey == row.question.id,
                        onEdit = viewModel::edit
                    )
                }
            }
        }
    }

    if (showDebug) {
        FeedbackDebugHooks.Dialog(onDismiss = { showDebug = false }, onSaved = viewModel::refresh)
    }
}

@Composable
private fun SubmitBar(state: FeedbackUiState, onSubmit: () -> Unit) {
    val reason: String? = blockReason(state.block)
    Surface(color = DarkSurface, tonalElevation = 3.dp) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            state.lastSubmittedAt?.let {
                Text(submittedLine(it, terminalId = state.terminalId, changesNotSent = state.changesNotSent), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
            if (reason != null) {
                Text(reason, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
            Button(
                onClick = onSubmit,
                enabled = reason == null && !state.submitting,
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                if (state.submitting) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Text(submitLabel(state.lastSubmittedAt))
                }
            }
        }
    }
}

@Composable
private fun HeaderBlock(schema: FeedbackSchema) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(schema.title, style = MaterialTheme.typography.headlineSmall)
        Text(schema.intro, style = MaterialTheme.typography.bodyMedium)
        Text(schema.scale, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ProfileCard(profile: MerchantProfile?, onLongPress: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CardBackground),
        border = BorderStroke(1.dp, CardBorder),
        modifier = Modifier.fillMaxWidth().then(
            if (FeedbackDebugHooks.ENABLED) Modifier.combinedClickable(onClick = {}, onLongClick = onLongPress) else Modifier
        )
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (profile == null) {
                Text("No business profile yet.", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
            } else {
                Text(profile.business_name, style = MaterialTheme.typography.titleMedium)
                Text(profile.location, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, intro: String?) {
    Column(modifier = Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleLarge, color = NeonCyan)
        if (intro != null) Text(intro, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
    }
}

@Composable
private fun QuestionCard(
    question: Question,
    schema: FeedbackSchema,
    answers: FeedbackAnswers,
    invalid: Boolean,
    onEdit: ((FeedbackAnswers) -> FeedbackAnswers) -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CardBackground),
        border = BorderStroke(if (invalid) 2.dp else 1.dp, if (invalid) ErrorRed else CardBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(question.label, style = MaterialTheme.typography.bodyLarge)
            val id: String = question.id
            when (question.type) {
                QType.TEXT -> BoundedTextField(
                    fieldKey = id,
                    label = "Your answer",
                    initial = (answers.values[id] as? Answer.Text)?.value.orEmpty(),
                    onChange = { raw -> onEdit { it.withText(id, raw) } }
                )
                QType.RATING -> {
                    val current: Answer.Rating? = answers.values[id] as? Answer.Rating
                    ChipGroup(
                        description = question.label,
                        options = RATING_CHIPS,
                        isSelected = { opt ->
                            current != null && (if (opt == "N/O") current.value == null else current.value == opt.toInt())
                        },
                        onTap = { opt, selected ->
                            onEdit {
                                when {
                                    selected -> it.withRating(id, null, cleared = true)
                                    opt == "N/O" -> it.withRating(id, null)
                                    else -> it.withRating(id, opt.toInt())
                                }
                            }
                        }
                    )
                    if (question.comment) {
                        BoundedTextField(
                            fieldKey = id + COMMENT_SUFFIX,
                            label = "Example or comment",
                            initial = (answers.values[id + COMMENT_SUFFIX] as? Answer.Text)?.value.orEmpty(),
                            onChange = { raw -> onEdit { it.withText(id + COMMENT_SUFFIX, raw) } }
                        )
                    }
                }
                QType.CHOICE -> {
                    val current: String? = (answers.values[id] as? Answer.Choice)?.value
                    ChipGroup(
                        description = question.label,
                        options = question.options,
                        isSelected = { it == current },
                        onTap = { opt, selected -> onEdit { it.withChoice(id, if (selected) null else opt) } }
                    )
                }
                QType.MULTI -> {
                    val current: List<String> = (answers.values[id] as? Answer.Multi)?.values.orEmpty()
                    ChipGroup(
                        description = question.label,
                        options = question.options,
                        isSelected = { it in current },
                        onTap = { opt, _ -> onEdit { it.toggleMulti(schema, id, opt) } }
                    )
                }
                QType.COUNT -> CountField(
                    fieldKey = id,
                    initial = (answers.values[id] as? Answer.Count)?.value,
                    onChange = { raw -> onEdit { it.withCount(id, raw) } }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipGroup(
    description: String,
    options: List<String>,
    isSelected: (String) -> Boolean,
    onTap: (option: String, selected: Boolean) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { opt ->
            val selected: Boolean = isSelected(opt)
            FilterChip(
                selected = selected,
                onClick = { onTap(opt, selected) },
                label = { Text(opt) },
                modifier = Modifier.semantics { contentDescription = "$description: $opt" },
            )
        }
    }
}

/** Free text capped at [MAX_TEXT]. The field owns its text while it exists; state is never written back into it. */
@Composable
private fun BoundedTextField(fieldKey: String, label: String, initial: String, onChange: (String) -> Unit) {
    var local by remember(fieldKey) { mutableStateOf(initial) }
    Column {
        OutlinedTextField(
            value = local,
            onValueChange = { v ->
                val capped: String = capText(v, MAX_TEXT)
                local = capped
                onChange(capped)
            },
            label = { Text(label) },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
        )
        Text(
            "${local.length} / $MAX_TEXT",
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary,
            modifier = Modifier.align(Alignment.End).padding(top = 2.dp)
        )
    }
}

/** Shows exactly the digits the user typed, so an oversize number stays visible for validation to report. */
@Composable
private fun CountField(fieldKey: String, initial: Int?, onChange: (String) -> Unit) {
    var local by remember(fieldKey) { mutableStateOf(initial?.toString().orEmpty()) }
    OutlinedTextField(
        value = local,
        onValueChange = { v ->
            val digits: String = v.filter { it in '0'..'9' }
            local = digits
            onChange(digits)
        },
        label = { Text("Number") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}
