package app.clearsms.data.forward

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.clearsms.diagnostics.Diag
import app.clearsms.sms.SenderRepliability
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Outcome of [ForwardRuleStore.save]. */
sealed interface ForwardSaveResult {
    data object Saved : ForwardSaveResult

    /** Nothing was written: [existing] already forwards exactly the same thing. */
    data class Duplicate(
        val existing: ForwardRule,
    ) : ForwardSaveResult
}

/**
 * The user's auto-forwards, kept as one JSON value in the settings DataStore.
 * Every change is a single DataStore edit, so the duplicate check always runs
 * against what is really stored.
 */
class ForwardRuleStore(
    private val dataStore: DataStore<Preferences>,
    private val json: Json,
) {
    val rules: Flow<List<ForwardRule>> = dataStore.data.map { decode(it[KEY]) }.distinctUntilChanged()

    /** Adds [rule], or replaces the one with its id. */
    suspend fun save(rule: ForwardRule): ForwardSaveResult {
        var result: ForwardSaveResult = ForwardSaveResult.Saved
        update { stored ->
            val duplicate = stored.firstOrNull { it.id != rule.id && it.isDuplicateOf(rule) }
            when {
                duplicate != null -> {
                    result = ForwardSaveResult.Duplicate(duplicate)
                    stored
                }

                stored.any { it.id == rule.id } -> {
                    stored.map { if (it.id == rule.id) rule else it }
                }

                else -> {
                    stored + rule
                }
            }
        }
        return result
    }

    suspend fun setEnabled(
        id: String,
        enabled: Boolean,
    ) = update { stored -> stored.map { if (it.id == id) it.copy(enabled = enabled) else it } }

    suspend fun delete(id: String) = update { stored -> stored.filterNot { it.id == id } }

    /**
     * Adds the rules of a backup file, each switched OFF: a file must never
     * start sending someone's messages by itself. Stored rules are untouched,
     * and a rule that is already here is not added twice.
     */
    suspend fun restore(restored: List<ForwardRule>) =
        update { stored ->
            restored.fold(stored) { rules, rule ->
                if (rules.any { it.id == rule.id || it.isDuplicateOf(rule) }) rules else rules + rule.copy(enabled = false)
            }
        }

    fun toJson(rules: List<ForwardRule>): JsonElement = json.encodeToJsonElement(SERIALIZER, rules)

    /** The rules in [element], or null when it is not a valid list of them. */
    fun fromJson(element: JsonElement): List<ForwardRule>? =
        try {
            json.decodeFromJsonElement(SERIALIZER, element).takeIf { rules -> rules.all(::isUsable) }
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun isUsable(rule: ForwardRule): Boolean =
        rule.id.isNotBlank() &&
            (rule.viaSms || rule.viaTelegram) &&
            rule.viaSms == rule.recipients.isNotEmpty() &&
            rule.recipients.all(::isForwardable) &&
            (rule.senders + rule.texts).none { it.isBlank() }

    private suspend fun update(change: (List<ForwardRule>) -> List<ForwardRule>) {
        dataStore.edit { prefs -> prefs[KEY] = json.encodeToString(SERIALIZER, change(decode(prefs[KEY]))) }
    }

    private fun decode(stored: String?): List<ForwardRule> {
        if (stored == null) return emptyList()
        return try {
            json.decodeFromString(SERIALIZER, stored)
        } catch (e: SerializationException) {
            Diag.e(TAG, "stored forwards unreadable", e)
            emptyList()
        }
    }

    companion object {
        private const val TAG = "ForwardRuleStore"
        private val KEY = stringPreferencesKey("auto_forward_rules")
        private val SERIALIZER = ListSerializer(ForwardRule.serializer())

        /**
         * Whether copies may go to [number]: full phone numbers only. A short
         * code is a service, often a paid one, and nobody confirms each copy.
         */
        fun isForwardable(number: String): Boolean =
            SenderRepliability.classify(ForwardRule.plainNumber(number)) == SenderRepliability.Repliability.NUMBER
    }
}
