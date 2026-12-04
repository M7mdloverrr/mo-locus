package dev.locus.core.designsystem

import dev.locus.core.model.ToolActivity
import org.junit.Test
import kotlin.test.assertEquals

/**
 * Every [ToolActivity] reads from the same string as when [res] was one `when`: the resource's name for
 * every entry, against a golden list.
 */
class ToolActivityResTest {
    private val names: Map<Int, String> = R.string::class.java.fields.associate { it.getInt(null) to "string/${it.name}" }

    @Test
    fun everyActivityReadsTheSameString() {
        val out = ToolActivity.entries.joinToString("") { "$it => ${names[it.res()]}\n" }
        assertEquals(javaClass.getResource("/tool-activity-res-golden.txt")!!.readText(), out)
    }
}
