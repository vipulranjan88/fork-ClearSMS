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

/** The user's own Telegram bot, and the chat it writes to once that is linked. */
@Serializable
data class TelegramAccount(
    val token: String,
    val botName: String,
    /** Sent by the user's chat when they press Start; see [TelegramApi.findChat]. */
    val linkCode: String,
    val chatId: Long? = null,
    val chatName: String = "",
    /** Why the last copy was given up; null once one arrives. */
    val lastFailure: TelegramError? = null,
) {
    val connected: Boolean get() = chatId != null

    /** Opens the bot in Telegram; its Start button sends the link code. */
    val linkUrl: String get() = "https://t.me/$botName?start=$linkCode"

    /** Keeps the key and the code out of anything that prints this. */
    override fun toString(): String = "TelegramAccount(connected=$connected)"
}

/**
 * The Telegram connection, in a DataStore file of its own: the settings backup
 * exports the settings file, and the bot's key must never end up in a backup.
 */
class TelegramStore(
    private val dataStore: DataStore<Preferences>,
) {
    val account: Flow<TelegramAccount?> = dataStore.data.map { decode(it[KEY]) }.distinctUntilChanged()

    /** Remembers a bot that works; its chat still has to be linked. */
    suspend fun startLinking(
        token: String,
        botName: String,
    ) = update { TelegramAccount(token, botName, newLinkCode()) }

    /** Links [chat], unless the bot was replaced or removed since [token] was read. */
    suspend fun link(
        token: String,
        chat: TelegramChat,
    ) = update { it?.takeIf { stored -> stored.token == token }?.copy(chatId = chat.id, chatName = chat.name, lastFailure = null) ?: it }

    /** Notes how sending with [token] ended; [failure] null means it worked. */
    suspend fun noteResult(
        token: String,
        failure: TelegramError?,
    ) = update { if (it?.token == token) it.copy(lastFailure = failure) else it }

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
                Json.decodeFromString(TelegramAccount.serializer(), it)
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
