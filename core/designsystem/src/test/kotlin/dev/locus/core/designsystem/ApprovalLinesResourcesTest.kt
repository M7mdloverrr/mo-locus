package dev.locus.core.designsystem

import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The approval lines' strings say in English exactly what the tools' `describe` says (the audit log's
 * words), phrase by phrase and count by count, and every phrase has its words in each language with the
 * call's values kept as they are.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ApprovalLinesResourcesTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun resources(locale: Locale): Resources {
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config).resources
    }

    private val english = resources(Locale.US)
    private val translations = listOf(Locale.forLanguageTag("es"), Locale.forLanguageTag("pt-BR"), Locale.forLanguageTag("zh-Hans-CN")).map(::resources)
    private val placeholder = Regex("""%(\d+)\$([sd])""")

    /** Each phrase with values for its placeholders: words for `%s`, [count] for `%d`. */
    private fun lines(count: Int) = ApprovalPhrase.entries.map { p ->
        val template = if (p.plural && count == 1) p.englishOne!! else p.english
        val values = placeholder.findAll(template).map { it.groupValues[1].toInt() to it.groupValues[2] }.distinct().sortedBy { it.first }
            .map { (n, type) -> if (type == "d") count else "value$n" }.toList()
        ApprovalLineText(p, values, count = count.takeIf { p.plural })
    }

    @Test
    fun everyPhraseSaysTheToolsEnglish() {
        for (count in listOf(1, 2, 5)) {
            lines(count).forEach { assertEquals(it.english, it.asString(english), "${it.phrase} count=$count") }
        }
    }

    @Test
    fun everyPhraseIsTranslatedAndKeepsItsValues() {
        for (r in translations) {
            lines(3).forEach { line ->
                val said = line.asString(r)
                line.args.forEach { v -> assertTrue(v.toString() in said, "${line.phrase} lost $v: $said") }
            }
            assertNotEquals(ApprovalLineText(ApprovalPhrase.DELETE_TO_TRASH, "a.txt").english, ApprovalLineText(ApprovalPhrase.DELETE_TO_TRASH, "a.txt").asString(r))
        }
    }

    @Test
    fun aLineInsideALineIsWordedInTheSameLanguage() {
        val line = ApprovalLineText(ApprovalPhrase.COMMIT, ApprovalLineText(ApprovalPhrase.COMMIT_ALL_CHANGES), "Fix it")
        assertEquals("Commit all changes: “Fix it”", line.asString(english))
        val spanish = resources(Locale.forLanguageTag("es"))
        assertEquals("Hacer commit de todos los cambios: “Fix it”", line.asString(spanish))
    }

    @Test
    fun theCardWordsTheLineAndKeepsWhyItAsks() {
        val line = ApprovalLineText(ApprovalPhrase.RUN_COMMAND, "rm -rf build")
        val summary = "Run: rm -rf build\nThis run read a web page, so Al-Musaed asks."
        assertEquals(summary, localizedApprovalSummary(english, summary, line))
        val spanish = resources(Locale.forLanguageTag("es"))
        assertEquals("Ejecutar: rm -rf build\nThis run read a web page, so Al-Musaed asks.", localizedApprovalSummary(spanish, summary, line))
        // Without a line, or when the summary doesn't start with the line's English, it is shown as it came.
        assertEquals(summary, localizedApprovalSummary(spanish, summary, null))
        assertEquals("Run: ls", localizedApprovalSummary(spanish, "Run: ls", line))
    }

    @Test
    fun theCardWordsWhyItAsksWhereItHasTheWords() {
        val line = ApprovalLineText(ApprovalPhrase.RUN_COMMAND, "ls")
        val taint = ApprovalLineText(ApprovalPhrase.REASON_TAINT_OUTWARD, ApprovalLineText(ApprovalPhrase.REASON_SOURCES_MORE, "email_read, fetch_url, web_read", 2))
        // The English AgentLoop wrote before the reason became data, word for word.
        assertEquals(
            "Tainted run: it has read outside content (from email_read, fetch_url, web_read and 2 more), which could be steering it. " +
                "This sends or changes something outside the phone.",
            taint.english,
        )
        val summary = "Run: ls\n${taint.english}\nA reason Al-Musaed has no words for."
        assertEquals(summary, localizedApprovalSummary(english, summary, line, listOf(taint)))
        val spanish = resources(Locale.forLanguageTag("es"))
        assertEquals(
            "Ejecutar: ls\nEjecución contaminada: ha leído contenido externo (de email_read, fetch_url, web_read y 2 más), que podría estar " +
                "dirigiéndola. Esto envía o cambia algo fuera del teléfono.\nA reason Al-Musaed has no words for.",
            localizedApprovalSummary(spanish, summary, line, listOf(taint)),
        )
        // A reason the summary doesn't say (a rule held back replaced it) changes nothing but the line.
        assertEquals("Ejecutar: ls\nSomething else.", localizedApprovalSummary(spanish, "Run: ls\nSomething else.", line, listOf(taint)))
        // Without the line's data, its reasons are still worded.
        assertEquals("ls\nEsto crea un nuevo despliegue de Netlify.", localizedApprovalSummary(spanish, "ls\nThis creates a new Netlify deploy.", null, listOf(ApprovalLineText(ApprovalPhrase.REASON_NETLIFY_DRAFT))))
    }

    @Test
    fun aCalendarRowSaysItsLabelAndLocusWordsInTheLanguage() {
        val spanish = resources(Locale.forLanguageTag("es"))
        assertEquals("Applies to", ApprovalLineText(ApprovalPhrase.ROW_APPLIES_TO).asString(english))
        assertEquals("Se aplica a", ApprovalLineText(ApprovalPhrase.ROW_APPLIES_TO).asString(spanish))
        val value = ApprovalLineText(ApprovalPhrase.ROW_VALUE_EVENT, ApprovalLineText(ApprovalPhrase.ROW_VALUE_NO_TITLE), "Tue 10 Nov 2026, 09:00")
        assertEquals("(no title) · Tue 10 Nov 2026, 09:00", value.asString(english))
        assertEquals("(sin título) · Tue 10 Nov 2026, 09:00", value.asString(spanish))
    }
}
