package dev.locus.core.ondevice

import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ContextFitTest {
    private var n = 0
    private fun msg(role: Role, vararg parts: Part) = Message("m${n++}", "c", role, parts.toList(), n.toLong())

    private fun session(steps: Int): List<Message> = buildList {
        add(msg(Role.USER, Part.Text("build the site")))
        repeat(steps) { i ->
            add(msg(Role.ASSISTANT, Part.Text("step $i"), Part.ToolCall("c$i", "run_command", "{}")))
            add(msg(Role.TOOL, Part.ToolResult("c$i", "run_command", "x".repeat(2_000))))
        }
        add(msg(Role.USER, Part.Text("go on")))
    }

    private fun cost(list: List<Message>) = list.sumOf { m -> ContextFit.tokensOfChars(m.parts.sumOf { if (it is Part.Text) it.text.length else if (it is Part.ToolResult) it.content.length else 60 }) }

    @Test
    fun `a short chat is sent as it is`() {
        val messages = session(2)
        val fitted = ContextFit.fit(messages, 8_000, 100, 0)
        assertEquals(0, fitted.start)
        assertEquals(messages, fitted.messages)
    }

    @Test
    fun `a long chat is cut to fit and starts on a user message that carries a note`() {
        val messages = session(60)
        val fitted = ContextFit.fit(messages, 8_000, 100, 0)
        assertTrue(fitted.start > 0)
        assertTrue(cost(fitted.messages) < ON_DEVICE_CONTEXT_TOKENS - 3_000)
        assertEquals(Role.USER, fitted.messages.first().role)
        assertTrue(fitted.messages.first().text.contains("build the site"))
        assertEquals(messages.last(), fitted.messages.last())
        assertTrue(fitted.messages.drop(1).first().role != Role.TOOL)
    }

    @Test
    fun `the window start stays put while it still fits, so the engine can reuse its conversation`() {
        val first = ContextFit.fit(session(60), 8_000, 100, 0)
        val grown = ContextFit.fit(session(61), 8_000, 100, first.start)
        assertEquals(first.start, grown.start)
    }

    @Test
    fun `a huge tool result is cut`() {
        val big = listOf(msg(Role.USER, Part.Text("read it")), msg(Role.ASSISTANT, Part.ToolCall("c", "read_file", "{}")), msg(Role.TOOL, Part.ToolResult("c", "read_file", "y".repeat(100_000))))
        val fitted = ContextFit.fit(big, 8_000, 100, 0)
        assertTrue(fitted.messages.last().toolResults.single().content.length < 9_000)
    }

    @Test
    fun `a deeper cut keeps less`() {
        val messages = session(60)
        assertTrue(ContextFit.fit(messages, 8_000, 55, 0).messages.size < ContextFit.fit(messages, 8_000, 100, 0).messages.size)
    }
}
