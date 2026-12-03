package dev.locus.core.ui

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.AgentErrorPhrase
import dev.locus.core.agent.AgentErrorText
import dev.locus.core.agent.auth.ChatGptAuthException
import dev.locus.core.agent.home.SkillFrontmatter
import dev.locus.core.agent.home.SkillImportException
import dev.locus.core.agent.integrations.EmailConfig
import dev.locus.core.agent.integrations.EmailConfigException
import dev.locus.core.agent.mcp.McpAuthException
import dev.locus.core.designsystem.UiText
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * core/agent's errors (skill import, MCP and ChatGPT sign-in, the email setting) say in English exactly what the
 * exceptions' messages say, phrase by phrase, and every phrase has its words in each language with the error's
 * own values kept as they are.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentErrorTextsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun resources(locale: Locale): Resources {
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config).resources
    }

    private val english = resources(Locale.US)
    private val spanish = resources(Locale.forLanguageTag("es"))
    private val translations = listOf(spanish, resources(Locale.forLanguageTag("pt-BR")), resources(Locale.forLanguageTag("zh-Hans-CN")))
    private val placeholder = Regex("""%(\d+)\$([sd])""")

    /** Each phrase with values for its placeholders: words for `%s`, numbers for `%d`. */
    private val texts = AgentErrorPhrase.entries.map { p ->
        val values = placeholder.findAll(p.english).map { it.groupValues[1].toInt() to it.groupValues[2] }.distinct().sortedBy { it.first }
            .map { (n, type) -> if (type == "d") 40 + n else "value$n" }.toList()
        AgentErrorText(p, values)
    }

    @Test
    fun `every phrase says the exception's English`() {
        texts.forEach { assertEquals(it.english, it.asString(english), it.phrase.name) }
    }

    @Test
    fun `every phrase is translated and keeps its values`() {
        for (r in translations) {
            texts.forEach { text ->
                val said = text.asString(r)
                text.args.forEach { v -> assertTrue(v.toString() in said, "${text.phrase} lost $v: $said") }
                if (text.args.isNotEmpty() || text.phrase.english.any { it.isLetter() }) assertNotEquals(text.english, said, "${text.phrase} isn't translated")
            }
        }
    }

    @Test
    fun `the old messages are unchanged and the screens word them`() {
        // The exceptions' messages are exactly what core/agent wrote before (logs, tests and the model read them).
        val name = assertFailsWith<SkillImportException> { SkillFrontmatter.validate("---\nname: Bad Name\ndescription: x\n---\n") }
        assertEquals("The skill name “Bad Name” isn't valid. Names use 1–64 lowercase letters, digits and single hyphens, like “pdf-tools”.", name.message)
        val email = assertFailsWith<EmailConfigException> { EmailConfig.parse("smtps://u:p@smtp.example.com imap://imap.example.com extra smtp://x") }
        assertEquals("Expected the SMTP URL, then the IMAP URL, then an optional name.", email.message)

        val fallback = UiText.Plain("fallback")
        assertEquals(name.message, name.userText(fallback).asString(english))
        assertEquals(
            "El nombre de habilidad “Bad Name” no es válido. Los nombres usan de 1 a 64 letras minúsculas, dígitos y guiones sueltos, como “pdf-tools”.",
            name.userText(fallback).asString(spanish),
        )
        assertEquals("Se esperaba la URL SMTP, luego la URL IMAP y luego un nombre opcional.", email.userText(fallback).asString(spanish))
        assertEquals(
            "El inicio de sesión caducó. Vuelve a iniciar sesión en Biblioteca → Conectores.",
            McpAuthException(AgentErrorPhrase.MCP_EXPIRED).userText(fallback).asString(spanish),
        )
        // A value that is Locus's own words is worded too; a server's words stay as they came.
        assertEquals("Ese archivo no es un zip legible (archivo dañado).", SkillImportException(AgentErrorPhrase.SKILL_ZIP_UNREADABLE, AgentErrorText(AgentErrorPhrase.SKILL_ZIP_CORRUPT)).userText(fallback).asString(spanish))
        assertEquals("That file isn't a readable zip (corrupt archive).", SkillImportException(AgentErrorPhrase.SKILL_ZIP_UNREADABLE, AgentErrorText(AgentErrorPhrase.SKILL_ZIP_CORRUPT)).message)
        assertEquals("invalid_grant from the server", ChatGptAuthException("invalid_grant from the server").userText(fallback).asString(spanish))
    }
}
