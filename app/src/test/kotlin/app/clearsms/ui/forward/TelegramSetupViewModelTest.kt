package app.clearsms.ui.forward

import app.clearsms.telegram.HttpAnswer
import app.clearsms.telegram.TelegramApi
import app.clearsms.telegram.TelegramError
import app.clearsms.telegram.TelegramSender
import app.clearsms.telegram.TelegramStore
import app.clearsms.testing.InMemoryPreferencesDataStore
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TelegramSetupViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val token = "123456789:" + "a".repeat(35)
    private val store = TelegramStore(InMemoryPreferencesDataStore())
    private var updates = "[]"
    private var status = 200
    private val api =
        TelegramApi { url, _ ->
            val result =
                when (url.substringAfterLast('/')) {
                    "getMe" -> """{"username":"my_bot"}"""
                    "getUpdates" -> updates
                    else -> "{}"
                }
            HttpAnswer(status, """{"ok":true,"result":$result}""")
        }

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun account() = runBlocking { store.account.first() }

    private fun TelegramSetupViewModel.state() = runBlocking { uiState.first { it.loaded && !it.busy } }

    @Test
    fun `key, Start, connected, test, disconnected`() {
        val setup = TelegramSetupViewModel(store, api, TelegramSender(store, api, dispatcher), dispatcher)
        setup.onKeyChange("nonsense")
        setup.submitKey()
        assertThat(setup.state().notice).isEqualTo(TelegramNotice.NotAKey)

        setup.onKeyChange("Use this token:\n$token")
        setup.submitKey()
        val code = account()!!.linkCode
        assertThat(code).hasLength(32)
        assertThat(account()!!.linkUrl).isEqualTo("https://t.me/my_bot?start=$code")
        assertThat(setup.state().keyInput).isEmpty()

        setup.checkLink(quiet = true)
        assertThat(setup.state().notice).isNull()
        setup.checkLink()
        assertThat(setup.state().notice).isEqualTo(TelegramNotice.NotStarted)
        assertThat(account()!!.connected).isFalse()

        updates = """[{"message":{"text":"/start $code","chat":{"id":42,"type":"private","first_name":"Asha"}}}]"""
        setup.checkLink(quiet = true)
        assertThat(setup.state().notice).isEqualTo(TelegramNotice.Linked("Asha"))
        val chat = account()!!.chats.single()
        assertThat(chat.id).isEqualTo(42)
        assertThat(chat.name).isEqualTo("Asha")

        setup.sendTest(chat, "hi")
        assertThat(setup.state().notice).isEqualTo(TelegramNotice.TestSent)
        setup.disconnect()
        assertThat(account()).isNull()
    }

    @Test
    fun `a refused key is not kept`() {
        status = 401
        val setup = TelegramSetupViewModel(store, api, TelegramSender(store, api, dispatcher), dispatcher)
        setup.onKeyChange(token)
        setup.submitKey()

        assertThat(setup.state().notice).isEqualTo(TelegramNotice.Failed(TelegramError.BAD_TOKEN))
        assertThat(account()).isNull()
    }
}
