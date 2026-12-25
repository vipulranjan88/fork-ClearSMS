package app.clearsms.ui.forward

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.clearsms.R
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
                    LinkStep(
                        account = account,
                        busy = state.busy,
                        onOpen = open,
                        onCheck = { viewModel.checkLink() },
                        onStartOver = viewModel::disconnect,
                    )
                }

                else -> {
                    val testText = stringResource(R.string.telegram_test_text)
                    Connected(
                        account = account,
                        busy = state.busy,
                        onTest = { viewModel.sendTest(testText) },
                        onDisconnect = viewModel::disconnect,
                    )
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

@Composable
private fun LinkStep(
    account: TelegramAccount,
    busy: Boolean,
    onOpen: (String) -> Unit,
    onCheck: () -> Unit,
    onStartOver: () -> Unit,
) {
    Text(stringResource(R.string.telegram_step_start, account.botName))
    Button(onClick = { onOpen(account.linkUrl) }) { Text(stringResource(R.string.telegram_open_bot)) }
    OutlinedButton(onClick = onCheck, enabled = !busy) { Text(stringResource(R.string.telegram_check)) }
    TextButton(onClick = onStartOver, enabled = !busy) { Text(stringResource(R.string.telegram_other_bot)) }
}

@Composable
private fun Connected(
    account: TelegramAccount,
    busy: Boolean,
    onTest: () -> Unit,
    onDisconnect: () -> Unit,
) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    Text(
        text = stringResource(R.string.telegram_connected_to, account.chatName),
        style = MaterialTheme.typography.titleMedium,
    )
    Text(stringResource(R.string.telegram_through_bot, account.botName))
    account.lastFailure?.let {
        Text(
            text = stringResource(R.string.telegram_last_failed, errorText(it)),
            color = MaterialTheme.colorScheme.error,
        )
    }
    Button(onClick = onTest, enabled = !busy) { Text(stringResource(R.string.telegram_send_test)) }
    OutlinedButton(onClick = { confirming = true }, enabled = !busy) { Text(stringResource(R.string.telegram_disconnect)) }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.telegram_disconnect_title)) },
            text = { Text(stringResource(R.string.telegram_disconnect_text)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirming = false
                        onDisconnect()
                    },
                ) { Text(stringResource(R.string.telegram_disconnect)) }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
private fun noticeText(notice: TelegramNotice): String =
    when (notice) {
        TelegramNotice.NotAKey -> stringResource(R.string.telegram_not_a_key)
        TelegramNotice.NotStarted -> stringResource(R.string.telegram_not_started)
        TelegramNotice.TestSent -> stringResource(R.string.telegram_test_sent)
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
