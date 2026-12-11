package dev.locus.core.ondevice

import dev.locus.core.llm.ChatRequest
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolSpec

/**
 * The text side of what LiteRT-LM gets for a request, shared by [OnDeviceChatModel] and the "What was
 * sent" viewer: the declared tools and each turn as the model sees it. Photos are named in the text;
 * the model also gets their pixels with the newest user message.
 */
object OnDeviceText {
    /**
     * Small on-device models handle a short tool list far better, and every declared tool costs
     * prefill time on each step. Local models don't use prompt caching, so trimming is free.
     */
    private val ON_DEVICE_TOOLS = setOf(
        "list_files", "read_file", "write_file", "edit_file", "search_files",
        "run_command", "fetch_url", "browser_open", "browser_read",
        "memory_save", "memory_read", "memory_search", "device_calendar_event", "device_alarm",
        "git_commit", "git_inspect",
        "weather", "wikipedia", "web_search", "chat_history_search", "chat_history_read",
        // A chat with tool discovery reaches the tools above that it doesn't load (the phone's apps,
        // weather, Wikipedia) through these two (docs/design/tool-discovery.md).
        dev.locus.core.model.DiscoveryTools.FIND_TOOLS, dev.locus.core.model.DiscoveryTools.CALL_TOOL,
    )

    /**
     * Added to the system prompt of every on-device request (so chats started before it get it too): short
     * replies, and the working way to publish a site. The shell has no GitHub login, so `git push` can't
     * work there; the GitHub and Vercel tools use the token the user saved in Settings → Integrations.
     */
    internal const val STYLE_NOTE = "\n\nStyle: be brief. Do the work with tools and don't narrate each step. Give the result and the key facts " +
        "(a link, a file name, an error) in a few short lines. Explain steps only when the user asks or something fails. " +
        "Reply in the user's language. When asked to create an image, call generate_image and return the saved file with send_file. " +
        "If the free service is unavailable, say so instead of claiming an image was made.\n" +
        "Putting a web project online (only when the user asks): call publish_site. It needs no names: the repository name comes from the page title " +
        "and the owner from the saved GitHub token, and it pushes to a private repository and deploys a Vercel preview. Pass path only if the site is in a " +
        "subfolder. Don't ask the user for a username, repository name or folder first. If a tool says a GitHub or Vercel token is missing, say in one " +
        "short line, in the user's language, that it must be added in Settings → Integrations, then stop. " +
        "NEVER run git push, git remote or git clone to GitHub in the shell: it has no login and the command is refused. " +
        "NEVER ask for a token or password in the chat. git in the shell already has a name, email and main as the first branch."

    /**
     * The direct publishing and image tools. A chat with tool discovery can leave them out of its declared list,
     * and a small model doesn't reliably search for them, so they are declared here even when the chat deferred them.
     * They run by their own name either way.
     */
    private val DIRECT_TOOLS = setOf(
        "publish_site", "github_push_folder", "github_repos", "vercel_deploy", "vercel_deployments", "vercel_projects",
        "generate_image", "send_file",
    )

    fun tools(request: ChatRequest): List<ToolSpec> =
        request.tools.filter { it.name in ON_DEVICE_TOOLS } +
            (request.tools + request.deferredTools).filter { it.name in DIRECT_TOOLS }.distinctBy { it.name }

    /**
     * The tools [model] really declared for [request], for "What was sent": none for a GGUF model whose
     * template takes no tools (chat only), the focused list otherwise.
     */
    fun declaredTools(model: dev.locus.core.llm.ChatModel, request: ChatRequest): List<ToolSpec> =
        if (model is dev.locus.core.ondevice.gguf.GgufChatModel && !model.sendsTools()) emptyList() else tools(request)

    /** Each message as (role, text): `user`, `model` (its text, then its tool calls) or `tool`. */
    fun turns(request: ChatRequest): List<Pair<String, String>> {
        val lastUser = request.messages.indexOfLast { it.role == Role.USER }
        return request.messages.mapIndexed { i, message ->
            when (message.role) {
                Role.USER -> {
                    val (images, others) = splitImages(message, withImages = i == lastUser)
                    "user" to userNote(message, images, others)
                }
                Role.ASSISTANT -> "model" to (listOf(message.text) + message.toolCalls.map { "[tool call] ${it.name} ${it.argumentsJson}" })
                    .filter { it.isNotEmpty() }.joinToString("\n")
                Role.TOOL -> "tool" to message.toolResults.joinToString("\n") { "${it.toolName}: ${toolText(it)}" }
            }
        }
    }

    /**
     * A tool result as on-device models read it: text only. A result with images (view_image, from another
     * model of the chat) says they weren't shown; without images it reads as it always did.
     */
    fun toolText(r: Part.ToolResult): String {
        val text = if (r.isError) "Error: ${r.content}" else r.content
        return dev.locus.core.llm.toolImagesNotShown(r.images)?.let { "$text\n$it" } ?: text
    }

    /** The photos sent as pixels (only with the newest user message, and only if still on disk), and the rest. */
    internal fun splitImages(message: Message, withImages: Boolean): Pair<List<Part.Attachment>, List<Part.Attachment>> =
        message.attachments.partition { withImages && it.mimeType.startsWith("image/") && java.io.File(it.path).isFile }

    internal fun userNote(message: Message, images: List<Part.Attachment>, others: List<Part.Attachment>): String =
        (others.map { "[Attached file: ${it.workspacePath} (${it.mimeType}). It is in the workspace.]" } +
            images.map { "[Photo ${it.workspacePath} is shown above.]" } + message.text).joinToString("\n")
}
