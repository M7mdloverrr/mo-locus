package dev.locus.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The tool name of Activity entries that record a task's budget: a pause and its answer, or what the task used. */
const val TASK_BUDGET_ENTRY = "task_budget"

/** Human wording for a tool call: past tense once it has run, otherwise what it would do. */
fun toolLabel(name: String, argumentsJson: String, done: Boolean = true): String = toolLabelText(name, argumentsJson, done).english

/**
 * [toolLabel] as data: the phrase and the values in it, so the app can word it in the user's language
 * while the model, exports and logs keep the English ([ToolLabelText.english]).
 */
fun toolLabelText(name: String, argumentsJson: String, done: Boolean = true): ToolLabelText {
    // A tool run through call_tool reads as that tool's own call (docs/design/tool-discovery.md).
    val inner = DiscoveryTools.unwrap(name, argumentsJson).takeIf { (innerName, _) -> innerName != name }
    return when {
        inner != null -> toolLabelText(inner.first, inner.second, done)
        else -> DiscoveryTools.parseMcpName(name)?.let { (connector, tool) -> ToolLabelText.Verbatim("$connector · $tool") }
            ?: toolLabels[name]?.invoke(ToolCall(argumentsJson, done))
            ?: ToolLabelText.Verbatim(name.replace('_', ' ').replaceFirstChar { it.uppercase() })
    }
}

/** A tool call's arguments as its label reads them: [opt] when set, [arg] with "…" for a missing one. */
private class ToolCall(val argumentsJson: String, val done: Boolean) {
    private val args = runCatching { Json.parseToJsonElement(argumentsJson) as JsonObject }.getOrNull()
    val background get() = opt("background") == "true"
    val production get() = opt("production") == "true"
    fun opt(key: String) = (args?.get(key) as? JsonPrimitive)?.contentOrNull
    fun arg(key: String) = opt(key) ?: "…"
    fun list(key: String) = args?.get(key) as? JsonArray
    fun say(phrase: ToolPhrase, vararg values: Any) = ToolLabelText.Phrase(phrase, done, values.toList())
    fun count(phrase: ToolPhrase, n: Int, vararg values: Any) = ToolLabelText.Phrase(phrase, done, values.toList(), count = n)
}

private fun site(url: String) = url.removePrefix("https://").removePrefix("http://")

private fun firstLine(text: String, max: Int) = "${text.lineSequence().firstOrNull()?.take(max)}"

/** How much of a free-text value (a command, a message, a question) a label quotes. */
private const val QUOTE_SHORT = 40
private const val QUOTE_MEDIUM = 50
private const val QUOTE_LONG = 60
private const val QUOTE_QUESTION = 80

/**
 * Each tool's label, by tool name, built once. A name not here reads as itself ("Some new tool"), and a
 * connector's own tool as "connector · tool" ([toolLabelText]).
 */
private val toolLabels: Map<String, ToolCall.() -> ToolLabelText> = buildMap {
    fun on(vararg names: String, label: ToolCall.() -> ToolLabelText) = names.forEach { check(put(it, label) == null) { "$it labelled twice" } }

    // Files and code.
    on("list_files") { opt("path")?.let { say(ToolPhrase.LIST, it) } ?: say(ToolPhrase.LIST_WORKSPACE) }
    on("read_file") { say(ToolPhrase.READ, arg("path")) }
    on(ViewImages.TOOL) {
        val all = ViewImages.paths(argumentsJson)
        when {
            all.size == 1 -> say(ToolPhrase.LOOK_AT, all[0])
            all.isEmpty() -> say(ToolPhrase.LOOK_AT_AN_IMAGE)
            else -> count(ToolPhrase.LOOK_AT_IMAGES, all.size, all.size)
        }
    }
    on("search_files") { say(ToolPhrase.SEARCH_FOR, arg("pattern")) }
    on("find_files") { opt("path")?.let { say(ToolPhrase.FIND_IN, arg("pattern"), it) } ?: say(ToolPhrase.FIND, arg("pattern")) }
    on("code_outline") { opt("path")?.let { say(ToolPhrase.OUTLINE, it) } ?: say(ToolPhrase.OUTLINE_WORKSPACE) }
    on("project_info") { opt("path")?.let { say(ToolPhrase.LOOK_AT_PROJECT, it) } ?: say(ToolPhrase.LOOK_AT_PROJECT_WORKSPACE) }
    on("write_file") { say(ToolPhrase.WRITE, arg("path")) }
    on("edit_file") { say(ToolPhrase.EDIT, arg("path")) }
    on("multi_edit") { list("edits")?.size?.let { count(ToolPhrase.EDIT_CHANGES, it, arg("path"), it) } ?: say(ToolPhrase.EDIT, arg("path")) }
    on("move_path") { say(ToolPhrase.MOVE, arg("from"), arg("to")) }
    on("copy_path") { say(ToolPhrase.COPY, arg("from"), arg("to")) }
    on("delete_path") { say(ToolPhrase.DELETE, arg("path")) }
    on("send_file") { say(ToolPhrase.SEND_FILE, arg("path").substringAfterLast('/')) }
    on("make_directory") { say(ToolPhrase.MAKE_FOLDER, arg("path")) }

    // The browser.
    on("browser_open") { say(if (opt("new_tab") == "true") ToolPhrase.OPEN_NEW_TAB else ToolPhrase.OPEN, site(arg("url"))) }
    on("browser_snapshot") { opt("find")?.let { say(ToolPhrase.LOOK_FOR_ON_PAGE, it) } ?: say(ToolPhrase.LOOK_AT_PAGE) }
    on("browser_fill_form") { list("fields")?.size?.let { count(ToolPhrase.FILL_FIELDS, it, it) } ?: say(ToolPhrase.FILL_FORM) }
    on("browser_wait") {
        opt("text")?.let { say(ToolPhrase.WAIT_FOR, it) }
            ?: opt("gone")?.let { say(ToolPhrase.WAIT_FOR_GONE, it) }
            ?: opt("seconds")?.let { say(ToolPhrase.WAIT_SECONDS, it) }
            ?: say(ToolPhrase.WAIT_MOMENT)
    }
    on("browser_tabs") {
        when (opt("action")) {
            "select" -> say(ToolPhrase.SWITCH_TAB, arg("index"))
            "close" -> say(ToolPhrase.CLOSE_TAB)
            else -> say(ToolPhrase.CHECK_TABS)
        }
    }
    on("browser_dialog") { say(if (opt("accept") == "true") ToolPhrase.DIALOG_ACCEPT else ToolPhrase.DIALOG_CANCEL) }
    on("browser_upload") {
        val names = list("paths")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.substringAfterLast('/') }
        names?.takeIf { it.isNotEmpty() }?.let { say(ToolPhrase.UPLOAD, it.joinToString()) } ?: say(ToolPhrase.UPLOAD_FILES)
    }
    on("browser_save") {
        say(
            when (opt("format")) {
                "png" -> ToolPhrase.SAVE_PAGE_SCREENSHOT
                "mhtml" -> ToolPhrase.SAVE_PAGE_ARCHIVE
                "markdown" -> ToolPhrase.SAVE_PAGE_MARKDOWN
                else -> ToolPhrase.SAVE_PAGE_FILE
            },
        )
    }
    on("browser_logs") { say(ToolPhrase.CHECK_PAGE_LOGS) }
    on("browser_read") { say(ToolPhrase.READ_PAGE) }
    on("browser_click") { say(ToolPhrase.CLICK, arg("ref")) }
    on("browser_type") { say(ToolPhrase.TYPE, arg("text").take(QUOTE_SHORT)) }
    on("browser_select") { say(ToolPhrase.CHOOSE, arg("value")) }
    on("browser_press_key") { say(ToolPhrase.PRESS, arg("key")) }
    on("browser_scroll") {
        when (val direction = opt("direction")) {
            null, "down" -> say(ToolPhrase.SCROLL_DOWN)
            "up" -> say(ToolPhrase.SCROLL_UP)
            "left" -> say(ToolPhrase.SCROLL_LEFT)
            "right" -> say(ToolPhrase.SCROLL_RIGHT)
            else -> say(ToolPhrase.SCROLL, direction)
        }
    }
    on("browser_back") { say(ToolPhrase.GO_BACK) }
    on("browser_ask_user") { say(ToolPhrase.BROWSER_TAKEOVER) }
    on("browser_login") {
        SiteOrigin.of(opt("origin"))?.let(SiteOrigin::host)?.let { say(ToolPhrase.FILL_LOGIN, it) } ?: say(ToolPhrase.FILL_LOGIN_THIS_SITE)
    }
    on("ask_user") { say(ToolPhrase.ASK_USER, arg("question").take(QUOTE_QUESTION)) }
    // Not a tool: Locus's own Activity entry for a task's budget (see TASK_BUDGET_ENTRY).
    on(TASK_BUDGET_ENTRY) { say(if (opt("event") == "paused") ToolPhrase.TASK_BUDGET_PAUSED else ToolPhrase.TASK_BUDGET) }
    // Not a tool either: a project rule's run (docs/design/rules.md, ProjectRules.ENTRY).
    on(ProjectRules.ENTRY) { say(ToolPhrase.PROJECT_RULE, arg("rule")) }
    on("run_command") { say(ToolPhrase.RUN_COMMAND, firstLine(arg("command"), QUOTE_LONG)) }

    // Memory, skills, connectors and providers.
    on("memory_save") { say(ToolPhrase.REMEMBER, arg("topic")) }
    on("memory_read") { say(ToolPhrase.RECALL, arg("topic")) }
    on("memory_search") { say(ToolPhrase.SEARCH_MEMORY, arg("query")) }
    on("memory_forget") { say(ToolPhrase.FORGET, arg("topic")) }
    on("skill_use") { say(ToolPhrase.USE_SKILL, arg("name")) }
    on("skill_read_file") { say(ToolPhrase.READ_SKILL_FILE, arg("path"), arg("name")) }
    on("skill_create") { say(ToolPhrase.DRAFT_SKILL, arg("name")) }
    on("connector_call") { ToolLabelText.Verbatim("${arg("connector")} · ${arg("operation")}") }
    on("connector_create") { say(ToolPhrase.DRAFT_CONNECTOR) }
    on(ProviderDrafts.TOOL) { opt("name")?.let { say(ToolPhrase.DRAFT_PROVIDER, it) } ?: say(ToolPhrase.DRAFT_PROVIDER_UNNAMED) }

    // The phone's own apps.
    on("device_calendar_event") { say(ToolPhrase.DRAFT_EVENT, arg("title")) }
    on("device_alarm", "device_timer") { say(ToolPhrase.OPEN_CLOCK) }
    on("device_email") { say(ToolPhrase.DRAFT_EMAIL, arg("to")) }
    on("device_sms") { say(ToolPhrase.DRAFT_SMS, arg("to")) }
    on("device_dial") { say(ToolPhrase.OPEN_DIALER, arg("number")) }
    on("device_directions") { say(ToolPhrase.OPEN_MAP, arg("place")) }
    on("device_open_url") { say(ToolPhrase.OPEN, arg("url")) }
    on("device_open_app") { say(ToolPhrase.OPEN, arg("name")) }
    on("device_share") { say(ToolPhrase.OPEN_SHARE_SHEET) }
    on(DeviceIntegrations.CALENDAR_READ) { opt("days")?.let { say(ToolPhrase.READ_CALENDAR_DAYS, it) } ?: say(ToolPhrase.READ_CALENDAR) }
    on(DeviceIntegrations.CONTACTS_PICK) { say(ToolPhrase.PICK_CONTACT) }
    on(DeviceIntegrations.PHOTOS_PICK) { say(ToolPhrase.PICK_PHOTOS) }
    on(DeviceIntegrations.CALENDAR_CREATE) { say(ToolPhrase.ADD_TO_CALENDAR, arg("title")) }
    on(DeviceIntegrations.CALENDAR_UPDATE) { say(ToolPhrase.CHANGE_EVENT) }
    on(DeviceIntegrations.CALENDAR_DELETE) { say(ToolPhrase.DELETE_EVENT) }
    on(DeviceIntegrations.REMIND_ME) { say(ToolPhrase.SET_REMINDER, arg("text").take(QUOTE_LONG)) }
    on(DeviceIntegrations.REMINDERS_LIST) { say(ToolPhrase.CHECK_REMINDERS) }
    on(DeviceIntegrations.REMINDER_CANCEL) { say(ToolPhrase.CANCEL_REMINDER) }
    on(DeviceIntegrations.CONTACT_ADD) { say(ToolPhrase.NEW_CONTACT, arg("name")) }
    on(DeviceIntegrations.SAVE_FILE) { say(ToolPhrase.OFFER_SAVE, arg("path")) }
    on(DeviceIntegrations.COPY) { say(ToolPhrase.COPY_TO_CLIPBOARD) }

    // The Linux workspace and git.
    on("linux_service_start") { say(ToolPhrase.START_SERVICE, arg("name"), arg("command").take(QUOTE_MEDIUM)) }
    on("linux_service_stop") { say(ToolPhrase.STOP_SERVICE, arg("name")) }
    on("linux_service_list") { say(ToolPhrase.CHECK_SERVICES) }
    on("linux_service_log") { say(ToolPhrase.READ_SERVICE_LOG, arg("name")) }
    on("git_inspect") {
        when (opt("action")) {
            "diff" -> opt("path")?.let { say(ToolPhrase.GIT_CHANGES_TO, it) } ?: say(ToolPhrase.GIT_CHANGES)
            "log" -> say(ToolPhrase.GIT_LOG)
            "show" -> say(ToolPhrase.GIT_SHOW, opt("ref") ?: "HEAD")
            "branches" -> say(ToolPhrase.GIT_BRANCHES)
            "blame" -> say(ToolPhrase.GIT_BLAME, arg("path"))
            else -> say(ToolPhrase.GIT_STATUS)
        }
    }
    on("git_commit") { say(ToolPhrase.COMMIT, opt("message")?.lineSequence()?.firstOrNull()?.take(QUOTE_LONG) ?: "…") }

    // The web.
    on("web_search") { say(ToolPhrase.WEB_SEARCH, arg("query")) }
    on("web_read") { say(ToolPhrase.READ, site(arg("url"))) }
    on("weather") { say(ToolPhrase.WEATHER, arg("place")) }
    on("wikipedia") { say(ToolPhrase.WIKIPEDIA, arg("query")) }
    on("fetch_url") { say(ToolPhrase.FETCH, site(arg("url"))) }

    // Remote machines.
    on("ssh_exec") { say(ToolPhrase.SSH_RUN, firstLine(arg("command"), QUOTE_MEDIUM), arg("host")) }
    on("ssh_job_start") { say(ToolPhrase.SSH_JOB_START, firstLine(arg("command"), QUOTE_SHORT), arg("host")) }
    on("ssh_job_status") { opt("id")?.let { say(ToolPhrase.SSH_JOB_STATUS, it, arg("host")) } ?: say(ToolPhrase.SSH_JOBS_STATUS, arg("host")) }
    on("ssh_job_stop") { say(ToolPhrase.SSH_JOB_STOP, arg("id"), arg("host")) }
    on("ssh_hosts") { say(ToolPhrase.SSH_HOSTS) }
    on("sftp_download") { say(ToolPhrase.SFTP_DOWNLOAD, arg("remote_path"), arg("host")) }
    on("sftp_upload") { say(ToolPhrase.SFTP_UPLOAD, arg("workspace_path"), arg("host")) }

    // GitHub and email.
    on("github_repos") { say(ToolPhrase.GITHUB_REPOS) }
    on("github_issues") { opt("number")?.let { say(ToolPhrase.GITHUB_ISSUE, it, arg("repo")) } ?: say(ToolPhrase.GITHUB_ISSUES, arg("repo")) }
    on("github_read") { say(ToolPhrase.READ, "${arg("repo")}/${opt("path").orEmpty()}") }
    on("github_create_issue") { say(ToolPhrase.GITHUB_CREATE_ISSUE, arg("title"), arg("repo")) }
    on("github_comment") { say(ToolPhrase.GITHUB_COMMENT, arg("repo"), arg("number")) }
    on("email_send") { say(if (opt("reply_to_message_id") != null) ToolPhrase.EMAIL_REPLY else ToolPhrase.EMAIL_SEND, arg("to")) }
    on("email_list") {
        val unread = opt("unread_only") == "true"
        opt("folder")?.let { say(if (unread) ToolPhrase.EMAIL_CHECK_UNREAD else ToolPhrase.EMAIL_CHECK, it) }
            ?: say(if (unread) ToolPhrase.EMAIL_CHECK_UNREAD_INBOX else ToolPhrase.EMAIL_CHECK_INBOX)
    }
    on("email_read") { say(ToolPhrase.EMAIL_READ) }

    // Hosting: Vercel, Netlify, Cloudflare, Supabase, Render.
    on("vercel_projects") { say(ToolPhrase.VERCEL_PROJECTS) }
    on("vercel_deployments") {
        opt("id")?.let { say(ToolPhrase.VERCEL_DEPLOYMENT, it) }
            ?: opt("project")?.let { say(ToolPhrase.VERCEL_DEPLOYMENTS_OF, it) }
            ?: say(ToolPhrase.VERCEL_DEPLOYMENTS)
    }
    on("vercel_deploy") {
        say(
            if (production) ToolPhrase.VERCEL_DEPLOY_PRODUCTION else ToolPhrase.VERCEL_DEPLOY,
            opt("path") ?: opt("redeploy_id") ?: "…",
            arg("project"),
        )
    }
    on("vercel_env") { say(ToolPhrase.ENV_VARIABLES, arg("project")) }
    on("vercel_env_set") { say(ToolPhrase.VERCEL_ENV_SET, arg("key"), arg("project")) }
    on("netlify_sites") { say(ToolPhrase.NETLIFY_SITES) }
    on("netlify_deploys") { opt("id")?.let { say(ToolPhrase.NETLIFY_DEPLOY_CHECK, it) } ?: say(ToolPhrase.DEPLOYS_OF, arg("site")) }
    on("netlify_deploy") { say(if (production) ToolPhrase.NETLIFY_DEPLOY_PRODUCTION else ToolPhrase.NETLIFY_DEPLOY, arg("path"), arg("site")) }
    on("netlify_env") { say(ToolPhrase.ENV_VARIABLES, arg("site")) }
    on("netlify_env_set") { say(ToolPhrase.NETLIFY_ENV_SET, arg("key"), arg("site")) }
    on("cloudflare_zones") { say(ToolPhrase.CLOUDFLARE_ZONES) }
    on("cloudflare_dns") { say(ToolPhrase.DNS_RECORDS, arg("zone")) }
    on("cloudflare_dns_set") { say(ToolPhrase.DNS_SET, arg("type"), arg("name"), arg("zone")) }
    on("cloudflare_dns_delete") { say(ToolPhrase.DNS_DELETE, arg("zone")) }
    on("cloudflare_pages") { opt("project")?.let { say(ToolPhrase.PAGES_PROJECT, it) } ?: say(ToolPhrase.PAGES_PROJECTS) }
    on("cloudflare_pages_deploy") { say(ToolPhrase.PAGES_DEPLOY, arg("project")) }
    on("cloudflare_deploy_static") { say(ToolPhrase.CLOUDFLARE_PUBLISH, arg("path"), arg("name")) }
    on("supabase_projects") { say(ToolPhrase.SUPABASE_PROJECTS) }
    on("supabase_query") { say(ToolPhrase.SUPABASE_QUERY, arg("project")) }
    on("supabase_sql") { say(ToolPhrase.SUPABASE_SQL, arg("project")) }
    on("supabase_functions") { say(ToolPhrase.SUPABASE_FUNCTIONS, arg("project")) }
    on("supabase_function_deploy") { say(ToolPhrase.SUPABASE_FUNCTION_DEPLOY, arg("slug"), arg("project")) }
    on("supabase_api_keys") { say(ToolPhrase.SUPABASE_API_KEYS, arg("project")) }
    on("supabase_branches") { say(ToolPhrase.SUPABASE_BRANCHES, arg("project")) }
    on("render_services") { say(ToolPhrase.RENDER_SERVICES) }
    on("render_deploys") { opt("id")?.let { say(ToolPhrase.RENDER_DEPLOY_CHECK, it) } ?: say(ToolPhrase.DEPLOYS_OF, arg("service")) }
    on("render_deploy") { say(ToolPhrase.RENDER_DEPLOY, arg("service")) }
    on("render_logs") {
        opt("type")?.let { say(ToolPhrase.RENDER_LOGS_TYPE, it, arg("service")) } ?: say(ToolPhrase.RENDER_LOGS, arg("service"))
    }
    on("render_env") { say(ToolPhrase.ENV_VARIABLES, arg("service")) }
    on("render_env_set") { say(ToolPhrase.RENDER_ENV_SET, arg("key"), arg("service")) }
    on("render_suspend") {
        say(if (opt("action")?.lowercase() == "resume") ToolPhrase.RENDER_RESUME else ToolPhrase.RENDER_SUSPEND, arg("service"))
    }

    // Notifications and past chats.
    on("notify_me") { say(ToolPhrase.NOTIFY, opt("title") ?: arg("message").take(QUOTE_SHORT)) }
    on("chat_history_search") { opt("query")?.let { say(ToolPhrase.SEARCH_CHATS, it) } ?: say(ToolPhrase.RECENT_CHATS) }
    on("chat_history_read") { say(ToolPhrase.READ_CHAT) }

    // Tool discovery and connectors' tools (docs/design/tool-discovery.md).
    on(DiscoveryTools.FIND_TOOLS) { say(ToolPhrase.FIND_TOOLS, arg("query")) }
    on(DiscoveryTools.CALL_TOOL) { say(ToolPhrase.RUN_TOOL, arg("name")) }
    on("mcp_list_tools") { say(ToolPhrase.LIST_CONNECTOR_TOOLS, arg("connector")) }
    on("mcp_call") { ToolLabelText.Verbatim("${arg("connector")} · ${arg("tool")}") }

    // Helpers.
    on("agent_spawn") {
        opt("type")?.let { say(if (background) ToolPhrase.ASK_HELPER_BACKGROUND else ToolPhrase.ASK_HELPER, it) }
            ?: say(if (background) ToolPhrase.ASK_A_HELPER_BACKGROUND else ToolPhrase.ASK_A_HELPER)
    }
    on("agent_send") {
        opt("agent_id").orEmpty().trimEnd().takeIf { it.isNotEmpty() }
            ?.let { say(if (background) ToolPhrase.CONTINUE_HELPER_BACKGROUND else ToolPhrase.CONTINUE_HELPER, it) }
            ?: say(if (background) ToolPhrase.CONTINUE_A_HELPER_BACKGROUND else ToolPhrase.CONTINUE_A_HELPER)
    }
    on("agent_wait") { say(ToolPhrase.WAIT_HELPERS) }
    on("agent_status") { say(ToolPhrase.CHECK_HELPER) }
    on("agent_cancel") { say(ToolPhrase.STOP_HELPER) }
    on("agent_create") { say(ToolPhrase.DRAFT_HELPER, arg("name")) }
}

/** The tool names [toolLabelText] words with a phrase of its own, for tests that check every one. */
internal val labelledToolNames: Set<String> get() = toolLabels.keys

/** What the agent is doing while a tool runs, without its arguments: "Searching the web". */
fun toolActivity(name: String): String = toolActivityOf(name).english

/** [toolActivity] as data, for the app to word in the user's language. */
fun toolActivityOf(name: String): ToolActivity =
    activityByName[name] ?: activityByPrefix.firstOrNull { (prefix, _) -> name.startsWith(prefix) }?.second ?: ToolActivity.FILES

/** What a tool does while it runs, by its exact name, built once; an exact name wins over [activityByPrefix]. */
private val activityByName: Map<String, ToolActivity> = buildMap {
    fun on(activity: ToolActivity, vararg names: String) = names.forEach { check(put(it, activity) == null) { "$it has two activities" } }

    on(ToolActivity.FINDING_TOOL, DiscoveryTools.FIND_TOOLS)
    on(ToolActivity.USING_TOOL, DiscoveryTools.CALL_TOOL)
    on(ToolActivity.SEARCHING_WEB, "web_search")
    on(ToolActivity.READING_PAGE, "web_read", "fetch_url")
    on(ToolActivity.CHECKING_WEATHER, "weather")
    on(ToolActivity.WIKIPEDIA, "wikipedia")
    on(ToolActivity.RUNNING_COMMAND, "run_command", ProjectRules.ENTRY)
    on(ToolActivity.CHECKING_CHANGES, "git_inspect")
    on(ToolActivity.COMMITTING, "git_commit")
    on(ToolActivity.SEARCHING_FILES, "search_files", "find_files")
    on(ToolActivity.READING_CODE, "code_outline", "project_info")
    on(ToolActivity.CHECKING_CALENDAR, DeviceIntegrations.CALENDAR_READ)
    on(ToolActivity.PICKING_CONTACT, DeviceIntegrations.CONTACTS_PICK)
    on(ToolActivity.PICKING_PHOTOS, DeviceIntegrations.PHOTOS_PICK)
    on(ToolActivity.UPDATING_CALENDAR, *DeviceIntegrations.CALENDAR_WRITES.toTypedArray())
    on(ToolActivity.REMINDERS, DeviceIntegrations.REMIND_ME, DeviceIntegrations.REMINDERS_LIST, DeviceIntegrations.REMINDER_CANCEL)
    on(ToolActivity.PICKING_SAVE_PLACE, DeviceIntegrations.SAVE_FILE)
    on(ToolActivity.COPYING, DeviceIntegrations.COPY)
    on(ToolActivity.WAITING_FOR_ANSWER, "ask_user")
}

/**
 * What a family of tools does while it runs, by name prefix, built once. A prefix inside another
 * ("mcp_", "mcp__") must mean the same, so their order never matters; every activity but the fallback
 * ([ToolActivity.FILES]) is reached by a name or a prefix.
 */
private val activityByPrefix: List<Pair<String, ToolActivity>> = listOf(
    DiscoveryTools.MCP_PREFIX to ToolActivity.CALLING_CONNECTOR,
    "browser_" to ToolActivity.BROWSING,
    "linux_" to ToolActivity.RUNNING_COMMAND,
    "ssh_" to ToolActivity.REMOTE_MACHINE,
    "sftp_" to ToolActivity.REMOTE_MACHINE,
    "memory_" to ToolActivity.CHECKING_MEMORY,
    "chat_history_" to ToolActivity.CHECKING_MEMORY,
    "skill_" to ToolActivity.USING_SKILL,
    "device_" to ToolActivity.OPENING_APP,
    "github_" to ToolActivity.GITHUB,
    "email_" to ToolActivity.EMAIL,
    "vercel_" to ToolActivity.VERCEL,
    "netlify_" to ToolActivity.NETLIFY,
    "cloudflare_" to ToolActivity.CLOUDFLARE,
    "supabase_" to ToolActivity.SUPABASE,
    "render_" to ToolActivity.RENDER,
    "connector_" to ToolActivity.CALLING_CONNECTOR,
    "mcp_" to ToolActivity.CALLING_CONNECTOR,
    "agent_" to ToolActivity.HELPERS,
).also { rules ->
    rules.forEach { (prefix, activity) ->
        val clash = rules.firstOrNull { (other, otherActivity) -> other != prefix && other.startsWith(prefix) && otherActivity != activity }
        check(clash == null) { "$prefix and ${clash?.first} overlap with different activities" }
    }
    check(rules.distinctBy { it.first }.size == rules.size) { "A prefix is listed twice" }
    val missing = ToolActivity.entries - ToolActivity.FILES - activityByName.values.toSet() - rules.map { it.second }.toSet()
    check(missing.isEmpty()) { "No tool does $missing" }
}
