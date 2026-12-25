package app.clearsms.ui.forward

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import app.clearsms.data.forward.ForwardRule
import app.clearsms.data.forward.ForwardRuleStore
import app.clearsms.sms.SimInfo
import app.clearsms.sms.SubscriptionSource
import app.clearsms.telegram.TelegramChat
import app.clearsms.telegram.TelegramStore
import app.clearsms.testing.InMemoryPreferencesDataStore
import app.clearsms.ui.composemsg.ContactSuggestions
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ForwardEditorViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val store = ForwardRuleStore(InMemoryPreferencesDataStore(), Json)
    private val telegram = TelegramStore(InMemoryPreferencesDataStore())
    private var sims = listOf(SimInfo(1, 0, "Airtel"), SimInfo(2, 1, "Jio"))

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun editor(ruleId: String = ""): ForwardEditorViewModel {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val subscriptions =
            object : SubscriptionSource {
                override fun activeSims() = sims

                override fun defaultSmsSubscriptionId() = 2

                override fun defaultDataSubscriptionId(): Int? = null
            }
        return ForwardEditorViewModel(
            SavedStateHandle(mapOf("ruleId" to ruleId)),
            context,
            store,
            subscriptions,
            telegram,
            ContactSuggestions(context),
            dispatcher,
        )
    }

    private fun rules(): List<ForwardRule> = runBlocking { store.rules.first() }

    @Test
    fun `a new forward starts named, with the default SIM chosen on a dual-SIM phone`() {
        val state = editor().uiState.value

        assertThat(state.name).isEqualTo("Forward 1")
        assertThat(state.dualSim).isTrue()
        assertThat(state.sendingSim).isEqualTo(2)
        assertThat(state.receivingSim).isNull()
        assertThat(state.forwardsEverything).isTrue()
    }

    @Test
    fun `with one SIM no SIM is asked or stored`() {
        sims = sims.take(1)
        val editor = editor()
        assertThat(editor.uiState.value.dualSim).isFalse()
        editor.onRecipientInputChange("+15550001111")
        editor.save()

        assertThat(rules().single().sendingSim).isNull()
    }

    @Test
    fun `everything entered is saved, including what was typed but not added`() {
        val editor = editor()
        editor.onNameChange("  Bank to Asha ")
        editor.onRecipientInputChange("+15550001111, +15550002222")
        editor.addRecipient()
        editor.onRecipientInputChange("+15550003333")
        editor.onSendingSimChange(1)
        editor.onReceivingSimChange(2)
        editor.onSenderInputChange("HDFC")
        editor.onTextInputChange("debited")
        editor.save()

        assertThat(editor.uiState.value.saved).isTrue()
        with(rules().single()) {
            assertThat(name).isEqualTo("Bank to Asha")
            assertThat(recipients).containsExactly("+15550001111", "+15550002222", "+15550003333").inOrder()
            assertThat(sendingSim).isEqualTo(1)
            assertThat(receivingSim).isEqualTo(2)
            assertThat(senders).containsExactly("HDFC")
            assertThat(texts).containsExactly("debited")
            assertThat(enabled).isTrue()
        }
    }

    @Test
    fun `default names take the first free number, and a cleared name gets one`() {
        runBlocking {
            store.save(ForwardRule("a", "Forward 1", listOf("+15550001111")))
            store.save(ForwardRule("b", "Forward 3", listOf("+15550002222")))
        }
        val editor = editor()
        assertThat(editor.uiState.value.name).isEqualTo("Forward 2")
        editor.onNameChange(" ")
        editor.onRecipientInputChange("+15550003333")
        editor.save()

        assertThat(rules().last().name).isEqualTo("Forward 2")
    }

    @Test
    fun `a forward needs a full phone number`() {
        val editor = editor()
        editor.save()
        assertThat(editor.uiState.value.error).isEqualTo(ForwardEditorError.NoRecipient)

        editor.onRecipientInputChange("56767")
        editor.save()
        assertThat(editor.uiState.value.error).isEqualTo(ForwardEditorError.InvalidRecipient("56767"))
        assertThat(rules()).isEmpty()
    }

    @Test
    fun `an exact duplicate is refused by name and can be fixed`() {
        runBlocking { store.save(ForwardRule("a", "Bank", listOf("+15550001111"), sendingSim = 2)) }
        val editor = editor()
        editor.onRecipientInputChange("+1 555 000 1111")
        editor.save()
        assertThat(editor.uiState.value.error).isEqualTo(ForwardEditorError.Duplicate("Bank"))
        assertThat(rules()).hasSize(1)

        editor.onTextInputChange("OTP")
        editor.save()
        assertThat(editor.uiState.value.saved).isTrue()
        assertThat(rules()).hasSize(2)
    }

    @Test
    fun `editing keeps the id and the switch`() {
        val rule = ForwardRule("a", "Bank", listOf("+15550001111"), sendingSim = 1, enabled = false)
        runBlocking { store.save(rule) }
        val editor = editor("a")
        assertThat(editor.uiState.value.isNew).isFalse()
        editor.onNameChange("Renamed")
        editor.save()

        assertThat(rules()).containsExactly(rule.copy(name = "Renamed"))
    }

    @Test
    fun `a chosen SIM that left the phone must be chosen again`() {
        runBlocking { store.save(ForwardRule("a", "Bank", listOf("+15550001111"), sendingSim = 9)) }
        val editor = editor("a")
        editor.save()
        assertThat(editor.uiState.value.error).isEqualTo(ForwardEditorError.NoSendingSim)

        editor.onSendingSimChange(1)
        editor.save()
        assertThat(rules().single().sendingSim).isEqualTo(1)
    }

    private fun connectTelegram() =
        runBlocking {
            telegram.startLinking("key", "bot")
            telegram.link(telegram.account.first()!!, TelegramChat(42, "Asha"))
        }

    @Test
    fun `SMS is the default way, and one way has to be chosen`() {
        connectTelegram()
        val editor = editor()
        assertThat(editor.uiState.value.viaSms).isTrue()
        assertThat(editor.uiState.value.viaTelegram).isFalse()
        editor.onViaSmsChange(false)
        editor.save()
        assertThat(editor.uiState.value.error).isEqualTo(ForwardEditorError.NoWay)
        assertThat(rules()).isEmpty()

        editor.onViaTelegramChange(true)
        editor.save()
        assertThat(editor.uiState.value.saved).isTrue()
    }

    @Test
    fun `Telegram alone needs no number or SIM, and drops what SMS had`() {
        connectTelegram()
        val editor = editor()
        editor.onRecipientInputChange("not a number")
        editor.onViaSmsChange(false)
        editor.onViaTelegramChange(true)
        editor.save()

        with(rules().single()) {
            assertThat(viaSms).isFalse()
            assertThat(viaTelegram).isTrue()
            assertThat(recipients).isEmpty()
            assertThat(sendingSim).isNull()
            assertThat(telegramChats).containsExactly(42L)
        }
    }

    @Test
    fun `both ways are saved, and SMS still needs a number`() {
        connectTelegram()
        val editor = editor()
        editor.onViaTelegramChange(true)
        editor.save()
        assertThat(editor.uiState.value.error).isEqualTo(ForwardEditorError.NoRecipient)
        editor.onRecipientInputChange("+15550001111")
        editor.save()

        assertThat(rules().single().viaSms).isTrue()
        assertThat(editor(rules().single().id).uiState.value.viaTelegram).isTrue()
    }

    @Test
    fun `Telegram cannot be saved until it is connected`() {
        runBlocking { telegram.startLinking("key", "bot") }
        val editor = editor()
        editor.onRecipientInputChange("+15550001111")
        editor.onViaTelegramChange(true)
        editor.save()
        assertThat(editor.uiState.value.error).isEqualTo(ForwardEditorError.TelegramNotConnected)
        assertThat(rules()).isEmpty()

        connectTelegram()
        editor.save()
        assertThat(editor.uiState.value.saved).isTrue()
    }

    @Test
    fun `with several chats one has to be chosen, and a removed one is dropped on saving`() {
        connectTelegram()
        runBlocking {
            telegram.link(telegram.account.first()!!, TelegramChat(-5, "Family", group = true))
            telegram.link(telegram.account.first()!!, TelegramChat(-6, "Work", group = true))
        }
        val editor = editor()
        editor.onViaSmsChange(false)
        editor.onViaTelegramChange(true)
        editor.save()
        assertThat(editor.uiState.value.error).isEqualTo(ForwardEditorError.NoChat)

        editor.onTelegramChatChange(-5, true)
        editor.onTelegramChatChange(-6, true)
        editor.onTelegramChatChange(42, true)
        editor.onTelegramChatChange(42, false)
        editor.save()
        assertThat(rules().single().telegramChats).containsExactly(-5L, -6L)

        runBlocking { telegram.removeChat(-5) }
        val again = editor(rules().single().id)
        again.save()
        assertThat(rules().single().telegramChats).containsExactly(-6L)
    }

    @Test
    fun `a Telegram forward from when there was one chat opens with that chat chosen`() {
        connectTelegram()
        runBlocking {
            telegram.link(telegram.account.first()!!, TelegramChat(-5, "Family", group = true))
            store.save(ForwardRule("a", "Old", emptyList(), viaSms = false, viaTelegram = true))
        }
        assertThat(editor("a").uiState.value.telegramChats).containsExactly(42L)
    }

    @Test
    fun `codes are forwarded unless switched off`() {
        val editor = editor()
        assertThat(editor.uiState.value.forwardCodes).isTrue()
        editor.onForwardCodesChange(false)
        editor.onRecipientInputChange("+15550001111")
        editor.save()

        assertThat(rules().single().forwardCodes).isFalse()
        assertThat(editor(rules().single().id).uiState.value.forwardCodes).isFalse()
    }
}
