package app.clearsms.data.forward

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ForwardPlannerTest {
    private val base = ForwardRule(id = "a", name = "Forward 1", recipients = listOf("+15550001111"))

    private fun copies(
        vararg rules: ForwardRule,
        sender: String = "VM-HDFCBK",
        body: String = "Rs 500 debited",
        sim: Int? = 1,
        isCode: Boolean = false,
    ) = ForwardPlanner.copiesFor(rules.toList(), sender, body, sim, isCode)

    @Test
    fun `without filters every message is copied to every number, from the chosen SIM`() {
        val rule = base.copy(recipients = listOf("+15550001111", "+15550002222"), sendingSim = 2)

        assertThat(copies(rule)).containsExactly(ForwardCopy("+15550001111", 2), ForwardCopy("+15550002222", 2)).inOrder()
    }

    @Test
    fun `a switched-off rule sends nothing`() {
        assertThat(copies(base.copy(enabled = false))).isEmpty()
    }

    @Test
    fun `the text filter ignores case and any one entry is enough`() {
        val rule = base.copy(texts = listOf("otp", "DEBITED"))

        assertThat(copies(rule)).hasSize(1)
        assertThat(copies(rule, body = "Your OTP is 1234")).hasSize(1)
        assertThat(copies(rule, body = "Hello")).isEmpty()
    }

    @Test
    fun `the sender filter matches part of a name, and a phone number in any format`() {
        assertThat(copies(base.copy(senders = listOf("hdfc")))).hasSize(1)
        assertThat(copies(base.copy(senders = listOf("ICICI")))).isEmpty()
        val person = base.copy(senders = listOf("+1 (555) 123-4567"))
        assertThat(copies(person, sender = "+15551234567")).hasSize(1)
        assertThat(copies(person, sender = "+15551234568")).isEmpty()
    }

    @Test
    fun `sender and text filters must both match`() {
        val rule = base.copy(senders = listOf("HDFC"), texts = listOf("debited"))

        assertThat(copies(rule)).hasSize(1)
        assertThat(copies(rule, body = "Hello")).isEmpty()
        assertThat(copies(rule, sender = "ICICI")).isEmpty()
    }

    @Test
    fun `a rule for one receiving SIM ignores the other SIM and an unknown one`() {
        val rule = base.copy(receivingSim = 1)

        assertThat(copies(rule, sim = 1)).hasSize(1)
        assertThat(copies(rule, sim = 2)).isEmpty()
        assertThat(copies(rule, sim = null)).isEmpty()
        assertThat(copies(base, sim = null)).hasSize(1)
    }

    @Test
    fun `a number gets one copy however many rules match, from the first of them`() {
        val first = base.copy(sendingSim = 1)
        val second = base.copy(id = "b", texts = listOf("debited"), sendingSim = 2, recipients = listOf("+1 555 000 1111", "+15550002222"))

        assertThat(copies(first, second)).containsExactly(ForwardCopy("+15550001111", 1), ForwardCopy("+15550002222", 2)).inOrder()
    }

    @Test
    fun `a message is never sent back to its own sender`() {
        assertThat(copies(base, sender = "+1 555-000-1111")).isEmpty()
    }

    @Test
    fun `a forwarded copy is never forwarded again, so two phones cannot loop`() {
        val copy = ForwardPlanner.copyText("VM-HDFCBK", "Rs 500 debited", null)

        assertThat(copy).isEqualTo("Fwd from VM-HDFCBK: Rs 500 debited")
        assertThat(copies(base, sender = "+15559998888", body = copy)).isEmpty()
    }

    @Test
    fun `name, switch, order, case and number format do not make a rule different`() {
        val rule = base.copy(recipients = listOf("+15550001111", "+15550002222"), senders = listOf("HDFC", "SBI"), texts = listOf("OTP"))
        val same =
            rule.copy(
                id = "b",
                name = "Other",
                enabled = false,
                recipients = listOf("+1 555 000 2222", "+1-555-000-1111"),
                senders = listOf("sbi", "hdfc"),
                texts = listOf("otp"),
            )

        assertThat(rule.isDuplicateOf(same)).isTrue()
    }

    @Test
    fun `a different number, SIM or filter makes a rule different`() {
        val different =
            listOf(
                base.copy(recipients = listOf("+15550002222")),
                base.copy(recipients = base.recipients + "+15550002222"),
                base.copy(sendingSim = 1),
                base.copy(receivingSim = 1),
                base.copy(senders = listOf("HDFC")),
                base.copy(texts = listOf("HDFC")),
            )

        different.forEach { assertThat(base.isDuplicateOf(it)).isFalse() }
        assertThat(base.copy(senders = listOf("VM-HDFC")).isDuplicateOf(base.copy(senders = listOf("HDFC")))).isFalse()
    }

    @Test
    fun `each forward decides about one-time codes, and codes go out unless switched off`() {
        val without = base.copy(id = "b", recipients = listOf("+15550002222"), forwardCodes = false)

        assertThat(copies(base, without, isCode = true).map { it.recipient }).containsExactly("+15550001111")
        assertThat(copies(base, without, isCode = false)).hasSize(2)
        assertThat(base.isDuplicateOf(base.copy(forwardCodes = false))).isFalse()
    }

    @Test
    fun `each forward has its own chats, and a chat gets one copy however many match`() {
        val family = base.copy(viaTelegram = true, telegramChats = listOf(1, 2))
        val work = base.copy(id = "b", viaTelegram = true, telegramChats = listOf(2, 3))
        val old = base.copy(id = "c", viaTelegram = true)

        fun chats(
            vararg rules: ForwardRule,
            firstChat: Long? = 7,
            isCode: Boolean = false,
        ) = ForwardPlanner.telegramChatsFor(rules.toList(), "HDFC", "hello", 1, isCode, firstChat)
        assertThat(chats(family, work)).containsExactly(1L, 2L, 3L).inOrder()
        assertThat(chats(old)).containsExactly(7L)
        assertThat(chats(old, firstChat = null)).isEmpty()
        assertThat(chats(family.copy(forwardCodes = false), isCode = true)).isEmpty()
        assertThat(family.isDuplicateOf(family.copy(telegramChats = listOf(2, 1)))).isTrue()
        assertThat(family.isDuplicateOf(work)).isFalse()
    }

    @Test
    fun `a copy names the SIM only when there is one to name, and is still recognised as a copy`() {
        assertThat(ForwardPlanner.copyText("HDFC", "Hi", null)).isEqualTo("Fwd from HDFC: Hi")
        val copy = ForwardPlanner.copyText("HDFC", "Hi", "SIM 2 - Jio")
        assertThat(copy).isEqualTo("Fwd from HDFC (SIM 2 - Jio): Hi")
        assertThat(copies(base, body = copy)).isEmpty()
    }
}
