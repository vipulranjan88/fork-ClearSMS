package app.clearsms.telegram

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException

class TelegramApiTest {
    private val token = "123456789:" + "a".repeat(35)
    private var answer = HttpAnswer(200, """{"ok":true,"result":true}""")
    private var failure: Exception? = null
    private val requests = mutableListOf<Pair<String, String>>()
    private val api =
        TelegramApi { url, json ->
            requests += url to json
            failure?.let { throw it }
            answer
        }

    private fun update(
        text: String,
        type: String = "private",
        id: Long = 42,
        name: String = "Asha",
    ) = """{"update_id":1,"message":{"text":"$text","chat":{"id":$id,"type":"$type","first_name":"$name"}}}"""

    private fun find(vararg updates: String): TelegramResult<TelegramChat?> {
        answer = HttpAnswer(200, """{"ok":true,"result":[${updates.joinToString()}]}""")
        return api.findChat(token, "my_bot", "c0de")
    }

    @Test
    fun `a copy is sent as plain text without a link preview`() {
        assertThat(api.send(token, 42, "Fwd from X: <b>\"Hi\"</b>\nhttps://bank.example")).isEqualTo(TelegramResult.Ok(Unit))

        val (url, json) = requests.single()
        assertThat(url).isEqualTo("https://api.telegram.org/bot$token/sendMessage")
        assertThat(json).contains(""""chat_id":42""")
        assertThat(json).contains("""Fwd from X: <b>\"Hi\"</b>\nhttps://bank.example""")
        assertThat(json).contains(""""link_preview_options":{"is_disabled":true}""")
        assertThat(json).doesNotContain("parse_mode")
    }

    @Test
    fun `only a chat that sent the code is linked`() {
        assertThat(find()).isEqualTo(TelegramResult.Ok(null))
        val stranger = update("/start", id = 7, name = "Stranger")
        val guess = update("/start other", id = 8)
        val channel = update("/start c0de", type = "channel", id = -9)
        val otherBot = update("/start@other_bot c0de", type = "group", id = -8)
        assertThat(find(stranger, guess, channel, otherBot)).isEqualTo(TelegramResult.Ok(null))
        assertThat(find(update("/start c0de"), stranger)).isEqualTo(TelegramResult.Ok(TelegramChat(42, "Asha")))
    }

    @Test
    fun `a working key gives the bot's name`() {
        answer = HttpAnswer(200, """{"ok":true,"result":{"id":1,"username":"my_sms_bot"}}""")
        assertThat(api.botName(token)).isEqualTo(TelegramResult.Ok("my_sms_bot"))
    }

    @Test
    fun `every failure has a reason, and only passing ones are temporary`() {
        fun reason(status: Int): TelegramError {
            answer = HttpAnswer(status, "{}")
            return (api.send(token, 1, "x") as TelegramResult.Failed).error
        }
        assertThat(reason(401)).isEqualTo(TelegramError.BAD_TOKEN)
        assertThat(reason(400)).isEqualTo(TelegramError.CHAT_REFUSED)
        assertThat(reason(403)).isEqualTo(TelegramError.CHAT_REFUSED)
        assertThat(reason(409)).isEqualTo(TelegramError.BOT_IN_USE)
        assertThat(reason(429)).isEqualTo(TelegramError.BUSY)
        assertThat(reason(502)).isEqualTo(TelegramError.BUSY)
        assertThat(reason(302)).isEqualTo(TelegramError.UNEXPECTED)
        assertThat(reason(200)).isEqualTo(TelegramError.UNEXPECTED)
        answer = HttpAnswer(200, "<html>Sign in to the Wi-Fi</html>")
        assertThat(api.send(token, 1, "x")).isEqualTo(TelegramResult.Failed(TelegramError.UNEXPECTED))
        for (cause in listOf(IOException("https://api.telegram.org/bot$token"), SecurityException("no internet"))) {
            failure = cause
            assertThat(api.send(token, 1, "x")).isEqualTo(TelegramResult.Failed(TelegramError.OFFLINE))
        }
        assertThat(TelegramError.entries.filter { it.temporary }).containsExactly(
            TelegramError.OFFLINE,
            TelegramError.NOT_SECURE,
            TelegramError.BUSY,
        )
        failure = SSLHandshakeException("bad").apply { initCause(CertificateException("not Telegram's")) }
        assertThat(api.send(token, 1, "x")).isEqualTo(TelegramResult.Failed(TelegramError.NOT_SECURE))
    }

    @Test
    fun `the key is found in BotFather's whole message`() {
        assertThat(TelegramApi.findToken("Use this token to access the HTTP API:\n$token\nKeep your token secure")).isEqualTo(token)
        assertThat(TelegramApi.findToken(" $token ")).isEqualTo(token)
        assertThat(TelegramApi.findToken("123456789:short")).isNull()
        assertThat(TelegramApi.findToken("hello")).isNull()
    }

    /** The app is offline except for this: whoever adds a second use has to change this test. */
    @Test
    fun `nothing else in the app opens an internet connection`() {
        val network =
            Regex("""openConnection|openStream\(|\bSocket\(|java\.net\.(URL\b|http|Socket)|HttpURLConnection|DownloadManager|WebView""")
        val users =
            File("src/main/kotlin")
                .walkTopDown()
                .filter { it.extension == "kt" }
                .filter { file ->
                    file.readLines().any {
                        !it.trim().startsWith("*") && !it.trim().startsWith("//") &&
                            network.containsMatchIn(it)
                    }
                }.map { it.name }
                .toList()
        assertWithMessage("files using the internet").that(users).containsExactly("TelegramApi.kt")
        assertThat(TelegramApi.HOST).isEqualTo("api.telegram.org")
    }

    @Test
    fun `a group is linked by its title, and followed when Telegram gives it a new id`() {
        for (type in listOf("group", "supergroup")) {
            val update = """{"message":{"text":"/start@My_Bot c0de","chat":{"id":-5,"type":"$type","title":"Family"}}}"""
            assertThat(find(update)).isEqualTo(TelegramResult.Ok(TelegramChat(-5, "Family", group = true)))
        }
        answer = HttpAnswer(400, """{"ok":false,"error_code":400,"parameters":{"migrate_to_chat_id":-1005}}""")
        assertThat(api.send(token, -5, "x")).isEqualTo(TelegramResult.Failed(TelegramError.CHAT_REFUSED, movedTo = -1005))
    }
}
