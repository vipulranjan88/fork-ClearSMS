package app.clearsms.data.forward

import app.clearsms.data.repository.SenderNormalizer
import kotlinx.serialization.Serializable

/**
 * One auto-forward the user set up: which incoming SMS to copy, and to whom.
 * See docs/auto-forward.md for the behaviour as a whole.
 */
@Serializable
data class ForwardRule(
    val id: String,
    val name: String,
    /** Phone numbers a copy goes to, as the user entered them; empty without [viaSms]. */
    val recipients: List<String>,
    /** Only messages received on this SIM (subscription id); null = any SIM. */
    val receivingSim: Int? = null,
    /** SIM the copies are sent from; null = the phone's default (single-SIM phones). */
    val sendingSim: Int? = null,
    /** Sender must match one of these; empty = any sender. */
    val senders: List<String> = emptyList(),
    /** Text must contain one of these; empty = any text. */
    val texts: List<String> = emptyList(),
    val enabled: Boolean = true,
    /** Copies go to [recipients] by SMS. The default, so forwards saved before Telegram existed keep working. */
    val viaSms: Boolean = true,
    /** Copies go to the linked Telegram chat. At least one of the two is always on. */
    val viaTelegram: Boolean = false,
) {
    /** Whether this rule, switched on or not, picks the message. Both filters must match when both are set. */
    fun matches(
        sender: String,
        body: String,
        subscriptionId: Int?,
    ): Boolean =
        (receivingSim == null || receivingSim == subscriptionId) &&
            (senders.isEmpty() || senders.any { senderMatches(it, sender) }) &&
            (texts.isEmpty() || texts.any { body.contains(it, ignoreCase = true) })

    /**
     * Whether [other] would forward exactly the same thing: same ways, same
     * SIMs, same numbers and same filters. The name and the switch do not count, nor do
     * order, letter case or the formatting of a phone number.
     */
    fun isDuplicateOf(other: ForwardRule): Boolean = identity() == other.identity()

    private fun identity(): List<Any?> =
        listOf(
            viaSms,
            viaTelegram,
            receivingSim,
            sendingSim,
            recipients.mapTo(HashSet(), ::phoneKey),
            senders.mapTo(HashSet(), ::senderKey),
            texts.mapTo(HashSet()) { it.lowercase() },
        )

    companion object {
        /** What people and contact apps put between the digits, invisible direction marks included. */
        private val NUMBER_FORMATTING = Regex("[\\s().\\-\\p{Pd}\\p{Z}\\p{Cf}]")

        /** "+1 (555) 123-4567" as "+15551234567"; anything with letters stays as it is. */
        fun plainNumber(entry: String): String = if (entry.any { it.isLetter() }) entry else entry.replace(NUMBER_FORMATTING, "")

        /** Equal for two spellings of one phone number. */
        fun phoneKey(number: String): String = SenderNormalizer.normalize(plainNumber(number))

        /** A whole phone number matches in any format; anything else matches as part of the sender. */
        private fun senderMatches(
            filter: String,
            sender: String,
        ): Boolean =
            SenderNormalizer.sameSender(plainNumber(filter), sender) ||
                (!SenderNormalizer.isPhoneNumber(plainNumber(filter)) && sender.contains(filter, ignoreCase = true))

        /** Only whole phone numbers are normalized: "VM-HDFC" and "HDFC" pick different messages. */
        private fun senderKey(filter: String): String =
            if (SenderNormalizer.isPhoneNumber(plainNumber(filter))) phoneKey(filter) else filter.lowercase()
    }
}

/** One copy to send. */
data class ForwardCopy(
    val recipient: String,
    val sendingSim: Int?,
)

/** Decides which copies an incoming message produces. Pure, so every rule of it is unit-tested. */
object ForwardPlanner {
    /**
     * Starts every forwarded copy, and is how another phone running this app
     * recognises one. Never translate or change it: a phone that does not
     * recognise a copy may forward it again, and two phones forwarding to
     * each other would then never stop.
     */
    const val MARKER = "Fwd from "

    /** The text of a copy: who it came from, then the message unchanged. */
    fun copyText(
        sender: String,
        body: String,
    ): String = "$MARKER$sender: $body"

    /**
     * The copies to send by SMS for one message. Each number gets it once, from the
     * first matching rule, however many rules match. Never sends a message
     * back to its own sender, and never forwards a forwarded copy.
     */
    fun copiesFor(
        rules: List<ForwardRule>,
        sender: String,
        body: String,
        subscriptionId: Int?,
    ): List<ForwardCopy> {
        if (body.startsWith(MARKER)) return emptyList()
        return rules
            .filter { it.enabled && it.viaSms && it.matches(sender, body, subscriptionId) }
            .flatMap { rule -> rule.recipients.map { ForwardCopy(ForwardRule.plainNumber(it), rule.sendingSim) } }
            .filterNot { SenderNormalizer.sameSender(it.recipient, sender) }
            .distinctBy { ForwardRule.phoneKey(it.recipient) }
    }

    /** Whether the linked Telegram chat gets a copy: one, however many rules match. */
    fun goesToTelegram(
        rules: List<ForwardRule>,
        sender: String,
        body: String,
        subscriptionId: Int?,
    ): Boolean = !body.startsWith(MARKER) && rules.any { it.enabled && it.viaTelegram && it.matches(sender, body, subscriptionId) }
}
