package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every entry of [toolLabelText]'s table, as data (phrase, tense, values with their types, count) and in
 * English, against what the labels said when they were one `when` over the tool name: every name the
 * table knows, each with no arguments, broken arguments, every argument set and every flag on, plus the
 * argument variants of [ToolLabelGoldenTest] and names it doesn't know.
 */
class ToolLabelTableTest {
    /** Every tool name the table words, taken from its source when it was a `when`. */
    internal val names = listOf(
        "agent_cancel", "agent_create", "agent_send", "agent_spawn", "agent_status", "agent_wait", "ask_user", "browser_ask_user", "browser_back",
        "browser_click", "browser_dialog", "browser_fill_form", "browser_login", "browser_logs", "browser_open", "browser_press_key", "browser_read",
        "browser_save", "browser_scroll", "browser_select", "browser_snapshot", "browser_tabs", "browser_type", "browser_upload", "browser_wait",
        "calendar_create", "calendar_delete", "calendar_read", "calendar_update", "call_tool", "chat_history_read", "chat_history_search",
        "cloudflare_deploy_static", "cloudflare_dns", "cloudflare_dns_delete", "cloudflare_dns_set", "cloudflare_pages", "cloudflare_pages_deploy",
        "cloudflare_zones", "code_outline", "connector_call", "connector_create", "contacts_pick", "copy_path", "delete_path", "device_alarm",
        "device_calendar_event", "device_contact_add", "device_copy", "device_dial", "device_directions", "device_email", "device_open_app",
        "device_open_url", "device_save_file", "device_share", "device_sms", "device_timer", "edit_file", "email_list", "email_read", "email_send",
        "fetch_url", "find_files", "find_tools", "git_commit", "git_inspect", "github_comment", "github_create_issue", "github_issues", "github_read",
        "github_repos", "linux_service_list", "linux_service_log", "linux_service_start", "linux_service_stop", "list_files", "make_directory", "mcp_call",
        "mcp_list_tools", "memory_forget", "memory_read", "memory_save", "memory_search", "move_path", "multi_edit", "netlify_deploy", "netlify_deploys",
        "netlify_env", "netlify_env_set", "netlify_sites", "notify_me", "photos_pick", "project_info", "project_rule", "provider_draft", "read_file",
        "remind_me", "reminder_cancel", "reminders_list", "render_deploy", "render_deploys", "render_env", "render_env_set", "render_logs",
        "render_services", "render_suspend", "run_command", "search_files", "send_file", "sftp_download", "sftp_upload", "skill_create", "skill_read_file",
        "skill_use", "ssh_exec", "ssh_hosts", "ssh_job_start", "ssh_job_status", "ssh_job_stop", "supabase_api_keys", "supabase_branches",
        "supabase_function_deploy", "supabase_functions", "supabase_projects", "supabase_query", "supabase_sql", "task_budget", "vercel_deploy",
        "vercel_deployments", "vercel_env", "vercel_env_set", "vercel_projects", "view_image", "weather", "web_read", "web_search", "wikipedia",
        "write_file",
    )

    /** Every argument any entry reads. */
    private val argumentKeys = listOf(
        "path", "pattern", "from", "to", "url", "new_tab", "find", "text", "gone", "seconds", "action", "index", "accept", "format", "ref", "value",
        "key", "direction", "origin", "question", "event", "rule", "command", "topic", "query", "name", "connector", "operation", "title", "number",
        "place", "days", "id", "host", "repo", "message", "reply_to_message_id", "unread_only", "folder", "project", "redeploy_id", "production",
        "site", "zone", "type", "slug", "service", "remote_path", "workspace_path", "tool", "agent_id", "background",
    )

    /** Each argument set to its own name, the lists with two entries. */
    private val everyArgument = argumentKeys.joinToString(", ", "{", ", \"paths\": [\"p/one\", \"two\"], \"edits\": [{}, {}], \"fields\": [{}]}") { "\"$it\": \"v_$it\"" }

    /** Each argument set to `true`, the lists empty. */
    private val everyFlag = argumentKeys.joinToString(", ", "{", ", \"paths\": [], \"edits\": [], \"fields\": []}") { "\"$it\": true" }

    private val variants = listOf(
        "project_rule" to "{\"rule\": \"lint\"}",
        "vercel_deployments" to "{\"id\": \"d1\", \"project\": \"web\"}",
        "vercel_deploy" to "{\"path\": \"dist\", \"redeploy_id\": \"r1\", \"project\": \"web\", \"production\": \"true\"}",
        "netlify_deploy" to "{\"path\": \"dist\", \"site\": \"s\", \"production\": \"false\"}",
        "browser_wait" to "{\"text\": \"Done\", \"gone\": \"Loading\", \"seconds\": 2}",
        "browser_wait" to "{\"gone\": \"Loading\", \"seconds\": 2}",
        "browser_scroll" to "{\"direction\": null}",
        "browser_tabs" to "{\"action\": \"select\"}",
        "browser_open" to "{\"url\": \"https://a.b\", \"new_tab\": \"true\"}",
        "browser_upload" to "{\"paths\": [1, null, \"a/b.txt\"]}",
        "browser_upload" to "{\"paths\": \"a.txt\"}",
        "browser_fill_form" to "{\"fields\": {}}",
        "multi_edit" to "{\"edits\": [{}, {}, {}]}",
        "multi_edit" to "{\"path\": \"a.kt\", \"edits\": \"x\"}",
        "git_inspect" to "{\"action\": \"blame\"}",
        "git_commit" to "{\"message\": \"\"}",
        "email_list" to "{\"unread_only\": \"false\", \"folder\": \"Work\"}",
        "render_suspend" to "{\"action\": \"RESUME\"}",
        "agent_send" to "{\"agent_id\": \"h1  \", \"background\": \"true\"}",
        "agent_spawn" to "{\"type\": \"\"}",
        "list_files" to "[]",
        "list_files" to "{\"path\": 3}",
        "list_files" to "{\"path\": {\"a\": 1}}",
        "call_tool" to "{\"name\": \"mcp__notion__search\", \"arguments\": {}}",
        "call_tool" to "{\"name\": \"call_tool\", \"arguments\": {\"name\": \"weather\"}}",
        "call_tool" to "{\"name\": \"project_rule\", \"arguments\": {\"rule\": \"r\"}}",
        "call_tool" to "not json",
        "" to "{}",
        "x" to "{}",
        "Some_Tool_Name" to "{}",
        "mcp_" to "{}",
        "mcp__" to "{}",
        "mcp__a" to "{}",
        "mcp__a__" to "{}",
        "List_files" to "{}",
        "list_files " to "{}",
    )

    private val corpus: List<Pair<String, String>> =
        names.flatMap { n -> listOf("{}", "not json", everyArgument, everyFlag).map { n to it } } + ToolLabelGoldenTest().corpus + variants

    private fun describe(label: ToolLabelText): String = when (label) {
        is ToolLabelText.Verbatim -> "Verbatim(${label.text})"
        is ToolLabelText.Phrase ->
            "Phrase(${label.phrase}, done=${label.done}, args=${label.args.map { "${it::class.simpleName}:$it" }}, count=${label.count})"
    }

    @Test
    fun everyEntryReadsAsBefore() {
        val out = StringBuilder()
        for ((n, a) in corpus) for (done in listOf(true, false)) {
            val label = toolLabelText(n, a, done)
            val shown = when (a) {
                everyArgument -> "<every argument>"
                everyFlag -> "<every flag>"
                else -> a
            }
            val line = "$n | $shown | $done => ${describe(label)} => ${label.english} => ${toolLabel(n, a, done)}"
            out.append(line.replace("\n", "\\n")).append('\n')
        }
        val golden = javaClass.getResource("/tool-labels-table-golden.txt")!!.readText()
        assertEquals(golden, out.toString())
    }

    @Test
    fun theTableHoldsEveryNameAndNoOther() {
        assertEquals(names.sorted(), labelledToolNames.sorted())
    }

    @Test
    fun everyNameIsWordedAndNoOtherIs() {
        // A name the table knows reads as a phrase or a connector call, never as the fallback: the
        // fallback ("Some new tool") would mean the name had dropped out of the table.
        val fallback = { n: String -> n.replace('_', ' ').replaceFirstChar { it.uppercase() } }
        names.filterNot { it == "connector_call" || it == "mcp_call" }.forEach { n ->
            assertTrue(toolLabelText(n, "{}") is ToolLabelText.Phrase, n)
        }
        assertEquals(ToolLabelText.Verbatim(fallback("some_new_tool")), toolLabelText("some_new_tool", "{}"))
    }
}
