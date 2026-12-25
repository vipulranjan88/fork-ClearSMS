package app.clearsms.telegram

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.clearsms.diagnostics.Diag
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.SecureRandom

/** One chat the bot may write to. */
@Serializable
data class LinkedChat(
    /** What forwards refer to. Stays the same when Telegram gives the chat a new [id]. */
    val key: Long,
    val id: Long,
    val name: String,
    val group: Boolean = false,
    /** Why the last copy was given up; null once one arrives. */
    val lastFailure: TelegramError? = null,
)

/** The user's own Telegram bot, and the chats linked to it. */
@Serializable
data class TelegramAccount(
    val token: String,
    val botName: String,
    /** Sent by the next chat to be linked; see [TelegramApi.findChat]. Each one works once. */
    val linkCode: String,
    val chats: List<LinkedChat> = emptyList(),
    /** The only chat, as the first version of this feature stored it. */
    private val chatId: Long? = null,
    private val chatName: String = "",
    private val lastFailure: TelegramError? = null,
) {
    val connected: Boolean get() = chats.isNotEmpty()

    /** Opens the bot in Telegram; its Start button sends the link code. */
    val linkUrl: String get() = "https://t.me/$botName?start=$linkCode"

    /** Lets the user pick a group to add the bot to, which sends the link code there. */
    val groupLinkUrl: String get() = "https://t.me/$botName?startgroup=$linkCode"

    internal fun upgraded(): TelegramAccount =
        if (chatId ==
            null
        ) {
            this
        } else {
            copy(chats = listOf(LinkedChat(chatId, chatId, chatName)) + chats, chatId = null, chatName = "", lastFailure = null)
        }

    /** Keeps the key and the code out of anything that prints this. */
    override fun toString(): String = "TelegramAccount(chats=${chats.size})"
}

/**
 * The Telegram connection, in a DataStore file of its own: the settings backup
 * exports the settings file, and the bot's key must never end up in a backup.
 */
class TelegramStore(
    private val dataStore: DataStore<Preferences>,
) {
    val account: Flow<TelegramAccount?> = dataStore.data.map { decode(it[KEY]) }.distinctUntilChanged()

    /** Remembers a bot that works; its chats still have to be linked. */
    suspend fun startLinking(
        token: String,
        botName: String,
    ) = update { TelegramAccount(token, botName, newLinkCode()) }

    /** Links [chat], unless [account] was replaced or removed meanwhile. Its code is spent: the next chat needs a new one. */
    suspend fun link(
        account: TelegramAccount,
        chat: TelegramChat,
    ) = update { stored ->
        if (stored == null || stored.linkCode != account.linkCode) return@update stored
        val known = stored.chats.firstOrNull { it.id == chat.id }
        val linked = LinkedChat(known?.key ?: chat.id, chat.id, chat.name, chat.group)
        stored.copy(
            chats = if (known == null) stored.chats + linked else stored.chats.map { if (it.id == chat.id) linked else it },
            linkCode = newLinkCode(),
        )
    }

    suspend fun removeChat(key: Long) = update { stored -> stored?.copy(chats = stored.chats.filterNot { it.key == key }) }

    /** Notes how sending ended; [failure] null means it worked. */
    suspend fun noteResult(
        key: Long,
        failure: TelegramError?,
    ) = updateChat(key) { it.copy(lastFailure = failure) }

    /** Telegram gave the chat a new id. */
    suspend fun moveChat(
        key: Long,
        newId: Long,
    ) = updateChat(key) { it.copy(id = newId) }

    private suspend fun updateChat(
        key: Long,
        change: (LinkedChat) -> LinkedChat,
    ) = update { stored -> stored?.copy(chats = stored.chats.map { if (it.key == key) change(it) else it }) }

    suspend fun disconnect() = update { null }

    private suspend fun update(change: (TelegramAccount?) -> TelegramAccount?) {
        dataStore.edit { prefs ->
            when (val changed = change(decode(prefs[KEY]))) {
                null -> prefs.remove(KEY)
                else -> prefs[KEY] = Json.encodeToString(TelegramAccount.serializer(), changed)
            }
        }
    }

    private fun decode(stored: String?): TelegramAccount? =
        stored?.let {
            try {
                Json.decodeFromString(TelegramAccount.serializer(), it).upgraded()
            } catch (_: IllegalArgumentException) {
                // Not logged with its cause: the message quotes the stored text, key included.
                Diag.w(TAG, "stored Telegram connection unreadable")
                null
            }
        }

    private companion object {
        const val TAG = "TelegramStore"
        val KEY = stringPreferencesKey("account")

        fun newLinkCode(): String = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    }
}
