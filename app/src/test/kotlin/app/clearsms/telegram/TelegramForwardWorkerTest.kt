package app.clearsms.telegram

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import app.clearsms.diagnostics.Diag
import app.clearsms.testing.InMemoryPreferencesDataStore
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class TelegramForwardWorkerTest {
    private val token = "123456789:" + "S".repeat(35)
    private val store = TelegramStore(InMemoryPreferencesDataStore())
    private var status = 200
    private var movedTo: Long? = null
    private val sent = mutableListOf<String>()
    private val api =
        TelegramApi { _, json ->
            sent += json
            val moved = movedTo?.takeIf { !json.contains(""""chat_id":$it,""") }
            if (moved != null) {
                HttpAnswer(400, """{"ok":false,"parameters":{"migrate_to_chat_id":$moved}}""")
            } else {
                HttpAnswer(status, """{"ok":true,"result":{}}""")
            }
        }

    private fun connect() =
        runBlocking {
            store.startLinking(token, "bot")
            store.link(store.account.first()!!, TelegramChat(42, "Asha"))
            store.link(store.account.first()!!, TelegramChat(-5, "Family", group = true))
        }

    private fun account() = runBlocking { store.account.first() }

    private fun failure(key: Long = 42) = account()!!.chats.single { it.key == key }.lastFailure

    private fun run(
        queuedAt: Long = System.currentTimeMillis(),
        chat: Long = 42,
    ): ListenableWorker.Result {
        val factory =
            object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters,
                ) = TelegramForwardWorker(appContext, workerParameters, store, TelegramSender(store, api, Dispatchers.IO))
            }
        val worker =
            TestListenableWorkerBuilder<TelegramForwardWorker>(ApplicationProvider.getApplicationContext<Context>())
                .setInputData(TelegramForwardWorker.request("Fwd from X: secret text", chat, queuedAt).workSpec.input)
                .setWorkerFactory(factory)
                .build()
        return runBlocking { worker.doWork() }
    }

    @Test
    fun `a copy goes to the linked chat and clears an earlier failure`() {
        connect()
        runBlocking { store.noteResult(42, TelegramError.CHAT_REFUSED) }

        assertThat(run()).isEqualTo(ListenableWorker.Result.success())
        assertThat(sent.single()).contains(""""chat_id":42""")
        assertThat(failure()).isNull()
    }

    @Test
    fun `nothing is sent before a chat is linked or after disconnecting`() {
        assertThat(run()).isEqualTo(ListenableWorker.Result.failure())
        runBlocking { store.startLinking(token, "bot") }
        assertThat(run()).isEqualTo(ListenableWorker.Result.failure())
        connect()
        runBlocking { store.disconnect() }
        assertThat(run()).isEqualTo(ListenableWorker.Result.failure())
        assertThat(sent).isEmpty()
    }

    @Test
    fun `a passing problem is retried for a day, a lasting one is shown at once`() {
        connect()
        status = 503
        assertThat(run()).isEqualTo(ListenableWorker.Result.retry())
        assertThat(failure()).isNull()
        assertThat(run(queuedAt = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(25))).isEqualTo(ListenableWorker.Result.failure())
        assertThat(failure()).isEqualTo(TelegramError.BUSY)
        status = 403
        assertThat(run()).isEqualTo(ListenableWorker.Result.failure())
        assertThat(failure()).isEqualTo(TelegramError.CHAT_REFUSED)
    }

    @Test
    fun `neither the key nor the message reaches the log`() {
        connect()
        status = 403
        run()
        status = 200
        run()

        val log = Diag.buffer.snapshot().joinToString("\n") { it.toString() }
        assertThat(log).contains("copy sent")
        assertThat(log).doesNotContain("SSSS")
        assertThat(log).doesNotContain("secret text")
        assertThat(account().toString()).doesNotContain("SSSS")
    }

    @Test
    fun `the request waits for internet`() {
        val spec = TelegramForwardWorker.request("x", 42, 0).workSpec
        assertThat(spec.constraints.requiredNetworkType).isEqualTo(NetworkType.CONNECTED)
        assertThat(spec.expedited).isTrue()
    }

    @Test
    fun `a long message is split into pieces that fit, with nothing lost`() {
        val text = "a".repeat(2_999) + "😀" + "अ".repeat(6_500)
        val parts = TelegramForwardWorker.split(text)

        assertThat(parts.joinToString("")).isEqualTo(text)
        assertThat(parts[0]).hasLength(2_999)
        // Building the request fails when a piece is over WorkManager's limit.
        parts.forEach { TelegramForwardWorker.request(it, 42, 0) }
        assertThat(TelegramForwardWorker.split("short")).containsExactly("short")
    }

    @Test
    fun `each chat gets its own copy, and a removed one gets nothing`() {
        connect()
        assertThat(run(chat = -5)).isEqualTo(ListenableWorker.Result.success())
        assertThat(sent.single()).contains(""""chat_id":-5""")
        status = 403
        run(chat = -5)
        assertThat(failure(-5)).isEqualTo(TelegramError.CHAT_REFUSED)
        assertThat(failure(42)).isNull()

        runBlocking { store.removeChat(-5) }
        sent.clear()
        assertThat(run(chat = -5)).isEqualTo(ListenableWorker.Result.failure())
        assertThat(sent).isEmpty()
    }

    @Test
    fun `a group that moved is followed, and forwards still find it`() {
        connect()
        movedTo = -1005
        assertThat(run(chat = -5)).isEqualTo(ListenableWorker.Result.success())
        assertThat(sent).hasSize(2)
        val group = account()!!.chats.single { it.group }
        assertThat(group.id).isEqualTo(-1005)
        assertThat(group.key).isEqualTo(-5)
    }
}
