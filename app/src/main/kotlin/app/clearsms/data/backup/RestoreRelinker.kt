package app.clearsms.data.backup

import app.clearsms.data.db.DeliveryStatus
import app.clearsms.data.db.MessageEntity
import app.clearsms.data.repository.ProviderRowMatcher
import app.clearsms.data.repository.linkedTo
import app.clearsms.sms.ProviderSmsSource

/**
 * Reconnects the messages of a backup file with what this device already
 * holds for them. The file cannot carry these links - they are row ids of one
 * device - and without them the history import stores a restored message a
 * second time, and deleting it here no longer deletes it from the phone.
 *
 * Everything here only decides; [BackupManager] does the writing.
 */
internal object RestoreRelinker {
    /**
     * [messages] with every SMS found in the system provider linked to its
     * row there. Each provider row is used once, so two identical messages
     * stay two messages.
     */
    fun linkToProvider(
        messages: List<MessageEntity>,
        provider: ProviderSmsSource,
    ): List<MessageEntity> {
        val result = messages.toMutableList()
        val waiting = HashMap<Long, MutableList<IndexedValue<MessageEntity>>>()
        for (entry in messages.withIndex()) {
            // Never sent, so the provider cannot know it.
            if (entry.value.deliveryStatus == DeliveryStatus.SCHEDULED) continue
            waiting.getOrPut(entry.value.timestamp) { ArrayList(1) } += entry
        }
        provider.forEach { row ->
            val candidates = waiting[row.timestampMs] ?: return@forEach
            val match =
                ProviderRowMatcher.findSms(candidates.map { it.value }, row.address, row.body, row.isOutgoing)
                    ?: return@forEach
            val entry = candidates.first { it.value === match }
            candidates -= entry
            result[entry.index] = match.linkedTo(row)
        }
        return result
    }

    /** The outcome of [adoptMms]. */
    class Adopted(
        val messages: List<MessageEntity>,
        /** File id to new id, for the few messages that had to change theirs. */
        val newIds: Map<Long, Long>,
        /** Messages with attachments that the restored database no longer has. */
        val orphanedAttachments: Set<Long>,
    )

    /**
     * Gives restored MMS back what only this device has: the link to the MMS
     * provider and the attachments. [storedMms] is what is stored right now,
     * [withAttachments] the message ids that own attachments.
     *
     * Attachment files live in a directory named after the message id, so the
     * restored message takes over the CURRENT id instead of the files moving:
     * the whole swap then commits or rolls back with the database. Normally
     * both ids are the same already; a file from another install differs.
     */
    fun adoptMms(
        messages: List<MessageEntity>,
        storedMms: List<MessageEntity>,
        withAttachments: Set<Long>,
        maxStoredId: Long,
    ): Adopted {
        val result = messages.toMutableList()
        val waiting = HashMap<Long, MutableList<IndexedValue<MessageEntity>>>()
        if (storedMms.isNotEmpty()) {
            for (entry in messages.withIndex()) {
                if (entry.value.systemSmsId == null) waiting.getOrPut(entry.value.timestamp) { ArrayList(1) } += entry
            }
        }
        val wantedIds = LinkedHashMap<Int, Long>()
        for (stored in storedMms) {
            val candidates = waiting[stored.timestamp] ?: continue
            val match =
                ProviderRowMatcher.find(candidates.map { it.value }, stored.sender, stored.body, stored.isOutgoing)
                    ?: continue
            val entry = candidates.first { it.value === match }
            candidates -= entry
            result[entry.index] =
                match.copy(
                    systemMmsId = stored.systemMmsId,
                    providerThreadId = stored.providerThreadId,
                    isOutgoing = stored.isOutgoing,
                    deliveryStatus = stored.deliveryStatus,
                    subscriptionId = stored.subscriptionId ?: match.subscriptionId,
                    dateSent = match.dateSent ?: stored.dateSent,
                    mmsStatus = stored.mmsStatus,
                    mmsTransactionId = stored.mmsTransactionId,
                    mmsContentLocation = stored.mmsContentLocation,
                    mmsRecipients = stored.mmsRecipients,
                    attachmentKinds = stored.attachmentKinds,
                )
            if (stored.id in withAttachments) wantedIds[entry.index] = stored.id
        }

        val claimed = wantedIds.values.toHashSet()
        val newIds = HashMap<Long, Long>()
        var nextFreeId = maxOf(messages.maxOfOrNull { it.id } ?: 0L, maxStoredId) + 1L
        for ((index, message) in result.withIndex()) {
            val id = wantedIds[index] ?: if (message.id in claimed) nextFreeId++ else message.id
            if (id != message.id) {
                newIds[message.id] = id
                result[index] = message.copy(id = id)
            }
        }
        return Adopted(result, newIds, withAttachments - claimed)
    }
}
