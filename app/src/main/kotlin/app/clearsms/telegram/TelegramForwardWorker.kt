package app.clearsms.telegram

import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import app.clearsms.R
import app.clearsms.diagnostics.Diag
import app.clearsms.diagnostics.DiagField.Companion.count
import app.clearsms.diagnostics.DiagField.Companion.label
import app.clearsms.notification.Channels
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/** Takes a copy for linked Telegram chats, named by key; it is sent once there is internet. */
fun interface TelegramOutbox {
    suspend fun enqueue(
        text: String,
        chats: List<Long>,
    )
}

class WorkManagerTelegramOutbox
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) : TelegramOutbox {
        override suspend fun enqueue(
            text: String,
            chats: List<Long>,
        ) {
            val now = System.currentTimeMillis()
            // Each chat on its own: one that refuses must not hold up the others.
            for (chat in chats) {
                val parts = TelegramForwardWorker.split(text).map { TelegramForwardWorker.request(it, chat, now) }
                // One after the other, so a long message arrives in order.
                parts
                    .drop(1)
                    .fold(WorkManager.getInstance(context).beginWith(parts.first())) { chain, part -> chain.then(part) }
                    .enqueue()
                    .await()
            }
        }
    }

/**
 * Sends one forwarded copy to one linked chat. The bot and the chat are read
 * when it runs, so nothing goes out after the user removed either.
 */
@HiltWorker
class TelegramForwardWorker
    @AssistedInject
    constructor(
        @Assisted appContext: Context,
        @Assisted params: WorkerParameters,
        private val store: TelegramStore,
        private val sender: TelegramSender,
    ) : CoroutineWorker(appContext, params) {
        override suspend fun doWork(): Result {
            val text = inputData.getString(TEXT) ?: return Result.failure()
            val account = store.account.first()
            // Copies queued by the first version of this feature name no chat: there was only one.
            val key = inputData.getLong(CHAT, account?.chats?.firstOrNull()?.key ?: 0)
            val chat = account?.chats?.firstOrNull { it.key == key }
            if (chat == null) {
                Diag.i(TAG, "copy dropped, its chat is not connected")
                return Result.failure()
            }
            val error = sender.send(account, chat, text)
            if (error == null) {
                Diag.i(TAG, "copy sent", count("attempt", runAttemptCount))
                return Result.success()
            }
            Diag.w(TAG, "copy not sent", null, label("error", error), count("attempt", runAttemptCount))
            val age = System.currentTimeMillis() - inputData.getLong(QUEUED_AT, 0)
            if (error.temporary && age < GIVE_UP_AFTER_MS) return Result.retry()
            store.noteResult(chat.key, error)
            return Result.failure()
        }

        /** Used below Android 12 only, where expedited work runs as a foreground service. */
        override suspend fun getForegroundInfo(): ForegroundInfo {
            Channels.ensureCreated(applicationContext)
            val notification =
                NotificationCompat
                    .Builder(applicationContext, Channels.SYNC)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(applicationContext.getString(R.string.telegram_sending))
                    .setOngoing(true)
                    .build()
            return ForegroundInfo(NOTIFICATION_ID, notification)
        }

        companion object {
            private const val TAG = "TelegramForward"
            private const val TEXT = "text"
            private const val CHAT = "chat"
            private const val QUEUED_AT = "queuedAt"
            private const val NOTIFICATION_ID = 70_002
            private val GIVE_UP_AFTER_MS = TimeUnit.HOURS.toMillis(24)

            /** Telegram takes 4096 characters; WorkManager 10 KB, at up to 3 bytes each. */
            private const val MAX_PART = 3_000

            fun request(
                text: String,
                chat: Long,
                queuedAt: Long,
            ): OneTimeWorkRequest =
                OneTimeWorkRequestBuilder<TelegramForwardWorker>()
                    .setInputData(workDataOf(TEXT to text, CHAT to chat, QUEUED_AT to queuedAt))
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                    .build()

            /** [text] in pieces Telegram accepts, never cutting an emoji in half. */
            fun split(text: String): List<String> =
                buildList {
                    var start = 0
                    while (text.length - start > MAX_PART) {
                        val end = start + MAX_PART
                        val cut = if (text[end - 1].isHighSurrogate()) end - 1 else end
                        add(text.substring(start, cut))
                        start = cut
                    }
                    add(text.substring(start))
                }
        }
    }
