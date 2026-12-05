package dev.locus.core.data.agent

import dev.locus.core.agent.ApprovalOrigin
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.BudgetLimit
import dev.locus.core.model.ToolRisk
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.data.EnglishResources
import dev.locus.core.linux.EngineText
import dev.locus.core.model.toolActivity
import dev.locus.core.model.toolLabel
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The status notification's rules, and its words: rendered from the English strings, exactly the English
 * core/data wrote before they followed the app's language (docs/design/localization.md, "Notifications").
 */
class AgentStatusTest {
    private fun EngineText.en() = EnglishResources.render(this)

    // The status's words in English, with the core's own tool and budget phrases (the app's are checked in NotificationWordsTest).
    private val AgentStatus.text: String get() = text { toolActivity(it) }.en()
    private val AgentStatus.chip: String get() = chip { it.en() }
    private val AgentStatus.detail: String? get() = detail({ toolLabel(it.toolName, it.argumentsJson, done = false) }) { it.english }?.en()

    private fun approval(chat: String = "a", tool: String = "run_command", summary: String = "Run ls", origin: ApprovalOrigin? = null) =
        ApprovalRequest(chat, "call-$tool", tool, ToolRisk.EXECUTE, summary, """{"command":"ls"}""", origin = origin)

    private fun question(chat: String = "a", options: List<String> = emptyList(), multi: Boolean = false, allowOther: Boolean = true) =
        UserQuestion(chat, "q-$chat", "Which branch?", options, multi, allowOther)

    @Test
    fun `a user run starting says Working`() {
        val status = agentStatus(mapOf("a" to RunState(running = true)), emptyList())
        assertEquals("Working…", status.text)
        assertEquals("Working", status.chip)
        assertTrue(status.promotable)
        assertNull(status.detail)
        assertEquals("Al-Musaed is working", status.title.en())
        assertEquals("a", status.chatId)
    }

    @Test
    fun `the chip counts steps from the second one`() {
        assertEquals("Working", agentStatus(mapOf("a" to RunState(running = true, step = 1)), emptyList()).chip)
        assertEquals("Step 2", agentStatus(mapOf("a" to RunState(running = true, step = 2)), emptyList()).chip)
        assertEquals("Step 99", agentStatus(mapOf("a" to RunState(running = true, step = 99)), emptyList()).chip)
        // "Step 100" would be cut off in the chip.
        assertEquals("Working", agentStatus(mapOf("a" to RunState(running = true, step = 100)), emptyList()).chip)
    }

    @Test
    fun `chips always fit`() {
        listOf(0, 1, 5, 42, 99, 100, 1000).forEach { step ->
            val chip = agentStatus(mapOf("a" to RunState(running = true, step = step)), emptyList()).chip
            assertTrue(chip.length <= AgentStatus.CHIP_MAX, chip)
        }
    }

    @Test
    fun `a tool in use and helpers are in the text`() {
        assertEquals("Browsing", agentStatus(mapOf("a" to RunState(running = true, activeTool = "browser_click")), emptyList()).text)
        assertEquals("Working · 2 helpers", agentStatus(mapOf("a" to RunState(running = true, helpers = 2)), emptyList()).text)
        assertEquals("Running a command · 1 helper", agentStatus(mapOf("a" to RunState(running = true, activeTool = "run_command", helpers = 1)), emptyList()).text)
    }

    @Test
    fun `a waiting approval asks, with its title and summary`() {
        val request = approval()
        val status = agentStatus(mapOf("a" to RunState(running = true, step = 4, approvals = listOf(request))), emptyList())
        assertEquals("Waiting for your approval", status.text)
        assertEquals("Asks", status.chip)
        assertSame(request, status.approval)
        assertNull(status.question)
        assertEquals("Run `ls`?\nRun ls", status.detail)
        assertEquals("Al-Musaed needs you", status.title.en())
    }

    @Test
    fun `a helper's approval names the helper`() {
        val request = approval(origin = ApprovalOrigin("h1", "Researcher #2"))
        val status = agentStatus(mapOf("a" to RunState(helpers = 1, approvals = listOf(request))), emptyList())
        assertEquals("Waiting for your approval · 1 helper", status.text)
        assertEquals("Researcher #2: Run `ls`?\nRun ls", status.detail)
        assertTrue(status.promotable)
    }

    @Test
    fun `a waiting question asks, and an approval comes first`() {
        val q = question(options = listOf("main", "dev", "release"))
        val asking = agentStatus(mapOf("a" to RunState(running = true)), listOf(q))
        assertEquals("Waiting for your answer", asking.text)
        assertEquals("Asks", asking.chip)
        assertSame(q, asking.question)
        assertEquals("Which branch?\n1. main\n2. dev\n3. release", asking.detail)

        val both = agentStatus(mapOf("a" to RunState(running = true, approvals = listOf(approval()))), listOf(q))
        assertEquals("Waiting for your approval", both.text)
        assertNull(both.question)
    }

    @Test
    fun `a budget pause needs the user`() {
        val pause = BudgetPause(BudgetLimit.TOKENS, "Paused: reached the 200k-token budget for this task.")
        val status = agentStatus(mapOf("w" to RunState(running = true), "p" to RunState(running = true, step = 5, budgetPause = pause)), emptyList())
        assertEquals("Paused at the task budget", status.text)
        assertEquals("Paused", status.chip)
        assertEquals("Al-Musaed needs you", status.title.en())
        assertEquals("p", status.pausedChat)
        assertEquals("p", status.chatId)
        assertEquals(pause.message, status.detail)

        // An approval comes first: its buttons are the ones offered.
        val withApproval = agentStatus(mapOf("p" to RunState(running = true, budgetPause = pause, approvals = listOf(approval(chat = "p")))), emptyList())
        assertEquals("Asks", withApproval.chip)
        assertNull(withApproval.pausedChat)
    }

    @Test
    fun `a scheduled task's run is never promoted and doesn't change the status`() {
        val scheduled = RunState(running = true, activeTool = "web_fetch", step = 3, helpers = 1, scheduled = true)
        val alone = agentStatus(mapOf("s" to scheduled), listOf(question(chat = "s")))
        assertFalse(alone.promotable)
        assertEquals("Working…", alone.text)
        assertEquals("Working", alone.chip)
        assertNull(alone.question)

        val withUserRun = agentStatus(mapOf("s" to scheduled, "a" to RunState(running = true, step = 2)), emptyList())
        assertTrue(withUserRun.promotable)
        assertEquals("Working…", withUserRun.text)
        assertEquals("Step 2", withUserRun.chip)
    }

    @Test
    fun `nothing running is not promoted`() {
        assertFalse(agentStatus(emptyMap(), emptyList()).promotable)
        assertFalse(agentStatus(mapOf("a" to RunState(running = false, step = 5)), emptyList()).promotable)
    }

    @Test
    fun `background helpers after the turn keep the Live Update`() {
        val status = agentStatus(mapOf("a" to RunState(running = false, helpers = 2)), emptyList())
        assertTrue(status.promotable)
        assertEquals("Working · 2 helpers", status.text)
        assertEquals("Working", status.chip)
    }

    @Test
    fun `question buttons follow the three-action limit`() {
        val three = question(options = listOf("a", "b", "c"), allowOther = false)
        assertTrue(allOptionsAsButtons(three))
        assertEquals(3, questionButtons(three))
        assertEquals("Which branch?", questionBody(three).en())

        val withOther = question(options = listOf("a", "b", "c"))
        assertFalse(allOptionsAsButtons(withOther))
        assertEquals(2, questionButtons(withOther))

        val multi = question(options = listOf("a", "b"), multi = true)
        assertEquals(0, questionButtons(multi))
        assertEquals("Which branch?\n1. a\n2. b\nReply with your choices.", questionBody(multi).en())

        assertEquals(0, questionButtons(question()))
    }
}
