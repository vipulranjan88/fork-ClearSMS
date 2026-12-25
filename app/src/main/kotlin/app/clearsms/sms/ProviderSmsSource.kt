package app.clearsms.sms

import android.content.Context
import android.provider.Telephony
import app.clearsms.data.db.DeliveryStatus
import app.clearsms.data.repository.ProviderSms
import app.clearsms.diagnostics.Diag
import app.clearsms.diagnostics.DiagField.Companion.flag
import app.clearsms.domain.model.sentTimestampOrNull
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Read-only walk over the system SMS provider, for re-linking restored messages. */
fun interface ProviderSmsSource {
    /** Passes every received, sent and failed message to [action], one at a time. */
    fun forEach(action: (ProviderSms) -> Unit)
}

/**
 * [ProviderSmsSource] backed by `content://sms`. A provider that cannot be
 * read ends the walk early: the restore still completes, and the rows not
 * reached stay unlinked until the history import recognises them.
 */
@Singleton
class SystemProviderSmsSource
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) : ProviderSmsSource {
        override fun forEach(action: (ProviderSms) -> Unit) {
            try {
                context.contentResolver
                    .query(Telephony.Sms.CONTENT_URI, PROJECTION, SELECTION, null, "${Telephony.Sms._ID} ASC")
                    ?.use { cursor ->
                        val idIdx = cursor.getColumnIndexOrThrow(Telephony.Sms._ID)
                        val addressIdx = cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                        val bodyIdx = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
                        val dateIdx = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)
                        val typeIdx = cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                        // Some providers ignore the projection and omit these.
                        val statusIdx = cursor.getColumnIndex(Telephony.Sms.STATUS)
                        val subIdx = cursor.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)
                        val dateSentIdx = cursor.getColumnIndex(Telephony.Sms.DATE_SENT)
                        val threadIdx = cursor.getColumnIndex(Telephony.Sms.THREAD_ID)

                        fun longOrNull(index: Int): Long? = if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else null

                        while (cursor.moveToNext()) {
                            val complete = longOrNull(statusIdx) == Telephony.Sms.STATUS_COMPLETE.toLong()
                            action(
                                ProviderSms(
                                    id = cursor.getLong(idIdx),
                                    address = cursor.getString(addressIdx) ?: continue,
                                    body = cursor.getString(bodyIdx) ?: continue,
                                    timestampMs = cursor.getLong(dateIdx),
                                    outgoingStatus =
                                        when (cursor.getInt(typeIdx)) {
                                            Telephony.Sms.MESSAGE_TYPE_INBOX -> null
                                            Telephony.Sms.MESSAGE_TYPE_FAILED -> DeliveryStatus.FAILED
                                            else -> if (complete) DeliveryStatus.DELIVERED else DeliveryStatus.SENT
                                        },
                                    subscriptionId = longOrNull(subIdx)?.toInt()?.takeIf { it >= 0 },
                                    dateSentMs = sentTimestampOrNull(longOrNull(dateSentIdx)),
                                    providerThreadId = longOrNull(threadIdx)?.takeIf { it > 0L },
                                ),
                            )
                        }
                    }
            } catch (e: Exception) {
                Diag.w(TAG, "sms provider unreadable; restored rows stay unlinked", e, flag("denied", e is SecurityException))
            }
        }

        private companion object {
            const val TAG = "ProviderSmsSource"

            const val SELECTION =
                "${Telephony.Sms.TYPE} IN (${Telephony.Sms.MESSAGE_TYPE_INBOX}, " +
                    "${Telephony.Sms.MESSAGE_TYPE_SENT}, ${Telephony.Sms.MESSAGE_TYPE_FAILED})"

            val PROJECTION =
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                    Telephony.Sms.TYPE,
                    Telephony.Sms.STATUS,
                    Telephony.Sms.SUBSCRIPTION_ID,
                    Telephony.Sms.DATE_SENT,
                    Telephony.Sms.THREAD_ID,
                )
        }
    }
