package app.clearsms.work

import app.clearsms.data.db.MessageDao
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The alarms that are keyed by a database row id - scheduled messages and
 * bill reminders - around a backup restore, which gives those ids to other
 * rows. An alarm left over from before the restore could otherwise fire a
 * restored message at the wrong time.
 */
@Singleton
class RestoreAlarms
    @Inject
    constructor(
        private val messageDao: MessageDao,
        private val scheduledSendAlarms: ScheduledSendAlarms,
        private val reminderAlarmScheduler: ReminderAlarmScheduler,
    ) {
        /** Cancels the alarm of every row that has one. */
        suspend fun cancelAll() {
            messageDao.scheduledMessages().forEach { scheduledSendAlarms.cancel(it.id) }
            reminderAlarmScheduler.cancelUpcoming()
        }

        /** Registers an alarm for every row that needs one. */
        suspend fun armAll() {
            messageDao.scheduledMessages().forEach { message ->
                message.scheduledAt?.let { scheduledSendAlarms.arm(message.id, it) }
            }
            reminderAlarmScheduler.rescheduleAll()
        }
    }
