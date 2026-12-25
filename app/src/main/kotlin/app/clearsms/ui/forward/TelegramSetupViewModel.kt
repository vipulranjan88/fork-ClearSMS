package app.clearsms.ui.forward

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.clearsms.di.IoDispatcher
import app.clearsms.telegram.TelegramAccount
import app.clearsms.telegram.TelegramApi
import app.clearsms.telegram.TelegramError
import app.clearsms.telegram.TelegramResult
import app.clearsms.telegram.TelegramStore
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What the setup screen says after an action. */
sealed interface TelegramNotice {
    /** The text holds no bot key. */
    data object NotAKey : TelegramNotice

    /** Nobody pressed Start in the bot yet. */
    data object NotStarted : TelegramNotice

    data object TestSent : TelegramNotice

    data class Failed(
        val error: TelegramError,
    ) : TelegramNotice
}

data class TelegramSetupState(
    val loaded: Boolean = false,
    /** Null until a bot was entered; its chat may still have to be linked. */
    val account: TelegramAccount? = null,
    val keyInput: String = "",
    val busy: Boolean = false,
    val notice: TelegramNotice? = null,
)

/** Connects the user's own Telegram bot: its key first, then the chat it writes to. */
@HiltViewModel
class TelegramSetupViewModel
    @Inject
    constructor(
        private val store: TelegramStore,
        private val api: TelegramApi,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) : ViewModel() {
        private val local = MutableStateFlow(TelegramSetupState())

        val uiState: StateFlow<TelegramSetupState> =
            combine(local, store.account) { state, account -> state.copy(loaded = true, account = account) }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TelegramSetupState())

        fun onKeyChange(value: String) = local.update { it.copy(keyInput = value, notice = null) }

        fun consumeNotice() = local.update { it.copy(notice = null) }

        fun submitKey() {
            val token = TelegramApi.findToken(local.value.keyInput)
            if (token == null) {
                local.update { it.copy(notice = TelegramNotice.NotAKey) }
                return
            }
            run {
                when (val name = api.botName(token)) {
                    is TelegramResult.Failed -> {
                        TelegramNotice.Failed(name.error)
                    }

                    is TelegramResult.Ok -> {
                        store.startLinking(token, name.value)
                        local.update { it.copy(keyInput = "") }
                        null
                    }
                }
            }
        }

        /** Looks for the chat that pressed Start. [quiet] when the user did not ask, e.g. on coming back from Telegram. */
        fun checkLink(quiet: Boolean = false) =
            run {
                val account = store.account.first()?.takeIf { !it.connected } ?: return@run null
                when (val chat = api.findChat(account.token, account.linkCode)) {
                    is TelegramResult.Failed -> {
                        TelegramNotice.Failed(chat.error).takeUnless { quiet }
                    }

                    is TelegramResult.Ok -> {
                        chat.value?.let { store.link(account.token, it) }
                        TelegramNotice.NotStarted.takeIf { chat.value == null && !quiet }
                    }
                }
            }

        fun sendTest(text: String) =
            run {
                val account = store.account.first()
                val chatId = account?.chatId ?: return@run null
                when (val sent = api.send(account.token, chatId, text)) {
                    is TelegramResult.Failed -> {
                        TelegramNotice.Failed(sent.error)
                    }

                    is TelegramResult.Ok -> {
                        store.noteResult(account.token, null)
                        TelegramNotice.TestSent
                    }
                }
            }

        fun disconnect() {
            viewModelScope.launch(ioDispatcher) { store.disconnect() }
        }

        /** One request at a time; a second tap while one runs does nothing. */
        private fun run(action: suspend () -> TelegramNotice?) {
            if (local.value.busy) return
            local.update { it.copy(busy = true, notice = null) }
            viewModelScope.launch(ioDispatcher) {
                val notice = action()
                local.update { it.copy(busy = false, notice = notice) }
            }
        }
    }
