package app.clearsms.data.repository

import app.clearsms.data.db.DeliveryStatus
import app.clearsms.data.db.MessageEntity

/**
 * One row of the system SMS provider, reduced to what identifies it and what
 * a stored message can learn from it.
 */
data class ProviderSms(
    val id: Long,
    val address: String,
    val body: String,
    val timestampMs: Long,
    /** SENT / DELIVERED / FAILED on a row the user sent; null on a received one. */
    val outgoingStatus: DeliveryStatus?,
    val subscriptionId: Int? = null,
    val dateSentMs: Long? = null,
    val providerThreadId: Long? = null,
) {
    val isOutgoing: Boolean get() = outgoingStatus != null
}

/**
 * Recognises a stored message that has no provider id as the message a
 * provider row holds, so the two are linked instead of stored twice.
 *
 * Rows lose their provider id when a backup is restored: the id belongs to
 * one device's provider, so it is not part of the backup file.
 */
object ProviderRowMatcher {
    /** [find] for a row of the SMS provider, which never describes an MMS. */
    fun findSms(
        candidates: List<MessageEntity>,
        address: String,
        body: String,
        isOutgoing: Boolean,
    ): MessageEntity? = find(candidates.filter { it.mmsStatus == null && it.attachmentKinds == null }, address, body, isOutgoing)

    /**
     * The one of [candidates] that IS the described message, or null.
     * Body and correspondent must agree; the caller has already matched the
     * timestamp. A row with the right direction wins. Failing that, a
     * provider row the user SENT may claim a row stored as received: backups
     * written before the direction was saved restored every sent message
     * that way, and the provider knows better. Never the reverse.
     */
    fun find(
        candidates: List<MessageEntity>,
        address: String,
        body: String,
        isOutgoing: Boolean,
    ): MessageEntity? {
        val same = candidates.filter { it.body == body && sameParty(it.sender, address) }
        return same.firstOrNull { it.isOutgoing == isOutgoing }
            ?: if (isOutgoing) same.firstOrNull { it.deliveryStatus == null } else null
    }

    private fun sameParty(
        a: String,
        b: String,
    ): Boolean {
        if (a == b) return true
        val keyA = SenderNormalizer.normalize(a)
        val keyB = SenderNormalizer.normalize(b)
        return keyA == keyB || PhoneNumberKey.looselySame(keyA, keyB)
    }
}

/** This message linked to its provider [row], direction corrected and unknown fields filled in. */
fun MessageEntity.linkedTo(row: ProviderSms): MessageEntity {
    val directionWasLost = row.isOutgoing && !isOutgoing
    return copy(
        systemSmsId = row.id,
        providerThreadId = ThreadIdentity.anchorFor(sender, row.providerThreadId),
        isOutgoing = row.isOutgoing,
        deliveryStatus = if (directionWasLost) row.outgoingStatus else deliveryStatus,
        isRead = isRead || directionWasLost,
        // SIM ids are device-local: this device's provider outranks a backup.
        subscriptionId = row.subscriptionId ?: subscriptionId,
        dateSent = if (row.isOutgoing) null else dateSent ?: row.dateSentMs,
    )
}
