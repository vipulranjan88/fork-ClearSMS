package app.clearsms.data.backup

import androidx.room.withTransaction
import app.clearsms.data.db.AccountEntity
import app.clearsms.data.db.CashEntryEntity
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.db.DeliveryStatus
import app.clearsms.data.db.MessageEntity
import app.clearsms.data.db.ReminderEntity
import app.clearsms.data.db.RuleEntity
import app.clearsms.data.db.ThreadPinEntity
import app.clearsms.data.db.ThreadRekeyer
import app.clearsms.data.db.TransactionEntity
import app.clearsms.data.repository.SenderNormalizer
import app.clearsms.data.repository.SqliteChunker
import app.clearsms.data.rules.RuleSources
import app.clearsms.data.rules.RulesRevision
import app.clearsms.diagnostics.Diag
import app.clearsms.diagnostics.DiagField.Companion.count
import app.clearsms.diagnostics.DiagField.Companion.flag
import app.clearsms.domain.model.Category
import app.clearsms.sms.ProviderSmsSource
import app.clearsms.work.RestoreAlarms
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.InputStream
import java.io.OutputStream

/** Outcome of a successful restore, surfaced to the user. */
data class RestoreResult(
    val messages: Int,
    val accounts: Int,
    val transactions: Int,
    val rules: Int,
    val reminders: Int,
    val cashEntries: Int = 0,
    /** Unknown field values replaced with safe defaults (e.g. an unknown category). */
    val defaultedValues: Int,
    /** Rows dropped because no safe default existed (e.g. an unknown transaction type). */
    val skippedRows: Int,
)

/**
 * Local backup and restore of the whole database as a single JSON document.
 *
 * Backups are plain files the user controls; nothing ever leaves the device.
 */
class BackupManager(
    private val database: ClearSmsDatabase,
    private val json: Json,
    /** Bumped after a restore replaces the user rules; see [RulesRevision]. */
    private val rulesRevision: RulesRevision = RulesRevision(),
    /** Where restored messages find their system provider rows again. */
    private val providerSms: ProviderSmsSource = ProviderSmsSource {},
    /** SIMs a restored message can be sent with; empty when unknown. */
    private val activeSubscriptionIds: () -> Set<Int> = { emptySet() },
    /** Removes the attachment files of a message the restore replaced. */
    private val deleteAttachmentFiles: (messageId: Long) -> Unit = {},
    /** Alarms keyed by row ids, which a restore reassigns. */
    private val alarms: RestoreAlarms? = null,
) {
    /**
     * Serializes all tables to [output] as JSON. The stream is not closed.
     *
     * Only USER rules are exported: bundled/community rules ship with the APK
     * and re-seeding them from a backup would let a crafted file overwrite
     * them (their ids are public in the repository).
     *
     * @param otpCutoffMs when set, OTP messages older than this timestamp are
     * excluded - automatic backups pass the user's OTP auto-delete cutoff so
     * a backup can never resurrect OTPs the retention policy already deleted.
     */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun exportTo(
        output: OutputStream,
        otpCutoffMs: Long? = null,
    ) {
        val messages =
            database.messageDao().getAll().filter { message ->
                // Deleted messages never travel: neither rows inside the
                // transient undo window nor recycle-bin residents belong in
                // a backup - restoring one must not resurrect deletions.
                message.deletedAt == null &&
                    (otpCutoffMs == null || message.category != Category.OTP || message.timestamp >= otpCutoffMs)
            }
        val document =
            BackupDocument(
                createdAt = System.currentTimeMillis(),
                messages = messages.map { it.toBackup() },
                accounts = database.accountDao().getAll().map { it.toBackup() },
                transactions = database.transactionDao().getAll().map { it.toBackup() },
                rules = database.ruleDao().getBySource(RuleSources.USER).map { it.toBackup() },
                reminders = database.reminderDao().getAll().map { it.toBackup() },
                pins = database.threadPinDao().getAll().map { it.toBackup() },
                cashEntries = CashBackup(entries = database.cashEntryDao().getAll().map { it.toBackup() }),
            )
        json.encodeToStream(BackupDocument.serializer(), document, output)
        Diag.i(
            TAG,
            "backup exported",
            count("messages", document.messages.size),
            count("transactions", document.transactions.size),
            count("rules", document.rules.size),
            flag("otpCutoff", otpCutoffMs != null),
        )
    }

    /**
     * Replaces the database contents with the backup read from [input].
     *
     * Safety properties:
     * - the ENTIRE document is decoded and mapped to entities BEFORE any
     *   mutation, so a malformed file leaves the database untouched;
     * - unknown enum values never throw - they are defaulted or their row is
     *   skipped, tallied in the returned [RestoreResult];
     * - delete + insert run in one transaction, so a mid-restore failure
     *   rolls back to the pre-restore state;
     * - bundled/community rules are never replaced from the file; restored
     *   rules are forced to user source with namespaced ids;
     * - messages this device also has in its system provider are linked to
     *   those rows inside the same transaction, so the history import can
     *   never store them a second time ([RestoreRelinker]).
     *
     * @throws IllegalArgumentException when the stream is not a valid backup
     * or was created by a newer app version.
     */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun importFrom(input: InputStream): RestoreResult {
        val document =
            try {
                json.decodeFromStream(BackupDocument.serializer(), input)
            } catch (e: Exception) {
                throw IllegalArgumentException("Not a valid backup file", e)
            }
        if (document.formatVersion > BackupDocument.FORMAT_VERSION) {
            throw IllegalArgumentException(
                "Backup format ${document.formatVersion} is newer than this app supports " +
                    "(up to ${BackupDocument.FORMAT_VERSION}); update the app before restoring",
            )
        }
        require(document.formatVersion >= 1) {
            "Not a valid backup file (format ${document.formatVersion})"
        }
        // Format 1 is the only released format so far; when FORMAT_VERSION is
        // bumped, migrate older documents here before mapping.

        // Map everything up front - validation failures happen with the
        // database untouched.
        val issues = RestoreIssues()
        val now = System.currentTimeMillis()
        val simIds = activeSubscriptionIds()
        val fileMessages =
            document.messages.map { it.toEntity(issues, now) }.map { message ->
                val stillToSend = message.deliveryStatus == DeliveryStatus.SCHEDULED || message.deliveryStatus == DeliveryStatus.FAILED
                // A SIM this phone does not have would only fail the send.
                if (stillToSend && simIds.isNotEmpty() && message.subscriptionId !in simIds) {
                    message.copy(subscriptionId = null)
                } else {
                    message
                }
            }
        val accounts = document.accounts.map { it.toEntity(issues) }
        val accountIds = accounts.mapTo(HashSet()) { it.id }
        val fileTransactions =
            document.transactions
                .mapNotNull { it.toEntityOrNull(issues) }
                .map { if (it.accountId in accountIds) it else it.copy(accountId = null) }
        val rules =
            document.rules
                .filter { it.source == RuleSources.USER }
                .map { it.toUserEntity() }
        val fileReminders = document.reminders.map { it.toEntity(issues) }
        val pins = document.pins.map { it.toEntity() }
        val cashBackup = document.cashEntries
        val cashEntries =
            cashBackup
                ?.entries
                ?.mapNotNull { it.toEntityOrNull(issues) }
                .orEmpty()
                // One row per id: a duplicate in a hand-edited file would be
                // replaced silently, so it is counted as skipped instead.
                .let { rows ->
                    val unique = rows.distinctBy { it.id }
                    issues.skippedRows += rows.size - unique.size
                    unique
                }

        val linkedMessages = RestoreRelinker.linkToProvider(fileMessages, providerSms)

        val orphanedAttachments =
            try {
                alarms?.cancelAll()
                replaceContents(linkedMessages, accounts, fileTransactions, rules, fileReminders, pins, cashEntries, cashBackup != null)
            } finally {
                // Also after a failure: the rows are the old ones again then.
                withContext(NonCancellable) { alarms?.armAll() }
            }
        orphanedAttachments.forEach(deleteAttachmentFiles)
        // The user rules were replaced: the classifier's cached snapshot must
        // not classify the next message with the pre-restore set.
        rulesRevision.bump()
        Diag.i(
            TAG,
            "backup restored",
            count("formatVersion", document.formatVersion),
            count("messages", linkedMessages.size),
            count("linked", linkedMessages.count { it.systemSmsId != null }),
            count("transactions", fileTransactions.size),
            count("rules", rules.size),
            count("defaulted", issues.defaultedValues),
            count("skipped", issues.skippedRows),
        )
        return RestoreResult(
            messages = linkedMessages.size,
            accounts = accounts.size,
            transactions = fileTransactions.size,
            rules = rules.size,
            reminders = fileReminders.size,
            cashEntries = cashEntries.size,
            defaultedValues = issues.defaultedValues,
            skippedRows = issues.skippedRows,
        )
    }

    /**
     * Swaps the stored rows for the restored ones in one transaction. Returns
     * the message ids whose attachments did not survive, for the caller to
     * delete the files of once the transaction has committed.
     */
    private suspend fun replaceContents(
        linkedMessages: List<MessageEntity>,
        accounts: List<AccountEntity>,
        fileTransactions: List<TransactionEntity>,
        rules: List<RuleEntity>,
        fileReminders: List<ReminderEntity>,
        pins: List<ThreadPinEntity>,
        cashEntries: List<CashEntryEntity>,
        replaceCash: Boolean,
    ): Set<Long> =
        database.withTransaction {
            val adopted =
                RestoreRelinker.adoptMms(
                    linkedMessages,
                    storedMms = database.messageDao().mmsWithDeviceData(),
                    withAttachments = database.attachmentDao().messageIds().toHashSet(),
                    maxStoredId = database.messageDao().highestRowId() ?: 0L,
                )
            val transactions = fileTransactions.map { it.copy(rawSmsId = adopted.newIds[it.rawSmsId] ?: it.rawSmsId) }
            val reminders = fileReminders.map { it.copy(rawSmsId = adopted.newIds[it.rawSmsId] ?: it.rawSmsId) }
            // Drafts are not in the file. They belong to a thread id, which
            // may mean another conversation afterwards - so remember whose
            // they are.
            val drafts = database.draftDao().getAll()
            val sendersOfThread = drafts.associate { it.threadId to database.messageDao().sendersInThread(it.threadId) }

            database.messageDao().deleteAll()
            database.accountDao().deleteAll()
            database.transactionDao().deleteAll()
            // Bundled/community rules stay: only the user's own rules are replaced.
            database.ruleDao().deleteBySource(RuleSources.USER)
            database.reminderDao().deleteAll()
            database.threadPinDao().deleteAll()
            database.draftDao().deleteAll()
            SqliteChunker.chunk(adopted.orphanedAttachments.toList()).forEach {
                database.attachmentDao().deleteForMessages(it)
            }
            if (replaceCash) {
                database.cashEntryDao().deleteAll()
            }

            database.messageDao().insertAll(adopted.messages)
            database.accountDao().insertAll(accounts)
            database.transactionDao().insertAll(transactions)
            database.ruleDao().insertAll(rules)
            database.reminderDao().insertAll(reminders)
            // Pins are keyed by normalized sender, so they reattach to
            // whatever thread ids the restored messages carry.
            database.threadPinDao().upsertAll(pins)
            if (replaceCash) {
                database.cashEntryDao().insertAll(cashEntries)
            }
            // The file carries the keys and thread ids of the app that WROTE
            // it - possibly the pre-#42 ten-digit key that split one person
            // into two threads. Re-key under the current rules so a restore
            // never brings the split back; pins follow their rows. Provider
            // thread ids are device-local and not in the file; rows that were
            // linked to the provider above carry this device's.
            ThreadRekeyer.rekey(database.openHelper.writableDatabase)
            // Oldest first, so the newest draft wins a merged thread.
            for (draft in drafts.sortedBy { it.updatedAt }) {
                val threadId =
                    sendersOfThread
                        .getValue(draft.threadId)
                        .mapTo(LinkedHashSet()) { SenderNormalizer.normalize(it) }
                        .firstNotNullOfOrNull { database.messageDao().threadIdFor(it) } ?: continue
                database.draftDao().upsert(draft.copy(threadId = threadId))
            }
            adopted.orphanedAttachments
        }

    private companion object {
        const val TAG = "Backup"
    }
}
