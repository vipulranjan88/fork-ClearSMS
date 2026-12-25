package app.clearsms.sms

import app.clearsms.data.forward.ForwardPlanner
import app.clearsms.data.forward.ForwardRule
import app.clearsms.data.forward.ForwardRuleStore
import app.clearsms.diagnostics.Diag
import app.clearsms.diagnostics.DiagField.Companion.count
import app.clearsms.diagnostics.DiagField.Companion.flag
import app.clearsms.telegram.TelegramOutbox
import app.clearsms.telegram.TelegramStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sends copies of a just-received SMS as the user's auto-forwards ask.
 * Called for live deliveries only, after the message was stored and notified;
 * never throws, so forwarding cannot harm receiving.
 *
 * Copies go through [SmsSender], so each one is an ordinary sent message in
 * the conversation with its recipient, with status and retry. A copy for
 * Telegram is only queued here: it needs internet, and receiving must not wait.
 */
@Singleton
class AutoForwarder
    @Inject
    constructor(
        private val store: ForwardRuleStore,
        private val smsSender: SmsSender,
        private val subscriptions: SubscriptionSource,
        private val telegram: TelegramOutbox,
        private val telegramStore: TelegramStore,
    ) {
        /** [isCode]: the message carries a one-time code, which a forward may leave out. */
        suspend fun onReceived(
            sender: String,
            body: String,
            subscriptionId: Int?,
            isCode: Boolean,
        ) {
            try {
                val rules = store.rules.first()
                queueForTelegram(rules, sender, body, subscriptionId, isCode)
                val copies = ForwardPlanner.copiesFor(rules, sender, body, subscriptionId, isCode)
                if (copies.isEmpty()) return
                val sims = subscriptions.activeSims()
                // The slot alone: an unusual letter in a carrier's name would make every copy cost more SMS.
                val sim = receivingSim(sims, subscriptionId)?.let { SimLabel.slotFirst(it.slotIndex + 1, "") }
                val text = ForwardPlanner.copyText(sender, body, sim)
                var sent = 0
                for (copy in copies) {
                    // The other SIM is not a substitute: it may cost money or
                    // show a number the user did not mean to use. An empty
                    // list means "unknown", not "no SIM".
                    val simMissing = copy.sendingSim != null && sims.isNotEmpty() && sims.none { it.subscriptionId == copy.sendingSim }
                    if (simMissing) continue
                    try {
                        smsSender.send(copy.recipient, text, copy.sendingSim ?: defaultSim(sims))
                        sent++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Diag.e(TAG, "forward failed", e, flag("chosenSim", copy.sendingSim != null))
                    }
                }
                Diag.i(TAG, "forwarded", count("copies", copies.size), count("sent", sent))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diag.e(TAG, "auto forward failed", e)
            }
        }

        /** On its own, so that a problem here never stops the SMS copies. */
        private suspend fun queueForTelegram(
            rules: List<ForwardRule>,
            sender: String,
            body: String,
            subscriptionId: Int?,
            isCode: Boolean,
        ) {
            if (rules.none { it.viaTelegram }) return
            try {
                val firstChat =
                    telegramStore.account
                        .first()
                        ?.chats
                        ?.firstOrNull()
                        ?.key
                val chats = ForwardPlanner.telegramChatsFor(rules, sender, body, subscriptionId, isCode, firstChat)
                if (chats.isEmpty()) return
                val sim =
                    receivingSim(
                        subscriptions.activeSims(),
                        subscriptionId,
                    )?.let { SimLabel.slotFirst(it.slotIndex + 1, it.displayName) }
                telegram.enqueue(ForwardPlanner.copyText(sender, body, sim), chats)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diag.e(TAG, "queueing for Telegram failed", e)
            }
        }

        /** The SIM a message arrived on, or null when there is only one and naming it would say nothing. */
        private fun receivingSim(
            sims: List<SimInfo>,
            subscriptionId: Int?,
        ): SimInfo? = if (sims.size < 2) null else sims.firstOrNull { it.subscriptionId == subscriptionId }

        /** With two SIMs and no choice, name one: the platform default may be "ask every time", which cannot be asked here. */
        private fun defaultSim(sims: List<SimInfo>): Int? =
            if (sims.size < 2) null else SimSelector.choose(sims, null, null, subscriptions.defaultSmsSubscriptionId())

        private companion object {
            const val TAG = "AutoForwarder"
        }
    }
