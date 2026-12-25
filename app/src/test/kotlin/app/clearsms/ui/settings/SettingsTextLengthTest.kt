package app.clearsms.ui.settings

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.io.File

/**
 * Settings rows say what they do in one short line, in every language. A
 * longer explanation belongs behind the row's info button (its `info`).
 */
class SettingsTextLengthTest {
    private val main = File(listOf("src/main", "app/src/main").first { File(it).isDirectory })
    private val rows =
        File(main, "kotlin/app/clearsms/ui/settings/SettingsScreen.kt")
            .readText()
            .substringAfter("private fun settingsRowEntries(")
            .substringBefore("private fun SectionHeader(")

    /** Shown outside a row's own line: explanations, and warnings that must stay in full. */
    private val longByDesign =
        setOf(
            "settings_conversation_shortcuts_on",
            "settings_conversation_shortcuts_off",
            "settings_mms_sending_summary",
            "settings_direct_call_summary",
            "settings_app_lock_summary",
            "settings_finance_currency_forced_summary",
            "settings_auto_backup_note",
            "settings_backup_dir_error",
            "app_lock_paused_banner",
            // Never rendered while PAYPAL_DONATION_ENABLED is false.
            "settings_donate_paypal_summary",
        )

    private fun strings(file: File): Map<String, String> =
        Regex("<string name=\"([^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
            .findAll(file.readText())
            .associate { it.groupValues[1] to it.groupValues[2] }

    @Test
    fun `every settings row text is one short line in every language`() {
        val used = Regex("R\\.string\\.(\\w+)").findAll(rows).map { it.groupValues[1] }.toSet() - longByDesign
        assertThat(used.size).isGreaterThan(40)
        val files = File(main, "res").walk().filter { it.name == "strings.xml" }.toList()
        assertThat(files).hasSize(8)
        val tooLong =
            files.flatMap { file ->
                strings(file)
                    .filter { (name, text) -> name in used && !name.startsWith("url_") && text.length > MAX_LENGTH }
                    .map { (name, text) -> "${file.parentFile?.name}: $name (${text.length})" }
            }
        assertWithMessage("shorten these, or move the detail behind the info button").that(tooLong).isEmpty()
    }

    @Test
    fun `rows with an info button keep their full explanation`() {
        for (name in listOf("mms_sending_summary", "direct_call_summary", "conversation_shortcuts_on", "app_lock_summary")) {
            assertWithMessage(name).that(rows).contains("R.string.settings_$name")
        }
        assertThat(Regex("info =").findAll(rows).count()).isAtLeast(5)
    }

    private companion object {
        const val MAX_LENGTH = 60
    }
}
