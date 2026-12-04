package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What [toolActivityOf] and [toolActivity] say for every name its rules match, against what they said
 * when the rules were one `when` over the tool name: each exact name and each prefix it knew (constants
 * resolved), near misses of both (a letter more or less, other case, spaces), every tool name the labels
 * know, the names of [ToolLabelGoldenTest] and names nothing matches.
 */
class ToolActivityTableTest {
    /** Every name the `when` matched exactly, taken from its source. */
    private val exactNames = listOf(
        "ask_user", "calendar_create", "calendar_delete", "calendar_read", "calendar_update", "call_tool", "code_outline", "contacts_pick",
        "device_copy", "device_save_file", "fetch_url", "find_files", "find_tools", "git_commit", "git_inspect", "photos_pick", "project_info",
        "project_rule", "remind_me", "reminder_cancel", "reminders_list", "run_command", "search_files", "weather", "web_read", "web_search",
        "wikipedia",
    )

    /** Every prefix the `when` matched, taken from its source. */
    private val prefixes = listOf(
        "agent_", "browser_", "chat_history_", "cloudflare_", "connector_", "device_", "email_", "github_", "linux_", "mcp_", "mcp__", "memory_",
        "netlify_", "render_", "sftp_", "skill_", "ssh_", "supabase_", "vercel_",
    )

    private val others = listOf(
        "", "_", "x", "mcp", "mcp__a", "mcp__a__b", "mcp__notion__search", "browser_ask_user", "device_save_file_x", "device_copy_x",
        "Working with files", "some_new_tool", "task_budget",
    )

    private val corpus: List<String> = (
        exactNames.flatMap { listOf(it, "${it}_x", "${it}x", it.dropLast(1), it.uppercase(), " $it", "$it ") } +
            prefixes.flatMap { listOf(it, "${it}x", "${it}some_tool", it.dropLast(1), "${it.uppercase()}x", "x$it") } +
            ToolLabelTableTest().names + ToolLabelGoldenTest().corpus.map { it.first } + others
        ).distinct().sorted()

    @Test
    fun everyNameReadsAsBefore() {
        val out = corpus.joinToString("") { "[$it] => ${toolActivityOf(it)} => ${toolActivityOf(it).english} => ${toolActivity(it)}\n" }
        assertEquals(javaClass.getResource("/tool-activity-table-golden.txt")!!.readText(), out)
    }
}
