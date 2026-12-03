package dev.locus.core.data.agent

import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.SubagentStatus
import dev.locus.core.model.SubagentTools
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the runner tidies when the app starts after being killed: saved queued messages (of deleted chats,
 * or already in their chat), imported chats (left alone), and a parent cut off in agent_send to a helper
 * that had finished its own turn. Pinned before AgentRunner.recoverInterrupted is split (#359).
 */
class StartupRecoveryTest {
    private var clock = 1_000L
    private fun assistant(chat: String, id: String, vararg parts: Part) = Message(id, chat, Role.ASSISTANT, parts.toList(), clock++)

    @Test
    fun `saved queued messages of deleted chats and those already sent are dropped, the rest wait`() = runTest {
        val g = TestGraph(backgroundScope)
        val chat = g.conversations.create(null).id
        // What the killed process left on disk.
        val saved = MessageQueue(File(g.context.noBackupFilesDir, "queued"))
        saved.add("deleted-chat", "for a chat that's gone")
        val sent = saved.add(chat, "already in the chat")
        val waiting = saved.add(chat, "still waiting")
        g.conversations.append(Message(sent.id, chat, Role.USER, listOf(Part.Text(sent.text)), clock++))
        val runner = g.runner
        runCurrent()

        assertEquals(listOf(waiting.id), runner.states.value.getValue(chat).queued.map { it.id })
        assertNull(runner.states.value["deleted-chat"]?.queued?.takeIf { it.isNotEmpty() })
        assertEquals(listOf(sent.id), g.conversations.history(chat).map { it.id })
    }

    @Test
    fun `an imported chat is left as it is`() = runTest {
        val g = TestGraph(backgroundScope)
        val chat = g.importChat(ChatImportSource.CLAUDE, "abc", "Notes", listOf("Hi", "Hello"))
        g.conversations.append(assistant(chat, "a1", Part.ToolCall("k1", "read_file", "{}")))
        val before = g.conversations.history(chat).map { it.id }
        val runner = g.runner
        runCurrent()

        assertEquals(before, g.conversations.history(chat).map { it.id })
        assertFalse(runner.states.value[chat]?.interrupted == true)
    }

    @Test
    fun `a parent cut off in agent_send is told which helper it was, and a helper without open calls is only marked`() = runTest {
        val g = TestGraph(backgroundScope)
        val repo = g.conversations
        val parent = repo.create(null).id
        repo.appendUserMessage(parent, "ask the researcher again")
        repo.createHelper("helper", parent, "spawn1", "researcher", "Researcher #1", null, null, "system")
        repo.append(Message("hu", "helper", Role.USER, listOf(Part.Text("task")), clock++))
        repo.append(assistant("helper", "h1", Part.Text("Found it.")))
        repo.append(assistant(parent, "p1", Part.ToolCall("send1", SubagentTools.SEND, """{"agent_id":"helper","message":"more"}""")))
        val runner = g.runner
        runCurrent()

        assertEquals(SubagentStatus.INTERRUPTED, repo.get("helper")?.agentStatus)
        assertEquals(listOf("hu", "h1"), repo.history("helper").map { it.id })
        val result = repo.history(parent).last().toolResults.single()
        assertEquals("send1", result.callId)
        assertTrue("helper" in result.content && "Researcher #1" in result.content, result.content)
        assertTrue(runner.states.value.getValue(parent).interrupted)
    }
}
