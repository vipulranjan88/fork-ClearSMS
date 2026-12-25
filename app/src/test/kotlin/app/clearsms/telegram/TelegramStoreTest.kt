package app.clearsms.telegram

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.clearsms.testing.InMemoryPreferencesDataStore
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test

class TelegramStoreTest {
    private val memory = InMemoryPreferencesDataStore()
    private val store = TelegramStore(memory)

    private suspend fun account() = store.account.first()!!

    @Test
    fun `a chat connected with the first version is kept and can be joined by others`() =
        runBlocking<Unit> {
            memory.edit {
                it[stringPreferencesKey("account")] =
                    """{"token":"t","botName":"bot","linkCode":"c","chatId":42,"chatName":"Asha","lastFailure":"BUSY"}"""
            }
            assertThat(account().chats).containsExactly(LinkedChat(42, 42, "Asha"))

            store.link(account(), TelegramChat(-5, "Family", group = true))
            assertThat(account().chats.map { it.name }).containsExactly("Asha", "Family").inOrder()
            store.removeChat(42)
            assertThat(account().chats.map { it.name }).containsExactly("Family")
        }

    @Test
    fun `a link code works once, and linking a chat again only renames it`() =
        runBlocking<Unit> {
            store.startLinking("t", "bot")
            val first = account()
            store.link(first, TelegramChat(42, "Asha"))
            store.link(first, TelegramChat(7, "Stranger"))
            assertThat(account().linkCode).isNotEqualTo(first.linkCode)
            store.link(account(), TelegramChat(42, "Asha R"))

            assertThat(account().chats).containsExactly(LinkedChat(42, 42, "Asha R"))
            assertThat(account().groupLinkUrl).isEqualTo("https://t.me/bot?startgroup=${account().linkCode}")
        }
}
