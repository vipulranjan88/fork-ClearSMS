package app.clearsms.data.backup

import android.app.AlarmManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.Telephony
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.clearsms.data.db.AccountEntity
import app.clearsms.data.db.AttachmentEntity
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.db.DeliveryStatus
import app.clearsms.data.db.DraftEntity
import app.clearsms.data.db.MessageEntity
import app.clearsms.data.db.MmsStatus
import app.clearsms.data.db.ReminderEntity
import app.clearsms.data.db.RuleEntity
import app.clearsms.data.db.TransactionEntity
import app.clearsms.data.repository.MessageRepositoryImpl
import app.clearsms.data.repository.MmsAttachmentDraft
import app.clearsms.data.repository.SenderNormalizer
import app.clearsms.data.repository.SystemSmsDeleter
import app.clearsms.data.rules.BundledRuleLoader
import app.clearsms.data.rules.RuleEngine
import app.clearsms.data.rules.RuleSources
import app.clearsms.data.rules.RulesRevision
import app.clearsms.domain.categorizer.MessageCategorizer
import app.clearsms.domain.model.AccountType
import app.clearsms.domain.model.Category
import app.clearsms.domain.model.ReminderType
import app.clearsms.domain.model.TransactionType
import app.clearsms.mms.AttachmentStore
import app.clearsms.mms.MmsPart
import app.clearsms.notification.MutedSenderGate
import app.clearsms.sms.SystemProviderSmsSource
import app.clearsms.sms.SystemSmsImporter
import app.clearsms.testing.FakeSettingsRepository
import app.clearsms.testing.InMemoryPreferencesDataStore
import app.clearsms.work.ReminderAlarmScheduler
import app.clearsms.work.RestoreAlarms
import app.clearsms.work.ScheduledSendAlarms
import app.clearsms.work.SyncCheckpointStore
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * What a restored message must still BE: the user's own words stay theirs, a
 * schedule stays a schedule, and the message stays the same one the phone's
 * SMS storage holds - so the history import cannot store it twice and
 * deleting it reaches both copies.
 *
 * The provider is a fake `content://sms`; importer, repository, database and
 * alarms are the real ones.
 */
@RunWith(RobolectricTestRunner::class)
class BackupRestoreIntegrityTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Configured like the app's own instance, defaults included in the output. */
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    private val phones = mutableListOf<Phone>()
    private val now = System.currentTimeMillis()

    /** One installation of the app. */
    private inner class Phone {
        val db =
            Room
                .inMemoryDatabaseBuilder(context, ClearSmsDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        val dao = db.messageDao()
        val deletedFromProvider = mutableListOf<Long>()
        val attachments = AttachmentStore(context)
        val settings = FakeSettingsRepository()
        private val dataStore = InMemoryPreferencesDataStore()
        val checkpoints = SyncCheckpointStore(dataStore)
        var simIds: Set<Int> = emptySet()
        val repository =
            MessageRepositoryImpl(
                database = db,
                categorizer = MessageCategorizer(RuleEngine(), senderIdLookup = { null }, contactLookup = { false }),
                bundledRuleLoader = BundledRuleLoader(context, db.ruleDao(), json, dataStore),
                json = json,
                systemSmsDeleter =
                    object : SystemSmsDeleter {
                        override fun deleteBySystemIds(systemIds: List<Long>): Int {
                            deletedFromProvider += systemIds
                            return systemIds.size
                        }
                    },
            )
        val importer = SystemSmsImporter(context, repository, checkpoints, MutedSenderGate(settings), Dispatchers.IO)
        val sendAlarms = ScheduledSendAlarms(context)
        val backups =
            BackupManager(
                db,
                json,
                RulesRevision(),
                SystemProviderSmsSource(context),
                activeSubscriptionIds = { simIds },
                deleteAttachmentFiles = attachments::deleteFor,
                alarms = RestoreAlarms(dao, sendAlarms, ReminderAlarmScheduler(context, db.reminderDao(), settings)),
            )

        init {
            phones += this
        }

        fun export(): ByteArray = runBlocking { ByteArrayOutputStream().also { backups.exportTo(it) }.toByteArray() }

        fun restore(file: ByteArray) = runBlocking { backups.importFrom(ByteArrayInputStream(file)) }

        fun import() = runBlocking { importer.importAll() }

        fun messages() = runBlocking { dao.getAll() }

        fun store(vararg messages: MessageEntity) = runBlocking { dao.insertAll(messages.toList()) }
    }

    private val alarmManager get() = shadowOf(requireNotNull(context.getSystemService(AlarmManager::class.java)))

    @Before
    fun setUp() {
        FakeProvider.rows.clear()
        FakeProvider.readable = true
        Robolectric.setupContentProvider(FakeProvider::class.java, "sms")
    }

    @After
    fun tearDown() {
        phones.forEach { it.db.close() }
        File(context.filesDir, "mms").deleteRecursively()
    }

    private fun message(
        id: Long,
        body: String = "body $id",
        sender: String = "+15551234567",
        threadId: Long = 1L,
        timestamp: Long = 1_700_000_000_000L + id * 1000,
    ) = MessageEntity(
        id = id,
        threadId = threadId,
        sender = sender,
        normalizedSender = SenderNormalizer.normalize(sender),
        body = body,
        timestamp = timestamp,
        category = Category.PERSONAL,
    )

    private fun sent(
        id: Long,
        status: DeliveryStatus = DeliveryStatus.SENT,
    ) = message(id).copy(isOutgoing = true, isRead = true, deliveryStatus = status)

    private fun addToProvider(
        message: MessageEntity,
        providerId: Long,
        address: String = message.sender,
        type: Int = if (message.isOutgoing) 2 else 1,
        threadId: Long = 77L,
        subId: Int? = null,
    ) {
        FakeProvider.rows += FakeProvider.Row(providerId, address, message.body, message.timestamp, type, threadId, subId)
    }

    /** The file as the app wrote it before this fix: only the original fields. */
    private fun oldFormatFile(vararg messages: MessageEntity): ByteArray =
        messages
            .joinToString(",", """{"formatVersion":1,"createdAt":1,"messages":[""", "]}") {
                """{"id":${it.id},"threadId":${it.threadId},"sender":"${it.sender}",""" +
                    """"normalizedSender":"${it.normalizedSender}","body":"${it.body}","timestamp":${it.timestamp},""" +
                    """"isRead":${it.isRead},"isArchived":false,"category":"PERSONAL"}"""
            }.toByteArray()

    // region what the file keeps

    @Test
    fun `sent messages are still sent messages after a restore`() {
        val phone = Phone()
        val delivered =
            sent(2, DeliveryStatus.DELIVERED).copy(partCount = 3, deliveredParts = 3, deliveredAt = 99L, subscriptionId = 4)
        val failed = sent(3, DeliveryStatus.FAILED).copy(sendFailureReason = "NO_SERVICE")
        val received = message(4).copy(dateSent = 123L)
        phone.store(sent(1), delivered, failed, received)

        val target = Phone()
        target.restore(phone.export())

        assertThat(target.messages()).containsExactly(sent(1), delivered, failed, received).inOrder()
    }

    /**
     * Compares whole rows rather than chosen columns, so a column added later
     * and forgotten in the backup fails here instead of silently vanishing.
     */
    @Test
    fun `every column survives except the ones that belong to one device`() {
        val full =
            message(9).copy(
                isRead = true,
                isArchived = true,
                extractedOtp = "1234",
                extractedDataJson = "{}",
                isBlockedSender = true,
                isOutgoing = true,
                deliveryStatus = DeliveryStatus.DELIVERED,
                partCount = 2,
                deliveredParts = 2,
                subscriptionId = 3,
                mmsStatus = MmsStatus.DOWNLOADED,
                mmsTransactionId = "t",
                mmsContentLocation = "http://mmsc/1",
                mmsRecipients = """["+15551234567"]""",
                attachmentKinds = "IMAGE",
                dateSent = 5L,
                deliveredAt = 6L,
                systemSmsId = 10L,
                systemMmsId = 11L,
                providerThreadId = 12L,
            )
        val account =
            AccountEntity(
                id = 5,
                accountNumber = "1234",
                bankName = "B",
                type = AccountType.CREDIT_CARD,
                availableLimit = 7.5,
                lastUpdated = 1,
            )
        val transaction =
            TransactionEntity(
                id = 6,
                amount = 1.0,
                type = TransactionType.DEBIT,
                accountNumber = "1234",
                bankName = "B",
                accountId = 5,
                timestamp = 1,
                rawSmsId = 9,
            )
        val reminder = ReminderEntity(id = 7, type = ReminderType.DELIVERY, label = "PKG-1", rawSmsId = 9, createdAt = 1)
        val rule = RuleEntity("user:r", "R", 1, "{}", "{}", true, RuleSources.USER, 1, enabled = false)
        val phone = Phone()
        phone.store(full)
        runBlocking {
            phone.db.accountDao().insertAll(listOf(account))
            phone.db.transactionDao().insertAll(listOf(transaction))
            phone.db.reminderDao().insertAll(listOf(reminder))
            phone.db.ruleDao().insertAll(listOf(rule))
        }

        val target = Phone()
        target.restore(phone.export())

        assertThat(target.messages()).containsExactly(full.copy(systemSmsId = null, systemMmsId = null, providerThreadId = null))
        runBlocking {
            assertThat(target.db.accountDao().getAll()).containsExactly(account)
            assertThat(target.db.transactionDao().getAll()).containsExactly(transaction)
            assertThat(target.db.reminderDao().getAll()).containsExactly(reminder)
            assertThat(target.db.ruleDao().getBySource(RuleSources.USER)).containsExactly(rule)
        }
    }

    @Test
    fun `an unknown delivery status is counted and does not break the restore`() {
        val phone = Phone()
        phone.store(sent(1))
        val file = String(phone.export()).replace("\"SENT\"", "\"TELEPORTED\"").toByteArray()

        val result = phone.restore(file)

        assertThat(result.defaultedValues).isEqualTo(1)
        assertThat(phone.messages().single().isOutgoing).isTrue()
    }

    // endregion

    // region scheduled and unfinished messages

    @Test
    fun `a pending schedule is restored with its alarm`() {
        val at = now + 3_600_000L
        val scheduled = sent(1, DeliveryStatus.SCHEDULED).copy(timestamp = at, scheduledAt = at)
        val phone = Phone()
        phone.store(scheduled)
        val file = phone.export()

        val target = Phone()
        target.restore(file)

        assertThat(target.messages()).containsExactly(scheduled)
        assertThat(alarmManager.scheduledAlarms.map { it.triggerAtMs }).containsExactly(at)
    }

    @Test
    fun `a schedule whose time has passed is offered for retry and never sent by itself`() {
        val at = now - 60_000L
        val phone = Phone()
        phone.store(sent(1, DeliveryStatus.SCHEDULED).copy(timestamp = at, scheduledAt = at))

        val target = Phone()
        target.restore(phone.export())

        val row = target.messages().single()
        assertThat(row.deliveryStatus).isEqualTo(DeliveryStatus.FAILED)
        assertThat(row.scheduledAt).isNull()
        assertThat(alarmManager.scheduledAlarms).isEmpty()
    }

    @Test
    fun `an alarm from before the restore cannot fire a restored schedule early`() {
        val phone = Phone()
        val restoredAt = now + 9_000_000L
        phone.store(sent(1, DeliveryStatus.SCHEDULED).copy(timestamp = restoredAt, scheduledAt = restoredAt))
        val file = phone.export()

        val target = Phone()
        val soon = now + 60_000L
        target.store(
            sent(1, DeliveryStatus.SCHEDULED).copy(timestamp = soon, scheduledAt = soon),
            sent(2, DeliveryStatus.SCHEDULED).copy(timestamp = soon, scheduledAt = soon),
        )
        target.sendAlarms.arm(1, soon)
        target.sendAlarms.arm(2, soon)
        target.restore(file)

        assertThat(alarmManager.scheduledAlarms.map { it.triggerAtMs }).containsExactly(restoredAt)
    }

    @Test
    fun `a rejected file leaves schedules armed`() {
        val at = now + 60_000L
        val phone = Phone()
        phone.store(sent(1, DeliveryStatus.SCHEDULED).copy(timestamp = at, scheduledAt = at))
        phone.sendAlarms.arm(1, at)

        assertThrows(IllegalArgumentException::class.java) { phone.restore("nope".toByteArray()) }

        assertThat(alarmManager.scheduledAlarms.map { it.triggerAtMs }).containsExactly(at)
    }

    @Test
    fun `a schedule for a SIM this phone lacks falls back to the default SIM`() {
        val at = now + 60_000L
        val scheduled = sent(1, DeliveryStatus.SCHEDULED).copy(timestamp = at, scheduledAt = at)
        val phone = Phone()
        phone.store(scheduled.copy(subscriptionId = 9), scheduled.copy(id = 2, subscriptionId = 1), sent(3).copy(subscriptionId = 9))

        val target = Phone().apply { simIds = setOf(1, 2) }
        target.restore(phone.export())

        assertThat(target.messages().map { it.subscriptionId }).containsExactly(null, 1, 9).inOrder()
    }

    @Test
    fun `nothing is left sending or downloading`() {
        val phone = Phone()
        phone.store(
            sent(1, DeliveryStatus.SENDING),
            sent(2, DeliveryStatus.SENDING).copy(attachmentKinds = "IMAGE"),
            message(3).copy(mmsStatus = MmsStatus.PENDING, mmsContentLocation = "http://mmsc/1"),
        )

        phone.restore(phone.export())

        val rows = phone.messages()
        assertThat(rows.map { it.deliveryStatus }).containsExactly(DeliveryStatus.SENT, DeliveryStatus.FAILED, null).inOrder()
        assertThat(rows[2].mmsStatus).isEqualTo(MmsStatus.FAILED)
        assertThat(rows[2].mmsContentLocation).isEqualTo("http://mmsc/1")
    }

    // endregion

    // region the phone's own SMS storage

    @Test
    fun `restoring on the same phone does not duplicate messages`() {
        // 1 and 2 were imported; 3 and 4 arrived live, past the import checkpoint.
        val rows = listOf(message(1), sent(2), message(3), sent(4))
        rows.forEach { addToProvider(it, providerId = it.id + 100) }
        val phone = Phone()
        phone.store(*rows.map { it.copy(systemSmsId = it.id + 100) }.toTypedArray())
        runBlocking { phone.checkpoints.set(SyncCheckpointStore.Checkpoint(102L, 2)) }

        phone.restore(phone.export())
        assertThat(phone.messages().map { it.systemSmsId }).containsExactly(101L, 102L, 103L, 104L).inOrder()

        assertThat(phone.import().inserted).isEqualTo(0)
        assertThat(phone.messages()).hasSize(4)
    }

    @Test
    fun `deleting a restored message deletes it from the phone too`() {
        val row = message(1)
        addToProvider(row, providerId = 55)
        val phone = Phone()
        phone.store(row.copy(systemSmsId = 55))

        phone.restore(phone.export())
        runBlocking { phone.repository.deleteMessages(listOf(1L)) }

        assertThat(phone.deletedFromProvider).containsExactly(55L)
    }

    @Test
    fun `importing after a restore links the messages instead of duplicating them`() {
        // The new-phone order: restore first, SMS access granted later.
        val rows = listOf(message(1), sent(2), message(3, sender = "VM-HDFCBK", threadId = 2))
        val file = Phone().apply { store(*rows.toTypedArray()) }.export()
        rows.forEach { addToProvider(it, providerId = it.id + 100) }
        val onlyOnPhone = message(4)
        addToProvider(onlyOnPhone, providerId = 104)

        val target = Phone()
        FakeProvider.readable = false
        target.restore(file)
        assertThat(target.messages().map { it.systemSmsId }).containsExactly(null, null, null)
        FakeProvider.readable = true

        val result = target.import()

        assertThat(result.inserted).isEqualTo(1)
        assertThat(target.messages().map { it.systemSmsId }).containsExactly(101L, 102L, 103L, 104L).inOrder()
        assertThat(target.messages().map { it.isOutgoing }).containsExactly(false, true, false, false).inOrder()
    }

    @Test
    fun `an old backup gets its sent messages back from the phone`() {
        val rows = listOf(message(1), sent(2), sent(3))
        addToProvider(rows[0], 101)
        addToProvider(rows[1], 102)
        // Row 3 is no longer on the phone: nothing can tell its direction.
        val phone = Phone()

        phone.restore(oldFormatFile(*rows.toTypedArray()))

        val restored = phone.messages()
        assertThat(restored.map { it.isOutgoing }).containsExactly(false, true, false).inOrder()
        assertThat(restored[1].deliveryStatus).isEqualTo(DeliveryStatus.SENT)
        assertThat(restored[1].systemSmsId).isEqualTo(102L)
    }

    @Test
    fun `an old backup imported afterwards gets its directions from the import`() {
        val rows = listOf(message(1), sent(2))
        val phone = Phone()
        phone.restore(oldFormatFile(*rows.toTypedArray()))
        rows.forEach { addToProvider(it, it.id + 100) }

        assertThat(phone.import().inserted).isEqualTo(0)

        assertThat(phone.messages().map { it.isOutgoing }).containsExactly(false, true).inOrder()
    }

    @Test
    fun `identical text at the same instant stays with its own person`() {
        // One text sent to three people, and one person's repeated message.
        val toAnna = sent(1).copy(body = "hi", timestamp = 5_000)
        val toBen = toAnna.copy(id = 2, threadId = 2, sender = "+15557654321", normalizedSender = "5557654321")
        val twice = listOf(message(3, body = "ok", timestamp = 6_000), message(4, body = "ok", timestamp = 6_000))
        addToProvider(toBen, 201)
        addToProvider(toAnna, 202, address = "5551234567")
        addToProvider(toAnna.copy(sender = "+15550000000"), 203)
        addToProvider(twice[0], 204)
        addToProvider(twice[1], 205)
        val phone = Phone()
        phone.store(toAnna, toBen, twice[0], twice[1])

        phone.restore(phone.export())

        assertThat(phone.messages().map { it.systemSmsId }).containsExactly(202L, 201L, 204L, 205L).inOrder()
    }

    @Test
    fun `a received row never claims a message the user sent`() {
        val phone = Phone()
        phone.store(sent(1))
        addToProvider(message(1), 301)

        phone.restore(phone.export())

        val row = phone.messages().single()
        assertThat(row.isOutgoing).isTrue()
        assertThat(row.systemSmsId).isNull()
    }

    @Test
    fun `an SMS is never linked to a picture message with the same text`() {
        val picture = sent(1).copy(attachmentKinds = "IMAGE")
        addToProvider(sent(1), 401)
        val phone = Phone()
        phone.store(picture)

        phone.restore(phone.export())

        assertThat(phone.messages().single().systemSmsId).isNull()
    }

    @Test
    fun `a restore works when the phone's SMS storage cannot be read`() {
        FakeProvider.readable = false
        val phone = Phone()
        phone.store(message(1), sent(2))

        val result = phone.restore(phone.export())

        assertThat(result.messages).isEqualTo(2)
        assertThat(phone.messages().map { it.isOutgoing }).containsExactly(false, true).inOrder()
    }

    // endregion

    // region pictures and drafts

    private fun Phone.storePicture(
        messageId: Long,
        bytes: ByteArray,
    ) {
        val part = MmsPart("image/jpeg", "p.jpg", bytes)
        val draft: MmsAttachmentDraft = attachments.write(messageId, listOf(part)).single()
        runBlocking {
            db.attachmentDao().insertAll(
                listOf(
                    AttachmentEntity(
                        messageId = messageId,
                        mimeType = draft.mimeType,
                        fileName = draft.fileName,
                        sizeBytes = draft.sizeBytes,
                    ),
                ),
            )
        }
    }

    private fun Phone.picture(messageId: Long): ByteArray? =
        runBlocking { db.attachmentDao().forMessage(messageId) }.singleOrNull()?.let {
            attachments.fileFor(messageId, it.fileName).takeIf(File::exists)?.readBytes()
        }

    private fun mms(id: Long) = message(id).copy(mmsStatus = MmsStatus.DOWNLOADED, attachmentKinds = "IMAGE")

    @Test
    fun `pictures survive a restore on the same phone`() {
        val phone = Phone()
        phone.store(message(1), mms(2).copy(systemMmsId = 8))
        phone.storePicture(2, byteArrayOf(1, 2))

        phone.restore(phone.export())

        assertThat(phone.picture(2)).isEqualTo(byteArrayOf(1, 2))
        assertThat(phone.messages()[1].systemMmsId).isEqualTo(8L)
    }

    @Test
    fun `a picture follows its message when the backup numbers messages differently`() {
        // In the file the picture message is 1 and a bank SMS is 7; on this
        // phone the same picture message is 7.
        val picture = mms(1)
        val bank = message(7, body = "Rs 10 debited", sender = "VM-HDFCBK", threadId = 2)
        val source = Phone()
        source.store(picture, bank)
        runBlocking {
            source.db.transactionDao().insertAll(
                listOf(
                    TransactionEntity(
                        id = 1,
                        amount = 10.0,
                        type = TransactionType.DEBIT,
                        accountNumber = "",
                        bankName = "",
                        timestamp = 1,
                        rawSmsId = 7,
                    ),
                ),
            )
        }
        val file = source.export()
        val phone = Phone()
        phone.store(picture.copy(id = 7))
        phone.storePicture(7, byteArrayOf(3))

        phone.restore(file)

        val rows = phone.messages()
        assertThat(rows).hasSize(2)
        val restoredPicture = rows.single { it.attachmentKinds != null }
        val restoredBank = rows.single { it.sender == "VM-HDFCBK" }
        assertThat(phone.picture(restoredPicture.id)).isEqualTo(byteArrayOf(3))
        assertThat(phone.picture(restoredBank.id)).isNull()
        val transaction = runBlocking { phone.db.transactionDao().getAll() }.single()
        assertThat(transaction.rawSmsId).isEqualTo(restoredBank.id)
    }

    @Test
    fun `a replaced message's picture never shows up in another message`() {
        val file = Phone().apply { store(message(5)) }.export()
        val phone = Phone()
        phone.store(mms(5).copy(body = "holiday", timestamp = 42))
        phone.storePicture(5, byteArrayOf(9))

        phone.restore(file)

        assertThat(runBlocking { phone.db.attachmentDao().messageIds() }).isEmpty()
        assertThat(File(context.filesDir, "mms/5").exists()).isFalse()
    }

    @Test
    fun `importing MMS history after a restore returns the picture without a duplicate`() {
        val file = Phone().apply { store(mms(1)) }.export()
        val phone = Phone()
        phone.restore(file)
        val row = mms(1)

        val stored =
            runBlocking {
                phone.repository.insertImportedMms(
                    systemMmsId = 70,
                    address = row.sender,
                    isOutgoing = false,
                    body = row.body,
                    timestampMs = row.timestamp,
                    dateSentMs = null,
                    isRead = true,
                    providerThreadId = null,
                    subscriptionId = null,
                    recipients = emptyList(),
                    attachments = listOf(MmsAttachmentDraft("image/jpeg", "0-p.jpg", 1)),
                )
            }

        assertThat(stored?.id).isEqualTo(1L)
        assertThat(phone.messages().single().systemMmsId).isEqualTo(70L)
        assertThat(runBlocking { phone.db.attachmentDao().forMessage(1) }).hasSize(1)
    }

    @Test
    fun `an unsent draft stays with its person`() {
        val anna = message(1, threadId = 1)
        val ben = message(2, sender = "+15557654321", threadId = 2)
        val file = Phone().apply { store(anna, ben) }.export()
        // This phone numbers the two conversations the other way round.
        val phone = Phone()
        phone.store(anna.copy(threadId = 2), ben.copy(threadId = 1))
        runBlocking { phone.db.draftDao().upsert(DraftEntity(threadId = 2, text = "for Anna", updatedAt = 1)) }

        phone.restore(file)

        val annaThread = phone.messages().single { it.sender == anna.sender }.threadId
        assertThat(runBlocking { phone.db.draftDao().getAll() }.map { it.threadId to it.text })
            .containsExactly(annaThread to "for Anna")
    }

    // endregion

    /** `content://sms`, honouring the type and `_id >` parts of the selection. */
    class FakeProvider : ContentProvider() {
        data class Row(
            val id: Long,
            val address: String,
            val body: String,
            val date: Long,
            val type: Int,
            val threadId: Long,
            val subId: Int?,
        )

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            if (!readable) throw SecurityException("no READ_SMS")
            val afterId = selectionArgs?.firstOrNull()?.toLong() ?: Long.MIN_VALUE
            val limit = sortOrder?.substringAfter("LIMIT ", "")?.toIntOrNull() ?: Int.MAX_VALUE
            val cursor =
                MatrixCursor(
                    arrayOf(
                        Telephony.Sms._ID,
                        Telephony.Sms.ADDRESS,
                        Telephony.Sms.BODY,
                        Telephony.Sms.DATE,
                        Telephony.Sms.TYPE,
                        Telephony.Sms.READ,
                        Telephony.Sms.THREAD_ID,
                        Telephony.Sms.SUBSCRIPTION_ID,
                    ),
                )
            rows.filter { it.id > afterId }.sortedBy { it.id }.take(limit).forEach {
                cursor.addRow(arrayOf<Any?>(it.id, it.address, it.body, it.date, it.type, 1, it.threadId, it.subId))
            }
            return cursor
        }

        override fun getType(uri: Uri): String? = null

        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri? = null

        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0

        companion object {
            val rows = mutableListOf<Row>()
            var readable = true
        }
    }
}
