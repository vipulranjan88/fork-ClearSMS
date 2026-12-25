package app.clearsms.data.forward

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.clearsms.data.backup.SettingsBackupManager
import app.clearsms.data.backup.UserRuleStore
import app.clearsms.data.db.RuleEntity
import app.clearsms.data.rules.RuleImporter
import app.clearsms.testing.InMemoryPreferencesDataStore
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
class ForwardRuleStoreTest {
    private val json = Json { ignoreUnknownKeys = true }

    private class Phone(
        json: Json,
    ) {
        val dataStore = InMemoryPreferencesDataStore()
        val store = ForwardRuleStore(dataStore, json)
        val backup =
            SettingsBackupManager(
                dataStore,
                json,
                "test",
                object : UserRuleStore {
                    override suspend fun userRules() = emptyList<RuleEntity>()

                    override suspend fun upsertUserRules(rules: List<RuleEntity>) = Unit
                },
                RuleImporter(json),
            )
    }

    private val rule =
        ForwardRule(
            "a",
            "Bank",
            listOf("+15550001111"),
            receivingSim = 1,
            sendingSim = 2,
            senders = listOf("HDFC"),
            texts = listOf("debited"),
        )

    @Test
    fun `rules are saved, replaced, switched and deleted`() =
        runBlocking<Unit> {
            val store = Phone(json).store
            assertThat(store.rules.first()).isEmpty()

            assertThat(store.save(rule)).isEqualTo(ForwardSaveResult.Saved)
            assertThat(store.save(rule.copy(name = "Renamed"))).isEqualTo(ForwardSaveResult.Saved)
            assertThat(store.rules.first()).containsExactly(rule.copy(name = "Renamed"))

            store.setEnabled("a", false)
            assertThat(
                store.rules
                    .first()
                    .single()
                    .enabled,
            ).isFalse()
            store.delete("a")
            assertThat(store.rules.first()).isEmpty()
        }

    @Test
    fun `an exact duplicate is refused, new or by editing, and nothing changes`() =
        runBlocking<Unit> {
            val store = Phone(json).store
            val other = rule.copy(id = "b", name = "Other", texts = listOf("credited"))
            store.save(rule)
            store.save(other)

            assertThat(store.save(rule.copy(id = "c", name = "Copy"))).isEqualTo(ForwardSaveResult.Duplicate(rule))
            assertThat(store.save(other.copy(texts = listOf("DEBITED")))).isEqualTo(ForwardSaveResult.Duplicate(rule))

            assertThat(store.rules.first()).containsExactly(rule, other).inOrder()
        }

    @Test
    fun `an unreadable stored value reads as no rules`() =
        runBlocking<Unit> {
            val phone = Phone(json)
            phone.dataStore.edit { it[stringPreferencesKey("auto_forward_rules")] = "{broken" }

            assertThat(phone.store.rules.first()).isEmpty()
        }

    private suspend fun Phone.export(): String = ByteArrayOutputStream().also { backup.exportTo(it) }.toString()

    private suspend fun Phone.restore(file: String) = backup.importFrom(ByteArrayInputStream(file.toByteArray()))

    @Test
    fun `a settings backup carries the rules and restores them switched off`() =
        runBlocking<Unit> {
            val file = Phone(json).apply { store.save(rule) }.export()
            val target = Phone(json)

            val result = target.restore(file)

            assertThat(result.applied).isEqualTo(1)
            assertThat(target.store.rules.first()).containsExactly(rule.copy(enabled = false))
        }

    @Test
    fun `restoring keeps the rules already here as they are, without duplicates`() =
        runBlocking<Unit> {
            val phone = Phone(json).apply { store.save(rule) }
            val file = phone.export()
            val added = rule.copy(id = "b", texts = emptyList())
            phone.store.save(added)

            phone.restore(file)

            assertThat(phone.store.rules.first()).containsExactly(rule, added).inOrder()
        }

    @Test
    fun `a damaged forwards section is skipped, and a file without one changes nothing`() =
        runBlocking<Unit> {
            val phone = Phone(json).apply { store.save(rule) }

            fun file(section: String) = """{"type":"clearsms-settings","formatVersion":2,"settings":{}$section}"""

            assertThat(phone.restore(file("")).skipped).isEqualTo(0)
            assertThat(phone.restore(file(""","autoForwards":"x"""")).skipped).isEqualTo(1)
            assertThat(phone.restore(file(""","autoForwards":[{"id":"z","name":"n","recipients":["12"]}]""")).skipped).isEqualTo(1)

            assertThat(phone.store.rules.first()).containsExactly(rule)
        }

    @Test
    fun `only full phone numbers can receive copies`() {
        assertThat(ForwardRuleStore.isForwardable("+91 98765 43210")).isTrue()
        listOf("", "56767", "HDFCBK", "12", "+1555000111122223333").forEach {
            assertThat(ForwardRuleStore.isForwardable(it)).isFalse()
        }
    }

    @Test
    fun `forwards saved before Telegram existed go by SMS`() {
        val store = ForwardRuleStore(InMemoryPreferencesDataStore(), Json)
        val old = Json.parseToJsonElement("""[{"id":"a","name":"Bank","recipients":["+15550001111"]}]""")

        with(store.fromJson(old)!!.single()) {
            assertThat(viaSms).isTrue()
            assertThat(viaTelegram).isFalse()
            assertThat(forwardCodes).isTrue()
        }
    }

    @Test
    fun `a file cannot bring a forward that goes nowhere`() {
        val store = ForwardRuleStore(InMemoryPreferencesDataStore(), Json)
        val telegram = ForwardRule("a", "T", emptyList(), viaSms = false, viaTelegram = true)

        assertThat(store.fromJson(store.toJson(listOf(telegram)))).containsExactly(telegram)
        assertThat(store.fromJson(store.toJson(listOf(telegram.copy(viaTelegram = false))))).isNull()
        assertThat(store.fromJson(store.toJson(listOf(telegram.copy(viaSms = true))))).isNull()
        assertThat(telegram.isDuplicateOf(telegram.copy(id = "b", viaTelegram = false, viaSms = true))).isFalse()
    }
}
