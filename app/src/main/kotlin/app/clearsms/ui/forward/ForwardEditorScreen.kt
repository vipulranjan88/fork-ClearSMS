package app.clearsms.ui.forward

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.clearsms.R
import app.clearsms.sms.SimInfo
import app.clearsms.sms.SimLabel
import app.clearsms.ui.components.SenderAvatar
import app.clearsms.ui.components.SwipeDismissSnackbarHost
import app.clearsms.ui.components.TooltipIconButton
import app.clearsms.ui.composemsg.ContactSuggestion

/** "SIM 1 - Airtel" for a SIM in the phone, else null. */
internal fun simName(
    sims: List<SimInfo>,
    subscriptionId: Int?,
): String? = sims.firstOrNull { it.subscriptionId == subscriptionId }?.let { SimLabel.slotFirst(it.slotIndex + 1, it.displayName) }

/** Creates or edits one auto-forward. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ForwardEditorScreen(
    onBack: () -> Unit,
    onTelegramSetup: () -> Unit,
    viewModel: ForwardEditorViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val telegram by viewModel.telegramAccount.collectAsStateWithLifecycle()
    val recipientSuggestions by viewModel.recipientSuggestions.collectAsStateWithLifecycle()
    val senderSuggestions by viewModel.senderSuggestions.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(state.saved) { if (state.saved) onBack() }
    val errorText = state.error?.let { errorText(it) }
    LaunchedEffect(state.error) {
        if (errorText != null) {
            snackbarHostState.showSnackbar(errorText)
            viewModel.consumeError()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(if (state.isNew) R.string.auto_forward_new else R.string.auto_forward_edit))
                },
                navigationIcon = {
                    TooltipIconButton(
                        label = stringResource(R.string.action_back),
                        onClick = onBack,
                        icon = Icons.AutoMirrored.Outlined.ArrowBack,
                    )
                },
                actions = {
                    TextButton(onClick = viewModel::save, enabled = state.loaded && !state.saving) {
                        Text(stringResource(R.string.action_save))
                    }
                },
            )
        },
        snackbarHost = { SwipeDismissSnackbarHost(snackbarHostState) },
    ) { padding ->
        if (!state.loaded) return@Scaffold
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            OutlinedTextField(
                value = state.name,
                onValueChange = viewModel::onNameChange,
                label = { Text(stringResource(R.string.auto_forward_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            SectionTitle(stringResource(R.string.auto_forward_ways))
            WayOption(
                label = stringResource(R.string.auto_forward_way_sms),
                detail = stringResource(R.string.auto_forward_way_sms_detail),
                checked = state.viaSms,
                onCheckedChange = viewModel::onViaSmsChange,
            )
            val chats = telegram?.chats.orEmpty()
            WayOption(
                label = stringResource(R.string.telegram_title),
                detail =
                    when (chats.size) {
                        0 -> stringResource(R.string.telegram_not_connected)
                        1 -> stringResource(R.string.telegram_connected_to, chats.single().name)
                        else -> stringResource(R.string.telegram_choose_chats)
                    },
                checked = state.viaTelegram,
                onCheckedChange = viewModel::onViaTelegramChange,
            )
            if (state.viaTelegram) {
                if (chats.size > 1) {
                    val chosen = state.chosenChats(telegram)
                    chats.forEach { chat ->
                        ChatOption(
                            label = chatLabel(chat),
                            checked = chat.key in chosen,
                            onCheckedChange = { viewModel.onTelegramChatChange(chat.key, it) },
                        )
                    }
                }
                TextButton(onClick = onTelegramSetup) {
                    Text(stringResource(if (chats.isEmpty()) R.string.telegram_connect else R.string.telegram_add_chat))
                }
            }
            if (!state.viaSms && !state.viaTelegram) {
                Text(
                    text = stringResource(R.string.auto_forward_error_no_way),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (state.viaSms) {
                EntryList(
                    title = stringResource(R.string.auto_forward_recipients),
                    hint = stringResource(R.string.auto_forward_recipients_hint),
                    input = state.recipientInput,
                    onInputChange = viewModel::onRecipientInputChange,
                    onAdd = viewModel::addRecipient,
                    entries = state.recipients,
                    onRemove = viewModel::removeRecipient,
                    suggestions = recipientSuggestions,
                    onPick = viewModel::pickRecipient,
                )
            }

            if (state.viaSms && (state.dualSim || state.sendingSimMissing)) {
                SectionTitle(stringResource(R.string.auto_forward_send_from))
                if (state.sendingSimMissing) {
                    Text(
                        text = stringResource(R.string.auto_forward_sim_missing),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                state.sims.forEach { sim ->
                    SimOption(
                        label = simName(state.sims, sim.subscriptionId).orEmpty(),
                        selected = state.sendingSim == sim.subscriptionId,
                        onSelect = { viewModel.onSendingSimChange(sim.subscriptionId) },
                    )
                }
            }

            if (state.dualSim || state.receivingSim != null) {
                SectionTitle(stringResource(R.string.auto_forward_received_on))
                SimOption(
                    label = stringResource(R.string.auto_forward_any_sim),
                    selected = state.receivingSim == null,
                    onSelect = { viewModel.onReceivingSimChange(null) },
                )
                state.sims.forEach { sim ->
                    SimOption(
                        label = simName(state.sims, sim.subscriptionId).orEmpty(),
                        selected = state.receivingSim == sim.subscriptionId,
                        onSelect = { viewModel.onReceivingSimChange(sim.subscriptionId) },
                    )
                }
                if (state.receivingSimMissing) {
                    SimOption(
                        label = stringResource(R.string.auto_forward_other_sim),
                        selected = true,
                        onSelect = {},
                    )
                }
            }

            SectionTitle(stringResource(R.string.auto_forward_filters))
            Text(
                text = stringResource(R.string.auto_forward_filters_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            EntryList(
                title = stringResource(R.string.auto_forward_senders),
                hint = stringResource(R.string.auto_forward_senders_hint),
                input = state.senderInput,
                onInputChange = viewModel::onSenderInputChange,
                onAdd = viewModel::addSender,
                entries = state.senders,
                onRemove = viewModel::removeSender,
                suggestions = senderSuggestions,
                onPick = viewModel::pickSender,
            )
            EntryList(
                title = stringResource(R.string.auto_forward_texts),
                hint = stringResource(R.string.auto_forward_texts_hint),
                input = state.textInput,
                onInputChange = viewModel::onTextInputChange,
                onAdd = viewModel::addText,
                entries = state.texts,
                onRemove = viewModel::removeText,
            )

            SectionTitle(stringResource(R.string.auto_forward_codes_title))
            WayOption(
                label = stringResource(R.string.auto_forward_codes),
                detail =
                    stringResource(if (state.forwardCodes) R.string.auto_forward_codes_on else R.string.auto_forward_codes_off),
                checked = state.forwardCodes,
                onCheckedChange = viewModel::onForwardCodesChange,
            )

            if (state.forwardsEverything) {
                Text(
                    text =
                        stringResource(
                            if (state.forwardCodes) {
                                R.string.auto_forward_everything_warning
                            } else {
                                R.string.auto_forward_everything_but_codes_warning
                            },
                        ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
            Text(
                text =
                    listOfNotNull(
                        stringResource(R.string.auto_forward_cost_note).takeIf { state.viaSms },
                        stringResource(R.string.telegram_privacy_note).takeIf { state.viaTelegram },
                        stringResource(R.string.auto_forward_not_forwarded_note),
                    ).joinToString("\n\n"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 16.dp),
            )
        }
    }
}

@Composable
private fun errorText(error: ForwardEditorError): String =
    when (error) {
        ForwardEditorError.NoWay -> stringResource(R.string.auto_forward_error_no_way)
        ForwardEditorError.TelegramNotConnected -> stringResource(R.string.auto_forward_error_telegram)
        ForwardEditorError.NoChat -> stringResource(R.string.auto_forward_error_no_chat)
        ForwardEditorError.NoRecipient -> stringResource(R.string.auto_forward_error_no_recipient)
        is ForwardEditorError.InvalidRecipient -> stringResource(R.string.auto_forward_error_invalid_recipient, error.entry)
        ForwardEditorError.NoSendingSim -> stringResource(R.string.auto_forward_error_no_sim)
        is ForwardEditorError.Duplicate -> stringResource(R.string.auto_forward_error_duplicate, error.existingName)
    }

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 20.dp, bottom = 4.dp).semantics { heading() },
    )
}

@Composable
private fun ChatOption(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(value = checked, onValueChange = onCheckedChange, role = Role.Checkbox),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(text = label, modifier = Modifier.padding(start = 12.dp))
    }
}

/** An option switched on or off by its whole row. */
@Composable
private fun WayOption(
    label: String,
    detail: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .toggleable(value = checked, onValueChange = onCheckedChange, role = Role.Switch),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(label)
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun SimOption(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .selectable(selected = selected, onClick = onSelect, role = Role.RadioButton),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(text = label, modifier = Modifier.padding(start = 12.dp))
    }
}

/** A field that collects entries into a list below it, with contact suggestions where they make sense. */
@Composable
private fun EntryList(
    title: String,
    hint: String,
    input: String,
    onInputChange: (String) -> Unit,
    onAdd: () -> Unit,
    entries: List<String>,
    onRemove: (String) -> Unit,
    suggestions: List<ContactSuggestion> = emptyList(),
    onPick: (ContactSuggestion) -> Unit = {},
) {
    SectionTitle(title)
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = input,
            onValueChange = onInputChange,
            label = { Text(hint) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onAdd() }),
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onAdd, enabled = input.isNotBlank()) {
            Text(stringResource(R.string.auto_forward_add))
        }
    }
    // Plain rows: a lazy list cannot sit inside this scrolling form.
    suggestions.forEach { suggestion ->
        ListItem(
            modifier = Modifier.clickable { onPick(suggestion) },
            leadingContent = {
                SenderAvatar(name = suggestion.name, richAvatars = true, photoUri = suggestion.photoUri)
            },
            headlineContent = { Text(suggestion.name) },
            supportingContent = { Text(suggestion.number) },
        )
    }
    entries.forEach { entry ->
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(text = entry, modifier = Modifier.weight(1f))
            TooltipIconButton(
                label = stringResource(R.string.auto_forward_remove_entry, entry),
                onClick = { onRemove(entry) },
                icon = Icons.Outlined.Close,
            )
        }
    }
}
