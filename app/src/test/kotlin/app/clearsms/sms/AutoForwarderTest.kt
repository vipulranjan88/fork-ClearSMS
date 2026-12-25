package app.clearsms.sms

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.db.DeliveryStatus
import app.clearsms.data.forward.ForwardRule
import app.clearsms.data.forward.ForwardRuleStore
import app.clearsms.telegram.TelegramChat
import app.clearsms.telegram.TelegramStore
import app.clearsms.testing.FakeSmsGateway
import app.clearsms.testing.InMemoryPreferencesDataStore
import app.clearsms.ui.common.UiPrefs
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

/** Auto-forwarding through the real send path, up to the radio. */
@RunWith(RobolectricTestRunner::class)
class AutoForwarderTest {
    private lateinit var db: ClearSmsDatabase
    private val gateway = FakeSmsGateway()
    private var brokenStorage = false
    private val memory = InMemoryPreferencesDataStore()
    private val store =
        ForwardRuleStore(
            object : DataStore<Preferences> by memory {
                override val data = memory.data.onEach { if (brokenStorage) throw IOException("disk") }
            },
            Json,
        )
    private val telegram = mutableListOf<String>()
    private val telegramStore = TelegramStore(InMemoryPreferencesDataStore())
    private var telegramBroken = false
    private var sims = listOf(SimInfo(1, 0, "Airtel"), SimInfo(2, 1, "Jio"))
    private var defaultSim: Int? = 2
    private lateinit var forwarder: AutoForwarder

    private val rule = ForwardRule("a", "Bank", listOf("+15550001111"), sendingSim = 1, senders = listOf("HDFC"))

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, ClearSmsDatabase::class.java).allowMainThreadQueries().build()
        val smsSender =
            SmsSender(context, db.messageDao(), TelephonyWriter(context), UiPrefs(InMemoryPreferencesDataStore()), Dispatchers.IO, gateway)
        val subscriptions =
            object : SubscriptionSource {
                override fun activeSims() = sims

                override fun defaultSmsSubscriptionId() = defaultSim

                override fun defaultDataSubscriptionId(): Int? = null
            }
        forwarder =
            AutoForwarder(
                store,
                smsSender,
                subscriptions,
                { text, chats ->
                    if (telegramBroken) throw IOException("work database")
                    telegram += "$text -> $chats"
                },
                telegramStore,
            )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun receive(
        isCode: Boolean = false,
        sender: String = "VM-HDFCBK",
        body: String = "Rs 500 debited",
    ) = forwarder.onReceived(sender, body, subscriptionId = 2, isCode)

    @Test
    fun `a matching message goes out from the chosen SIM and shows as a sent message`() =
        runBlocking<Unit> {
            store.save(rule)

            receive()

            val send = gateway.sends.single()
            assertThat(send.destination).isEqualTo("+15550001111")
            assertThat(send.subscriptionId).isEqualTo(1)
            assertThat(send.parts.joinToString("")).isEqualTo("Fwd from VM-HDFCBK (SIM 2): Rs 500 debited")
            val row = db.messageDao().getAll().single()
            assertThat(row.isOutgoing).isTrue()
            assertThat(row.sender).isEqualTo("+15550001111")
            assertThat(row.deliveryStatus).isEqualTo(DeliveryStatus.SENDING)
        }

    @Test
    fun `nothing is sent without a matching rule`() =
        runBlocking<Unit> {
            receive()
            store.save(rule)
            receive(sender = "ICICI")

            assertThat(gateway.sends).isEmpty()
        }

    @Test
    fun `a chosen SIM that is gone is not replaced by the other one`() =
        runBlocking<Unit> {
            store.save(rule)
            sims = listOf(SimInfo(2, 1, "Jio"))

            receive()

            assertThat(gateway.sends).isEmpty()
        }

    @Test
    fun `without a choice the default SIM sends`() =
        runBlocking<Unit> {
            store.save(rule.copy(sendingSim = null))
            receive()
            sims = listOf(SimInfo(1, 0, "Airtel"))
            receive()

            assertThat(gateway.sends.map { it.subscriptionId }).containsExactly(2, null).inOrder()
        }

    @Test
    fun `a SIM list that cannot be read does not stop forwarding`() =
        runBlocking<Unit> {
            store.save(rule)
            sims = emptyList()

            receive()

            assertThat(gateway.sends.single().subscriptionId).isEqualTo(1)
        }

    @Test
    fun `a failure never reaches the caller`() =
        runBlocking<Unit> {
            store.save(rule)
            brokenStorage = true
            receive()
        }

    @Test
    fun `a Telegram forward queues one copy and sends no SMS`() =
        runBlocking<Unit> {
            linkChat()
            store.save(rule.copy(recipients = emptyList(), sendingSim = null, viaSms = false, viaTelegram = true))
            store.save(rule.copy(id = "b", recipients = emptyList(), senders = emptyList(), viaSms = false, viaTelegram = true))

            receive()

            assertThat(telegram).containsExactly("Fwd from VM-HDFCBK (SIM 2 - Jio): Rs 500 debited -> [42]")
            assertThat(gateway.sends).isEmpty()
        }

    @Test
    fun `with both ways on, a Telegram problem does not stop the SMS`() =
        runBlocking<Unit> {
            linkChat()
            store.save(rule.copy(viaTelegram = true))
            receive()
            telegramBroken = true
            receive()

            assertThat(telegram).hasSize(1)
            assertThat(gateway.sends).hasSize(2)
        }

    @Test
    fun `an SMS forward sends nothing to Telegram, nor does a message that does not match or was forwarded`() =
        runBlocking<Unit> {
            store.save(rule)
            store.save(rule.copy(id = "b", senders = listOf("ICICI"), viaTelegram = true))
            store.save(rule.copy(id = "c", senders = listOf("+15559990000"), viaTelegram = true))
            store.save(rule.copy(id = "d", senders = listOf("SBI"), viaTelegram = true, enabled = false))

            receive()
            receive(sender = "+15559990000", body = "Fwd from HDFC: hello")
            receive(sender = "SBI")

            assertThat(telegram).isEmpty()
        }

    private suspend fun linkChat() {
        telegramStore.startLinking("key", "bot")
        telegramStore.link(telegramStore.account.first()!!, TelegramChat(42, "Asha"))
    }

    @Test
    fun `codes are left out where the forward says so, for both ways`() =
        runBlocking<Unit> {
            linkChat()
            store.save(rule.copy(viaTelegram = true, forwardCodes = false))
            receive(isCode = true)
            assertThat(gateway.sends).isEmpty()
            assertThat(telegram).isEmpty()

            receive()
            assertThat(gateway.sends).hasSize(1)
            assertThat(telegram).hasSize(1)
        }

    @Test
    fun `with one SIM the copy does not name it`() =
        runBlocking<Unit> {
            store.save(rule.copy(sendingSim = null))
            sims = listOf(SimInfo(2, 1, "Jio"))
            receive()

            assertThat(
                gateway.sends
                    .single()
                    .parts
                    .joinToString(""),
            ).isEqualTo("Fwd from VM-HDFCBK: Rs 500 debited")
        }
}
