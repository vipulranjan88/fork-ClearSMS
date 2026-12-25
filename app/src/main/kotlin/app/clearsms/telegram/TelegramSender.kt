package app.clearsms.telegram

import app.clearsms.di.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Sends to a linked chat, following it when Telegram moved it. */
class TelegramSender
    @Inject
    constructor(
        private val store: TelegramStore,
        private val api: TelegramApi,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) {
        /** Null when the text arrived. */
        suspend fun send(
            account: TelegramAccount,
            chat: LinkedChat,
            text: String,
        ): TelegramError? =
            withContext(ioDispatcher) {
                var result = api.send(account.token, chat.id, text)
                val movedTo = (result as? TelegramResult.Failed)?.movedTo
                if (movedTo != null) {
                    store.moveChat(chat.key, movedTo)
                    result = api.send(account.token, movedTo, text)
                }
                if (result is TelegramResult.Ok) store.noteResult(chat.key, null)
                (result as? TelegramResult.Failed)?.error
            }
    }
