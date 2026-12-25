package app.clearsms.ui.forward

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.clearsms.R
import app.clearsms.telegram.LinkedChat
import app.clearsms.telegram.TelegramAccount
import app.clearsms.telegram.TelegramError
import app.clearsms.ui.components.SwipeDismissSnackbarHost
import app.clearsms.ui.components.TooltipIconButton
import kotlinx.coroutines.launch

private const val BOT_FATHER_URL = "https://t.me/BotFather"

/** Connects or disconnects the user's Telegram bot. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TelegramSetupScreen(
    onBack: () -> Unit,
    viewModel: TelegramSetupViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val cannotOpen = stringResource(R.string.telegram_cannot_open)
    val open: (String) -> Unit = { url ->
        // Throws when no app at all can open a web address.
        if (runCatching { uriHandler.openUri(url) }.isFailure) scope.launch { snackbarHostState.showSnackbar(cannotOpen) }
    }

    // Back from Telegram: the chat is usually linked by now.
    LifecycleResumeEffect(Unit) {
        viewModel.checkLink(quiet = true)
        onPauseOrDispose { }
    }
    val noticeText = state.notice?.let { noticeText(it) }
    LaunchedEffect(state.notice) {
        if (noticeText != null) {
            snackbarHostState.showSnackbar(noticeText)
            viewModel.consumeNotice()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.telegram_title)) },
                navigationIcon = {
                    TooltipIconButton(
                        label = stringResource(R.string.action_back),
                        onClick = onBack,
                        icon = Icons.AutoMirrored.Outlined.ArrowBack,
                    )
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
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            val account = state.account
            when {
                account == null -> {
                    KeyStep(state, onOpen = open, onKeyChange = viewModel::onKeyChange, onSubmit = viewModel::submitKey)
                }

                !account.connected -> {
                    Text(stringResource(R.string.telegram_step_start, account.botName))
                    LinkButtons(account, busy = state.busy, onOpen = open, onCheck = { viewModel.checkLink() })
                    TextButton(onClick = viewModel::disconnect, enabled = !state.busy) {
                        Text(stringResource(R.string.telegram_other_bot))
                    }
                }

                else -> {
                    val testText = stringResource(R.string.telegram_test_text)
                    Connected(
                        account = account,
                        busy = state.busy,
                        onTest = { viewModel.sendTest(it, testText) },
                        onRemove = viewModel::removeChat,
                        onDisconnect = viewModel::disconnect,
                    )
                    Text(
                        text = stringResource(R.string.telegram_add_chat),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    LinkButtons(account, busy = state.busy, onOpen = open, onCheck = { viewModel.checkLink() })
                }
            }
            Text(
                text = stringResource(R.string.telegram_privacy_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun KeyStep(
    state: TelegramSetupState,
    onOpen: (String) -> Unit,
    onKeyChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    Text(stringResource(R.string.telegram_step_bot))
    OutlinedButton(onClick = { onOpen(BOT_FATHER_URL) }) { Text(stringResource(R.string.telegram_open_botfather)) }
    Text(stringResource(R.string.telegram_step_key))
    OutlinedTextField(
        value = state.keyInput,
        onValueChange = onKeyChange,
        label = { Text(stringResource(R.string.telegram_key)) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onSubmit() }),
        modifier = Modifier.fillMaxWidth(),
    )
    Button(onClick = onSubmit, enabled = state.keyInput.isNotBlank() && !state.busy) {
        Text(stringResource(R.string.telegram_continue))
    }
}

/** The ways to link a chat: the user's own, a group, or somebody else's. */
@Composable
private fun LinkButtons(
    account: TelegramAccount,
    busy: Boolean,
    onOpen: (String) -> Unit,
    onCheck: () -> Unit,
) {
    val context = LocalContext.current
    val shareText = stringResource(R.string.telegram_share_text, account.linkUrl)
    Button(onClick = { onOpen(account.linkUrl) }) { Text(stringResource(R.string.telegram_link_me)) }
    OutlinedButton(onClick = { onOpen(account.groupLinkUrl) }) { Text(stringResource(R.string.telegram_link_group)) }
    OutlinedButton(
        onClick = {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, shareText)
            context.startActivity(Intent.createChooser(send, null))
        },
    ) { Text(stringResource(R.string.telegram_link_other)) }
    Text(
        text = stringResource(R.string.telegram_link_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    TextButton(onClick = onCheck, enabled = !busy) { Text(stringResource(R.string.telegram_check)) }
}

@Composable
private fun Connected(
    account: TelegramAccount,
    busy: Boolean,
    onTest: (LinkedChat) -> Unit,
    onRemove: (Long) -> Unit,
    onDisconnect: () -> Unit,
) {
    var disconnecting by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf<Long?>(null) }
    Text(stringResource(R.string.telegram_through_bot, account.botName))
    account.chats.forEach { chat ->
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(chatLabel(chat))
                ChatFailure(chat)
            }
            TextButton(onClick = { onTest(chat) }, enabled = !busy) { Text(stringResource(R.string.telegram_send_test)) }
            TooltipIconButton(
                label = stringResource(R.string.auto_forward_remove_entry, chat.name),
                onClick = { removing = chat.key },
                icon = Icons.Outlined.Delete,
            )
        }
    }
    OutlinedButton(onClick = { disconnecting = true }, enabled = !busy) { Text(stringResource(R.string.telegram_disconnect)) }
    if (disconnecting) {
        ConfirmDialog(
            title = stringResource(R.string.telegram_disconnect_title),
            text = stringResource(R.string.telegram_disconnect_text),
            action = stringResource(R.string.telegram_disconnect),
            onConfirm = onDisconnect,
            onClose = { disconnecting = false },
        )
    }
    account.chats.firstOrNull { it.key == removing }?.let { chat ->
        ConfirmDialog(
            title = stringResource(R.string.telegram_remove_title, chat.name),
            text = stringResource(R.string.telegram_remove_text),
            action = stringResource(R.string.telegram_remove),
            onConfirm = { onRemove(chat.key) },
            onClose = { removing = null },
        )
    }
}

@Composable
private fun ConfirmDialog(
    title: String,
    text: String,
    action: String,
    onConfirm: () -> Unit,
    onClose: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(
                onClick = {
                    onClose()
                    onConfirm()
                },
            ) { Text(action) }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/** "Family (group)": who reads the copies matters when choosing. */
@Composable
internal fun chatLabel(chat: LinkedChat): String = if (chat.group) stringResource(R.string.telegram_group_name, chat.name) else chat.name

/** Says that the last copy to [chat] did not arrive; nothing when it did. */
@Composable
internal fun ChatFailure(chat: LinkedChat) {
    val failure = chat.lastFailure ?: return
    Text(
        text = stringResource(R.string.telegram_last_failed, chat.name, errorText(failure)),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
    )
}

@Composable
private fun noticeText(notice: TelegramNotice): String =
    when (notice) {
        TelegramNotice.NotAKey -> stringResource(R.string.telegram_not_a_key)
        TelegramNotice.NotStarted -> stringResource(R.string.telegram_not_started)
        TelegramNotice.TestSent -> stringResource(R.string.telegram_test_sent)
        is TelegramNotice.Linked -> stringResource(R.string.telegram_connected_to, notice.name)
        is TelegramNotice.Failed -> errorText(notice.error)
    }

@Composable
internal fun errorText(error: TelegramError): String =
    stringResource(
        when (error) {
            TelegramError.OFFLINE -> R.string.telegram_error_offline
            TelegramError.NOT_SECURE -> R.string.telegram_error_not_secure
            TelegramError.BUSY -> R.string.telegram_error_busy
            TelegramError.BAD_TOKEN -> R.string.telegram_error_key
            TelegramError.CHAT_REFUSED -> R.string.telegram_error_chat
            TelegramError.BOT_IN_USE -> R.string.telegram_error_in_use
            TelegramError.UNEXPECTED -> R.string.telegram_error_unexpected
        },
    )
