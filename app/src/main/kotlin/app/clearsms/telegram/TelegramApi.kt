package app.clearsms.telegram

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.net.URL
import java.security.GeneralSecurityException
import javax.net.ssl.HttpsURLConnection

/** Why Telegram did not do what was asked. */
enum class TelegramError {
    /** No answer: no internet, or Telegram is unreachable. */
    OFFLINE,

    /** Something between the phone and Telegram, such as a filter on the network, reads the traffic. Nothing was sent. */
    NOT_SECURE,

    /** Telegram asks to try again later. */
    BUSY,

    /** The bot's key is wrong or was revoked. */
    BAD_TOKEN,

    /** The bot may not write to the chat: it was blocked, or the chat is gone. */
    CHAT_REFUSED,

    /** Another program is reading this bot's messages. */
    BOT_IN_USE,

    /** Telegram answered, but not with anything this app understands. */
    UNEXPECTED,
    ;

    /** Whether the same request may work later without the user doing anything. */
    val temporary: Boolean get() = this == OFFLINE || this == NOT_SECURE || this == BUSY
}

sealed interface TelegramResult<out T> {
    data class Ok<T>(
        val value: T,
    ) : TelegramResult<T>

    data class Failed(
        val error: TelegramError,
        /** The chat's new id, when a group was upgraded and Telegram gave it another one. */
        val movedTo: Long? = null,
    ) : TelegramResult<Nothing>
}

/** A chat that sent the bot this phone's link code. */
data class TelegramChat(
    val id: Long,
    val name: String,
    val group: Boolean = false,
)

data class HttpAnswer(
    val status: Int,
    val body: String,
)

/** Posts JSON; throws [IOException] when there is no answer. A seam for tests. */
fun interface TelegramTransport {
    fun post(
        url: String,
        json: String,
    ): HttpAnswer
}

/**
 * The only code in the app that uses the internet, and it talks to one host.
 *
 * The bot's key is part of every address, so no exception from here may be
 * logged or shown: its message can contain the address.
 */
class HttpsTelegramTransport : TelegramTransport {
    override fun post(
        url: String,
        json: String,
    ): HttpAnswer {
        val connection = URL(url).openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(json.toByteArray()) }
            val status = connection.responseCode
            val stream = if (status < 400) connection.inputStream else connection.errorStream
            return HttpAnswer(status, stream?.use { it.readBytes().decodeToString() }.orEmpty())
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val TIMEOUT_MS = 15_000
    }
}

/** The four calls of the Telegram Bot API this app needs. All of them block. */
class TelegramApi(
    private val transport: TelegramTransport,
) {
    /** The bot's user name, which also proves that [token] works. */
    fun botName(token: String): TelegramResult<String> =
        call(token, "getMe", JsonObject(emptyMap())) { result ->
            (result as? JsonObject)?.text("username")
        }

    /**
     * The chat, private or a group, that sent [botName] the [linkCode], or null
     * when none has yet. Anyone can find a bot and write to it, so only the code, which
     * is shown on this phone alone, tells the user's chat from a stranger's.
     */
    fun findChat(
        token: String,
        botName: String,
        linkCode: String,
    ): TelegramResult<TelegramChat?> {
        val query =
            buildJsonObject {
                // The newest ones: older unread messages must not hide the link.
                put("offset", -MAX_UPDATES)
                put("limit", MAX_UPDATES)
                putJsonArray("allowed_updates") { add(JsonPrimitive("message")) }
            }
        return when (val updates = call(token, "getUpdates", query) { it as? JsonArray }) {
            is TelegramResult.Failed -> {
                updates
            }

            is TelegramResult.Ok -> {
                TelegramResult.Ok(
                    updates.value.firstNotNullOfOrNull { linkedChat(it as? JsonObject, botName, linkCode) },
                )
            }
        }
    }

    /** Sends [text] as it is: no formatting, and no preview, so Telegram never opens a link from an SMS. */
    fun send(
        token: String,
        chatId: Long,
        text: String,
    ): TelegramResult<Unit> {
        val message =
            buildJsonObject {
                put("chat_id", chatId)
                put("text", text)
                putJsonObject("link_preview_options") { put("is_disabled", true) }
            }
        return call(token, "sendMessage", message, badRequest = TelegramError.CHAT_REFUSED) { }
    }

    private fun linkedChat(
        update: JsonObject?,
        botName: String,
        linkCode: String,
    ): TelegramChat? {
        val message = update?.get("message") as? JsonObject ?: return null
        val chat = message["chat"] as? JsonObject ?: return null
        // In a group the command names the bot it is meant for.
        val command = message.text("text")
        if (command != "/start $linkCode" && !command.equals("/start@$botName $linkCode", ignoreCase = true)) return null
        val id = (chat["id"] as? JsonPrimitive)?.longOrNull ?: return null
        when (chat.text("type")) {
            "private" -> Unit
            "group", "supergroup" -> return TelegramChat(id, chat.text("title").orEmpty(), group = true)
            else -> return null
        }
        val name = listOfNotNull(chat.text("first_name"), chat.text("last_name")).joinToString(" ")
        return TelegramChat(id, name.ifBlank { chat.text("username").orEmpty() })
    }

    private fun <T : Any> call(
        token: String,
        method: String,
        request: JsonObject,
        badRequest: TelegramError = TelegramError.UNEXPECTED,
        read: (result: Any?) -> T?,
    ): TelegramResult<T> {
        val answer =
            try {
                transport.post("https://$HOST/bot$token/$method", request.toString())
            } catch (e: IOException) {
                // A certificate that is not Telegram's; any other cause is a plain connection problem.
                val notSecure = generateSequence<Throwable>(e) { it.cause }.any { it is GeneralSecurityException }
                return TelegramResult.Failed(if (notSecure) TelegramError.NOT_SECURE else TelegramError.OFFLINE)
            } catch (_: SecurityException) {
                // Some systems let the user take internet access away from an app.
                return TelegramResult.Failed(TelegramError.OFFLINE)
            }
        val error =
            when (answer.status) {
                200 -> null
                400 -> badRequest
                401, 404 -> TelegramError.BAD_TOKEN
                403 -> TelegramError.CHAT_REFUSED
                409 -> TelegramError.BOT_IN_USE
                429, in 500..599 -> TelegramError.BUSY
                else -> TelegramError.UNEXPECTED
            }
        val reply =
            try {
                Json.parseToJsonElement(answer.body) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            }
        if (error != null) {
            val movedTo = ((reply?.get("parameters") as? JsonObject)?.get("migrate_to_chat_id") as? JsonPrimitive)?.longOrNull
            return TelegramResult.Failed(error, movedTo)
        }
        val value = reply?.takeIf { it.text("ok") == "true" }?.let { read(it["result"]) }
        return if (value == null) TelegramResult.Failed(TelegramError.UNEXPECTED) else TelegramResult.Ok(value)
    }

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

    companion object {
        const val HOST = "api.telegram.org"
        private const val MAX_UPDATES = 100
        private val TOKEN = Regex("""\d{5,}:[A-Za-z0-9_-]{30,}""")

        /** The bot key in [input], which may be BotFather's whole message; null when there is none. */
        fun findToken(input: String): String? = TOKEN.find(input)?.value
    }
}
