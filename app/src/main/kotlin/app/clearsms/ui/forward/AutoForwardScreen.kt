package app.clearsms.ui.forward

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ForwardToInbox
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.clearsms.R
import app.clearsms.data.forward.ForwardRule
import app.clearsms.sms.DefaultSmsAppHelper
import app.clearsms.sms.SimInfo
import app.clearsms.telegram.LinkedChat
import app.clearsms.telegram.TelegramAccount
import app.clearsms.ui.components.DeleteConfirmationDialog
import app.clearsms.ui.components.EmptyState
import app.clearsms.ui.components.TooltipIconButton

/** The user's auto-forwards: switch each on or off, open, delete, add. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AutoForwardScreen(
    onBack: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (String) -> Unit,
    onTelegramSetup: () -> Unit,
    viewModel: AutoForwardViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var deleting by remember { mutableStateOf<ForwardRule?>(null) }
    val context = LocalContext.current
    var isDefaultApp by remember { mutableStateOf(true) }
    LifecycleResumeEffect(Unit) {
        isDefaultApp = DefaultSmsAppHelper.isDefaultSmsApp(context)
        onPauseOrDispose { }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.auto_forward_title)) },
                navigationIcon = {
                    TooltipIconButton(
                        label = stringResource(R.string.action_back),
                        onClick = onBack,
                        icon = Icons.AutoMirrored.Outlined.ArrowBack,
                    )
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onAdd) {
                Icon(Icons.Outlined.Add, contentDescription = stringResource(R.string.auto_forward_new))
            }
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (!isDefaultApp) {
                Text(
                    text = stringResource(R.string.auto_forward_not_default_app),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            if (state.loaded) TelegramRow(state.telegram, onClick = onTelegramSetup)
            if (state.loaded && state.rules.isEmpty()) {
                EmptyState(
                    icon = Icons.AutoMirrored.Outlined.ForwardToInbox,
                    title = stringResource(R.string.auto_forward_empty_title),
                    subtitle = stringResource(R.string.auto_forward_empty_subtitle),
                )
            } else {
                LazyColumn(contentPadding = PaddingValues(bottom = 88.dp)) {
                    items(state.rules, key = { it.id }) { rule ->
                        ForwardRow(
                            rule = rule,
                            sims = state.sims,
                            chats = state.telegram?.chats.orEmpty(),
                            onClick = { onEdit(rule.id) },
                            onToggle = { viewModel.setEnabled(rule.id, it) },
                            onDelete = { deleting = rule },
                        )
                    }
                }
            }
        }
    }

    deleting?.let { rule ->
        DeleteConfirmationDialog(
            title = stringResource(R.string.auto_forward_delete_title),
            text = stringResource(R.string.auto_forward_delete_text, rule.name),
            onConfirm = {
                viewModel.delete(rule.id)
                deleting = null
            },
            onDismiss = { deleting = null },
        )
    }
}

/** The Telegram connection all forwards share; opens its setup. */
@Composable
private fun TelegramRow(
    account: TelegramAccount?,
    onClick: () -> Unit,
) {
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        leadingContent = { Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = null) },
        headlineContent = { Text(stringResource(R.string.telegram_title)) },
        supportingContent = {
            Column {
                Text(
                    when {
                        account == null -> stringResource(R.string.telegram_not_connected)
                        !account.connected -> stringResource(R.string.telegram_unfinished)
                        else -> stringResource(R.string.telegram_connected_to, account.chats.joinToString { it.name })
                    },
                )
                account?.chats?.forEach { ChatFailure(it) }
            }
        },
    )
}

@Composable
private fun ForwardRow(
    rule: ForwardRule,
    sims: List<SimInfo>,
    chats: List<LinkedChat>,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    val simMissing = sims.isNotEmpty() && rule.sendingSim != null && sims.none { it.subscriptionId == rule.sendingSim }
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        headlineContent = { Text(rule.name) },
        supportingContent = {
            Column {
                forwardSummary(rule, sims, chats).forEach { Text(it) }
                if (simMissing) {
                    Text(
                        text = stringResource(R.string.auto_forward_sim_missing),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                val linked = chats.map { it.key }
                if (rule.viaTelegram && (linked.isEmpty() || !linked.containsAll(rule.telegramChats))) {
                    Text(
                        text = stringResource(R.string.telegram_rule_not_connected),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TooltipIconButton(
                    label = stringResource(R.string.auto_forward_delete_named, rule.name),
                    onClick = onDelete,
                    icon = Icons.Outlined.Delete,
                )
                Switch(
                    checked = rule.enabled,
                    onCheckedChange = onToggle,
                    modifier = Modifier.semantics { contentDescription = rule.name },
                )
            }
        },
    )
}

/** What the forward does, one line per question the editor asked. */
@Composable
private fun forwardSummary(
    rule: ForwardRule,
    sims: List<SimInfo>,
    chats: List<LinkedChat>,
): List<String> =
    buildList {
        if (rule.viaSms) add(stringResource(R.string.auto_forward_row_to, rule.recipients.joinToString()))
        if (rule.viaTelegram) {
            val names = if (rule.telegramChats.isEmpty()) chats.take(1) else chats.filter { it.key in rule.telegramChats }
            val telegram = stringResource(R.string.telegram_title)
            val to = if (names.isEmpty()) telegram else "$telegram (${names.joinToString { it.name }})"
            add(stringResource(R.string.auto_forward_row_to, to))
        }
        if (rule.senders.isNotEmpty()) add(stringResource(R.string.auto_forward_row_senders, rule.senders.joinToString()))
        if (rule.texts.isNotEmpty()) add(stringResource(R.string.auto_forward_row_texts, rule.texts.joinToString()))
        if (rule.senders.isEmpty() && rule.texts.isEmpty()) add(stringResource(R.string.auto_forward_row_everything))
        if (!rule.forwardCodes) add(stringResource(R.string.auto_forward_row_no_codes))
        if (sims.size >= 2) {
            simName(sims, rule.receivingSim)?.let { add(stringResource(R.string.auto_forward_row_received_on, it)) }
            simName(sims, rule.sendingSim)?.let { add(stringResource(R.string.auto_forward_row_sent_from, it)) }
        }
    }
