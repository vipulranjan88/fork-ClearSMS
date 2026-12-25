package app.clearsms.ui.forward

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.clearsms.R
import app.clearsms.data.forward.ForwardRule
import app.clearsms.data.forward.ForwardRuleStore
import app.clearsms.data.forward.ForwardSaveResult
import app.clearsms.di.IoDispatcher
import app.clearsms.sms.SimInfo
import app.clearsms.sms.SimSelector
import app.clearsms.sms.SubscriptionSource
import app.clearsms.telegram.TelegramAccount
import app.clearsms.telegram.TelegramStore
import app.clearsms.ui.composemsg.ContactSuggestion
import app.clearsms.ui.composemsg.ContactSuggestions
import app.clearsms.ui.composemsg.contactSuggestionFeed
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

/** Why a forward could not be saved. */
sealed interface ForwardEditorError {
    /** Neither SMS nor Telegram is chosen. */
    data object NoWay : ForwardEditorError

    data object TelegramNotConnected : ForwardEditorError

    /** Several chats are linked and none is chosen. */
    data object NoChat : ForwardEditorError

    data object NoRecipient : ForwardEditorError

    data class InvalidRecipient(
        val entry: String,
    ) : ForwardEditorError

    data object NoSendingSim : ForwardEditorError

    data class Duplicate(
        val existingName: String,
    ) : ForwardEditorError
}

data class ForwardEditorState(
    val loaded: Boolean = false,
    val isNew: Boolean = true,
    val sims: List<SimInfo> = emptyList(),
    val name: String = "",
    val viaSms: Boolean = true,
    val viaTelegram: Boolean = false,
    /** Keys of the chosen chats; read through [chosenChats]. */
    val telegramChats: List<Long> = emptyList(),
    val forwardCodes: Boolean = true,
    val recipients: List<String> = emptyList(),
    val senders: List<String> = emptyList(),
    val texts: List<String> = emptyList(),
    val receivingSim: Int? = null,
    val sendingSim: Int? = null,
    /** What is typed but not added yet. Saving adds it, so nothing typed is silently lost. */
    val recipientInput: String = "",
    val senderInput: String = "",
    val textInput: String = "",
    val error: ForwardEditorError? = null,
    val saving: Boolean = false,
    val saved: Boolean = false,
) {
    val dualSim: Boolean get() = sims.size >= 2

    /** The chosen chats that are still linked. With only one linked there is nothing to choose. */
    fun chosenChats(account: TelegramAccount?): List<Long> {
        val linked = account?.chats.orEmpty().map { it.key }
        return if (linked.size == 1) linked else linked.filter { it in telegramChats }
    }

    /** The chosen SIM is known not to be in the phone. */
    val sendingSimMissing: Boolean
        get() = viaSms && sendingSim != null && sims.isNotEmpty() && sims.none { it.subscriptionId == sendingSim }

    val receivingSimMissing: Boolean
        get() = receivingSim != null && sims.none { it.subscriptionId == receivingSim }

    /** Nothing narrows the forward down: every message would be copied. */
    val forwardsEverything: Boolean
        get() = senders.isEmpty() && texts.isEmpty() && senderInput.isBlank() && textInput.isBlank()
}

/** Creates a forward, or edits the one named by the `ruleId` argument. */
@HiltViewModel
class ForwardEditorViewModel
    @Inject
    constructor(
        savedStateHandle: SavedStateHandle,
        @ApplicationContext private val context: Context,
        private val store: ForwardRuleStore,
        private val subscriptions: SubscriptionSource,
        private val telegram: TelegramStore,
        contactSuggestions: ContactSuggestions,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) : ViewModel() {
        private val ruleId = savedStateHandle.get<String>("ruleId")?.takeIf { it.isNotBlank() }
        private val state = MutableStateFlow(ForwardEditorState())
        private var original: ForwardRule? = null

        val uiState: StateFlow<ForwardEditorState> = state.asStateFlow()

        /** The Telegram connection, which may be made while this forward is being edited. */
        val telegramAccount: StateFlow<TelegramAccount?> =
            telegram.account.flowOn(ioDispatcher).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

        val recipientSuggestions = suggestionsFor(contactSuggestions) { it.recipientInput }
        val senderSuggestions = suggestionsFor(contactSuggestions) { it.senderInput }

        init {
            viewModelScope.launch(ioDispatcher) {
                val rules = store.rules.first()
                val sims = subscriptions.activeSims()
                val firstChat =
                    telegram.account
                        .first()
                        ?.chats
                        ?.firstOrNull()
                        ?.key
                val rule = rules.firstOrNull { it.id == ruleId }
                original = rule
                // With two SIMs the question always has an answer to start from.
                val suggestedSim =
                    if (sims.size < 2) null else SimSelector.choose(sims, null, null, subscriptions.defaultSmsSubscriptionId())
                state.value =
                    ForwardEditorState(
                        loaded = true,
                        isNew = rule == null,
                        sims = sims,
                        name = rule?.name ?: defaultName(rules),
                        viaSms = rule?.viaSms ?: true,
                        viaTelegram = rule?.viaTelegram ?: false,
                        telegramChats =
                            rule?.telegramChats.orEmpty().ifEmpty {
                                // Saved when there was only one chat, the first.
                                listOfNotNull(firstChat.takeIf { rule?.viaTelegram == true })
                            },
                        forwardCodes = rule?.forwardCodes ?: true,
                        recipients = rule?.recipients.orEmpty(),
                        senders = rule?.senders.orEmpty(),
                        texts = rule?.texts.orEmpty(),
                        receivingSim = rule?.receivingSim,
                        sendingSim = rule?.sendingSim ?: suggestedSim,
                    )
            }
        }

        fun onNameChange(value: String) = edit { it.copy(name = value) }

        fun onViaSmsChange(on: Boolean) = edit { it.copy(viaSms = on) }

        fun onViaTelegramChange(on: Boolean) = edit { it.copy(viaTelegram = on) }

        fun onTelegramChatChange(
            key: Long,
            on: Boolean,
        ) = edit { it.copy(telegramChats = if (on) it.telegramChats + key else it.telegramChats - key) }

        fun onForwardCodesChange(on: Boolean) = edit { it.copy(forwardCodes = on) }

        fun onReceivingSimChange(subscriptionId: Int?) = edit { it.copy(receivingSim = subscriptionId) }

        fun onSendingSimChange(subscriptionId: Int) = edit { it.copy(sendingSim = subscriptionId) }

        fun onRecipientInputChange(value: String) = edit { it.copy(recipientInput = value) }

        fun onSenderInputChange(value: String) = edit { it.copy(senderInput = value) }

        fun onTextInputChange(value: String) = edit { it.copy(textInput = value) }

        fun addRecipient() = edit { it.withRecipientInput() }

        fun addSender() = edit { it.withSenderInput() }

        fun addText() = edit { it.withTextInput() }

        fun pickRecipient(suggestion: ContactSuggestion) = edit { it.copy(recipientInput = suggestion.number).withRecipientInput() }

        fun pickSender(suggestion: ContactSuggestion) = edit { it.copy(senderInput = suggestion.number).withSenderInput() }

        fun removeRecipient(entry: String) = edit { it.copy(recipients = it.recipients - entry) }

        fun removeSender(entry: String) = edit { it.copy(senders = it.senders - entry) }

        fun removeText(entry: String) = edit { it.copy(texts = it.texts - entry) }

        fun consumeError() = state.update { it.copy(error = null) }

        fun save() {
            if (!state.value.loaded || state.value.saving || state.value.saved) return
            // Numbers count only with SMS on: hidden ones must not block saving.
            edit { (if (it.viaSms) it.withRecipientInput() else it).withSenderInput().withTextInput() }
            val draft = state.value
            if (draft.error != null) return
            val error =
                when {
                    !draft.viaSms && !draft.viaTelegram -> ForwardEditorError.NoWay
                    draft.viaSms && draft.recipients.isEmpty() -> ForwardEditorError.NoRecipient
                    draft.sendingSimMissing -> ForwardEditorError.NoSendingSim
                    draft.viaSms && draft.dualSim && draft.sendingSim == null -> ForwardEditorError.NoSendingSim
                    else -> null
                }
            if (error != null) {
                state.update { it.copy(error = error) }
                return
            }
            state.update { it.copy(saving = true) }
            viewModelScope.launch(ioDispatcher) {
                val account = telegram.account.first()
                val chats = if (draft.viaTelegram) draft.chosenChats(account) else emptyList()
                if (draft.viaTelegram && chats.isEmpty()) {
                    val problem = if (account?.connected == true) ForwardEditorError.NoChat else ForwardEditorError.TelegramNotConnected
                    state.update { it.copy(saving = false, error = problem) }
                    return@launch
                }
                val rule =
                    ForwardRule(
                        id = original?.id ?: UUID.randomUUID().toString(),
                        name = draft.name.trim().ifEmpty { defaultName(store.rules.first()) },
                        recipients = if (draft.viaSms) draft.recipients else emptyList(),
                        receivingSim = draft.receivingSim,
                        sendingSim = draft.sendingSim.takeIf { draft.viaSms },
                        senders = draft.senders,
                        texts = draft.texts,
                        enabled = original?.enabled ?: true,
                        viaSms = draft.viaSms,
                        viaTelegram = draft.viaTelegram,
                        telegramChats = chats,
                        forwardCodes = draft.forwardCodes,
                    )
                val result = store.save(rule)
                state.update {
                    when (result) {
                        ForwardSaveResult.Saved -> {
                            it.copy(saving = false, saved = true)
                        }

                        is ForwardSaveResult.Duplicate -> {
                            it.copy(saving = false, error = ForwardEditorError.Duplicate(result.existing.name))
                        }
                    }
                }
            }
        }

        private fun edit(change: (ForwardEditorState) -> ForwardEditorState) = state.update { change(it.copy(error = null)) }

        /** The first "Forward N" no other forward is called. */
        private fun defaultName(rules: List<ForwardRule>): String {
            val taken = rules.filter { it.id != ruleId }.mapTo(HashSet()) { it.name }
            return generateSequence(1) { it + 1 }
                .map { context.getString(R.string.auto_forward_default_name, it) }
                .first { it !in taken }
        }

        /** Several numbers may be typed or pasted at once, separated by commas. */
        private fun ForwardEditorState.withRecipientInput(): ForwardEditorState {
            val entries = recipientInput.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
            entries.firstOrNull { !ForwardRuleStore.isForwardable(it) }?.let {
                return copy(error = ForwardEditorError.InvalidRecipient(it))
            }
            return copy(
                recipients = (recipients + entries).distinctBy(ForwardRule::phoneKey),
                recipientInput = "",
            )
        }

        private fun ForwardEditorState.withSenderInput() = copy(senders = senders.plusEntry(senderInput), senderInput = "")

        private fun ForwardEditorState.withTextInput() = copy(texts = texts.plusEntry(textInput), textInput = "")

        private fun List<String>.plusEntry(input: String): List<String> {
            val entry = input.trim()
            return if (entry.isEmpty() || any { it.equals(entry, ignoreCase = true) }) this else this + entry
        }

        private fun suggestionsFor(
            contacts: ContactSuggestions,
            input: (ForwardEditorState) -> String,
        ): StateFlow<List<ContactSuggestion>> {
            val query: Flow<String> = state.map { input(it) }
            return contactSuggestionFeed(query, contacts::search)
                .flowOn(ioDispatcher)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
        }
    }
