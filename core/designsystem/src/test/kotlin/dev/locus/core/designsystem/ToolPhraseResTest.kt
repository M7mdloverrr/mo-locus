package dev.locus.core.designsystem

import dev.locus.core.model.ToolPhrase
import org.junit.Test
import kotlin.test.assertEquals

/**
 * Every [ToolPhrase] reads from the same string (or plural) in both tenses as when [pastRes] and
 * [presentRes] were one `when` each: the resource's name for every entry, against a golden list.
 */
class ToolPhraseResTest {
    private val names: Map<Int, String> = listOf(R.string::class.java, R.plurals::class.java).flatMap { type ->
        type.fields.map { it.getInt(null) to "${type.simpleName}/${it.name}" }
    }.toMap()

    @Test
    fun everyPhraseReadsTheSameResources() {
        val out = ToolPhrase.entries.joinToString("") { "$it past=${names[it.pastRes()]} present=${names[it.presentRes()]}\n" }
        assertEquals(javaClass.getResource("/tool-phrase-res-golden.txt")!!.readText(), out)
    }
}
