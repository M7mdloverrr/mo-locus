package dev.locus.core.data.mcp

import dev.locus.core.agent.JsonSchemas
import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.Connector
import dev.locus.core.agent.home.ConnectorKeys
import dev.locus.core.agent.home.KeyOrigins
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.mcp.McpOAuth
import dev.locus.core.agent.str
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpError
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** One MCP client per connector, connected on first use and reused. */
@Singleton
class McpClients @Inject constructor(
    private val home: AgentHome,
    private val secrets: SecretResolver,
    private val signIn: McpSignIn,
    /** Local (stdio) servers, run in Linux; the same two tools reach them. */
    val local: LocalMcpServers,
    /** The app's shared OkHttpClient: its connection pool is the one dropped after a network switch. */
    okHttp: okhttp3.OkHttpClient,
    /** Which address each key was saved for; a key goes nowhere else. */
    val origins: KeyOrigins,
    /** The tool definitions the user approved; a changed or new tool waits for approval (docs/design/mcp-connectors.md, "Tool pinning"). */
    val pins: McpToolPinStore,
) {
    // A Ktor client of its own (the MCP transport needs Ktor's SSE plugin), over the app's OkHttpClient:
    // newBuilder() shares its connection pool and dispatcher. A server's event stream may stay quiet for
    // minutes between notifications, hence the read timeout.
    private val http = HttpClient(OkHttp) {
        install(SSE)
        engine { preconfigured = okHttp.newBuilder().readTimeout(5, TimeUnit.MINUTES).build() }
    }
    private val clients = mutableMapOf<String, Client>()
    /** Each connector's last tool list as the server sent it, so approvals don't ask the server again on every call. */
    private val toolLists = ConcurrentHashMap<String, List<McpTool>>()
    /** The OAuth access token each cached client was built with, to notice refreshes. */
    private val tokens = mutableMapOf<String, String>()
    private val lock = Mutex()

    private val _health = MutableStateFlow(RemoteMcpHealth())

    /**
     * What Al-Musaed last saw of each remote server in this run: whether connecting and listing tools
     * worked. Used to pick, when a chat is created, whether to rely on a vendor's server (see
     * [McpPreference]). Local servers report through [LocalMcpServers.health] instead.
     */
    val health: StateFlow<RemoteMcpHealth> = _health

    private fun noteHealth(id: String, failure: Throwable?) {
        if (failure is kotlinx.coroutines.CancellationException) return
        _health.update { h ->
            if (failure == null) h.copy(working = h.working + id, failing = h.failing - id)
            else h.copy(working = h.working - id, failing = h.failing + (id to (failure.message ?: "Couldn't connect.")))
        }
    }

    /**
     * Runs [block] with the connector's client. For OAuth connectors a failure is retried once on a
     * fresh connection with a refreshed token, since a cached connection keeps its old token.
     * A local server is started on demand; [idempotent] calls (listing tools) are retried once on a
     * fresh process if it crashes mid-call.
     */
    suspend fun <T> use(id: String, idempotent: Boolean = false, block: suspend (Client) -> T): T {
        home.connector(id)?.takeIf { it.isLocalMcp }?.let { return local.use(it, idempotent, block) }
        // A server that can't be reached or refuses its credentials counts as failing until it answers again.
        val (connector, client) = runCatching { client(id) }.onFailure { noteHealth(id, it) }.getOrThrow()
        return try {
            block(client)
        } catch (e: Exception) {
            // Only an HTTP 401, and only for calls that just read: retrying after any other error, or a
            // write after any error at all, could run it twice. A write drops the connection so the next
            // call signs in afresh, and the agent decides whether to call again.
            if (!idempotent && connector.auth.type == "oauth" && isAuthFailure(e)) {
                forget(id)
                throw ToolException("“$id” refused the sign-in, so Al-Musaed renewed it. The call may not have run: check before calling it again.")
            }
            if (e is kotlinx.coroutines.CancellationException || connector.auth.type != "oauth" || !isAuthFailure(e)) throw e
            forget(id)
            signIn.forceRefresh(connector.auth.secret, connector.baseUrl) ?: throw ToolException("Sign-in for “$id” expired. Ask the user to sign in again under Library → Connectors.")
            block(client(id).second)
        }
    }

    suspend fun client(id: String): Pair<Connector, Client> = lock.withLock {
        val connector = home.connector(id)?.takeIf { it.kind == "mcp" && it.local == null } ?: throw ToolException("No active MCP connector “$id”.")
        // Refreshes a token that's about to expire; a new token means a new connection.
        val token = if (connector.auth.type == "oauth") oauthToken(connector) else null
        clients[id]?.let { cached ->
            if (token == null || tokens[id] == token) return@withLock connector to cached
            clients.remove(id)?.let { runCatching { it.close() } }
        }
        val client = try {
            connect(connector, token)
        } catch (e: Exception) {
            // An OAuth token the server no longer accepts: refresh once and retry.
            val refreshed = (if (connector.auth.type == "oauth") signIn.forceRefresh(connector.auth.secret, connector.baseUrl) else null)
                ?: throw ToolException("Could not connect to ${connector.host}: ${e.message}")
            runCatching { connect(connector, refreshed) }.getOrElse { throw ToolException("Could not connect to ${connector.host}: ${it.message}") }
                .also { tokens[id] = refreshed }
        }
        clients[id] = client
        if (token != null && id !in tokens) tokens[id] = token
        connector to client
    }

    /**
     * Whether the server refused the request with HTTP 401, as the transport reports it. Never judged from
     * message text: a server (or a tool's own error) can put "401" in any message after doing the work.
     */
    internal fun isAuthFailure(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.any { it is StreamableHttpError && it.code == 401 }

    private suspend fun oauthToken(connector: Connector): String {
        runCatching { signIn.accessToken(connector.auth.secret, connector.baseUrl) }.getOrNull()?.let { return it }
        // A session issued for another server (RFC 8707 resource) is never sent here.
        val resource = runCatching { signIn.sessionResource(connector.auth.secret) }.getOrNull()
        if (resource != null && !McpOAuth.covers(resource, connector.baseUrl)) {
            throw ToolException("“${connector.id}”'s saved sign-in is for $resource, not ${connector.host}, so Al-Musaed didn't send it. Ask the user to sign in again under Library → Connectors.")
        }
        throw ToolException("“${connector.id}” needs the user to sign in. Ask them to tap Sign in under Library → Connectors.")
    }

    private suspend fun connect(connector: Connector, oauthToken: String?): Client {
        val secret = when (connector.auth.type) {
            "none" -> null
            "oauth" -> oauthToken
            // Only to the address the key was saved for.
            else -> ConnectorKeys.resolve(connector, secrets, origins)
        }
        val transport = StreamableHttpClientTransport(http, connector.baseUrl) {
            if (secret != null) {
                ConnectorKeys.header(connector.auth, secret)?.let { (name, value) -> header(name, value) }
                if (connector.auth.type == "query") parameter(connector.auth.name, secret)
            }
        }
        val client = Client(Implementation(name = "locus", version = "0.1.0"))
        client.connect(transport)
        return client
    }

    /**
     * The connector's tools this chat may use, fetched once and kept until [forget] or a [refresh]. Only
     * tools whose definition matches what the user approved are returned ([McpToolPinStore]): a changed
     * or new tool is held back until the user approves it, and then only for chats created after that.
     */
    suspend fun tools(id: String, refresh: Boolean = false): List<McpTool> = pins.filter(id, listed(id, refresh))

    /** Everything the server lists, approved or not. */
    private suspend fun listed(id: String, refresh: Boolean): List<McpTool> {
        if (!refresh) toolLists[id]?.let { return it }
        return runCatching { use(id, idempotent = true) { it.listTools().tools } }
            .also { noteHealth(id, it.exceptionOrNull()) }
            .getOrThrow()
            .also { toolLists[id] = it }
    }

    /** How many of [id]'s listed tools [usable] leaves out: new or changed ones held back, or ones for new chats. */
    fun heldBack(id: String, usable: List<McpTool>): Int = (toolLists[id]?.size ?: 0) - usable.size

    /** Why [tool] of [id] can't be called in this chat (held back by its pin), or null when it can. */
    suspend fun refusal(id: String, tool: String): String? = toolLists[id]?.let { pins.refusal(id, it, tool) }

    /** [id]'s approved tools if Al-Musaed has already fetched its list, without asking the server; null otherwise. */
    fun cachedTools(id: String): List<McpTool>? = toolLists[id]?.let { pins.cachedFilter(id, it) }

    /** Lists [id]'s tools afresh to see whether it works now; the outcome lands in [health]. */
    suspend fun check(id: String): Boolean = runCatching { tools(id, refresh = true) }
        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        .isSuccess

    /**
     * Whether [id] is a vendor's own server from the template catalogue ([McpTemplates.official]),
     * so its tool annotations are trusted.
     */
    fun trusted(id: String): Boolean = home.connector(id)?.let { McpTemplates.official(it) != null } ?: false

    /** [id]'s name as the user sees it in Library ("Home Assistant"), or the id made readable when it's gone. */
    fun displayName(id: String): String = home.connector(id)?.name?.takeIf { it.isNotBlank() } ?: McpNames.humanize(id)

    /** [id]'s always-confirm rules when it's a Home Assistant server ([HomeAssistantSafety]); null otherwise. */
    fun homeAssistantRules(id: String): Connector.HomeAssistantRules? =
        home.connector(id)?.takeIf(HomeAssistantSafety::applies)?.let { it.homeAssistant ?: Connector.HomeAssistantRules() }

    /** Drops a cached connection (or stops a local server), e.g. after the connector or its key changed. */
    suspend fun forget(id: String) {
        toolLists.remove(id)
        // Its settings changed: what we saw of it before no longer says anything.
        _health.update { h -> h.copy(working = h.working - id, failing = h.failing - id, generation = h.generation + 1) }
        lock.withLock {
            tokens.remove(id)
            clients.remove(id)?.let { runCatching { it.close() } }
        }
        local.stop(id, "Stopped: its settings changed")
    }
}

/**
 * Remote MCP servers that answered (listed their tools) and ones whose last attempt failed, with why,
 * since Al-Musaed started. [generation] moves when a connector changes, so screens re-read it.
 */
data class RemoteMcpHealth(
    val working: Set<String> = emptySet(),
    val failing: Map<String, String> = emptyMap(),
    val generation: Int = 0,
)

fun mcpTools(clients: McpClients): List<Tool> = listOf(McpListTools(clients), McpCall(clients))

private class McpListTools(private val clients: McpClients) : Tool {
    override val risk = ToolRisk.READ
    override val spec = ToolSpec(
        "mcp_list_tools",
        "List the tools an MCP connector offers, each with a compact JSON Schema of its arguments. Call before mcp_call. " +
            "Pass `tool` for one tool's full description and schema.",
        ObjectSchema()
            .string("connector", "MCP connector id from <available_connectors>.")
            .string("tool", "One tool's name, for its full description and schema.", required = false)
            .build(),
    )

    override fun describe(args: JsonObject) = args.str("tool")?.let { "Look at ${args.str("connector")} → $it" } ?: "List ${args.str("connector")} tools"

    override suspend fun execute(args: JsonObject): ToolResult {
        val id = args.str("connector").orEmpty()
        val tools = clients.tools(id, refresh = true)
        // Only names and a count: what a held-back tool says is exactly what isn't trusted yet.
        val held = clients.heldBack(id, tools).takeIf { it > 0 }?.let {
            "\n\n$it ${if (it == 1) "tool is" else "tools are"} held back: new or changed since the user approved this server. " +
                "The user can review them in Library → Connectors; an approval applies to new chats."
        }.orEmpty()
        if (tools.isEmpty()) return ToolResult("This server offers no tools you can use." + held)
        val trusted = clients.trusted(id)
        fun kind(t: McpTool) = McpToolRisk.of(t.name, t.annotations, trusted).label?.let { " [$it]" }.orEmpty()
        args.str("tool")?.takeIf { it.isNotBlank() }?.let { name ->
            clients.refusal(id, name)?.let { throw ToolException(it) }
            val t = tools.firstOrNull { it.name == name }
                ?: throw ToolException("“$id” has no tool “$name”. Its tools: ${tools.joinToString { it.name }}.")
            return ToolResult(
                UntrustedContent.wrap("${t.name}${kind(t)} — ${t.description.orEmpty().trim()}\narguments: ${t.schemaJson()}", UntrustedContent.note("from the MCP server “$id”")),
            )
        }
        // Tool descriptions are the server's own words, so they're marked like its results.
        return ToolResult(
            UntrustedContent.wrap(
                tools.joinToString("\n\n") { t -> "${t.name}${kind(t)} — ${McpSchemas.description(t)}\narguments: ${McpSchemas.compact(t)}" },
                UntrustedContent.note("from the MCP server “$id”"),
            ) + held,
        )
    }
}

/** How MCP tools are shown to the model: compact schemas that keep what a valid call needs (see [JsonSchemas]). */
internal object McpSchemas {
    /** Longest tool description shown in a list; mcp_list_tools with `tool` shows all of it. */
    const val DESCRIPTION_CHARS = 600

    fun description(t: McpTool): String {
        // Also offered as a deferred tool's description (McpDiscovery.cached), outside any marked block.
        val text = dev.locus.core.model.HiddenText.strip(t.description.orEmpty()).trim().replace(Regex("\\s+"), " ")
        return if (text.length <= DESCRIPTION_CHARS) text else text.take(DESCRIPTION_CHARS - 1).trimEnd() + "…"
    }

    fun compact(t: McpTool): JsonObject = visible(JsonSchemas.compact(t.schemaJson())) as JsonObject

    /** [e] with hidden characters taken out of every string (argument descriptions, enums, examples). */
    private fun visible(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { visible(it.value) })
        is kotlinx.serialization.json.JsonArray -> kotlinx.serialization.json.JsonArray(e.map(::visible))
        is JsonPrimitive -> if (e.isString) JsonPrimitive(dev.locus.core.model.HiddenText.strip(e.content)) else e
        else -> e
    }
}

/** The tool's input schema as one JSON Schema object, `$defs` included. */
internal fun McpTool.schemaJson(): JsonObject = buildJsonObject {
    put("type", "object")
    inputSchema.properties?.let { put("properties", it) }
    inputSchema.required?.takeIf { it.isNotEmpty() }?.let { r -> putJsonArray("required") { r.forEach { add(JsonPrimitive(it)) } } }
    inputSchema.defs?.let { put("\$defs", it) }
}

private class McpCall(private val clients: McpClients) : Tool {
    override val risk = ToolRisk.NETWORK
    override val defaultPolicy = ToolPolicy.ALLOW
    override val spec = ToolSpec(
        "mcp_call",
        "Call a tool on an MCP connector. Tools the server doesn't mark read-only ask the user first.",
        ObjectSchema()
            .string("connector", "MCP connector id.")
            .string("tool", "Tool name from mcp_list_tools.")
            .obj("arguments", "Tool arguments.")
            .build(),
    )

    /**
     * "Home Assistant · Unlock Front door", "GitHub · Create issue": the server's name and what the call
     * does, in words. The raw connector id, tool name and arguments are in the card's details.
     */
    override fun describe(args: JsonObject): String {
        val id = args.str("connector").orEmpty()
        val tool = args.str("tool").orEmpty()
        val server = clients.displayName(id)
        val what = if (clients.homeAssistantRules(id) != null) HomeAssistantSafety.title(tool, args.arguments()) else McpNames.humanize(tool)
        return "$server · $what"
    }

    override suspend fun isObservation(args: JsonObject): Boolean = risk(args).isObservation && homeReason(args) == null

    override suspend fun mustConfirm(args: JsonObject): String? {
        val id = args.str("connector").orEmpty()
        val base = risk(args).confirmReason(id)
        // A Home Assistant server: physical-security calls always ask, with what's at stake on the card.
        val rules = clients.homeAssistantRules(id) ?: return base
        val tool = args.str("tool").orEmpty()
        HomeAssistantSafety.reason(rules, tool, args.arguments())?.let { return it }
        return base?.let { HomeAssistantSafety.describe(tool, args.arguments()) }
    }

    private fun homeReason(args: JsonObject): String? =
        clients.homeAssistantRules(args.str("connector").orEmpty())?.let { HomeAssistantSafety.reason(it, args.str("tool").orEmpty(), args.arguments()) }

    private fun JsonObject.arguments(): JsonObject = this["arguments"] as? JsonObject ?: JsonObject(emptyMap())

    /**
     * Arguments that don't fit the tool's schema (from the cached list) are sent back to the model with
     * what to fix, before anyone is asked and before the network call. A tool the list doesn't have, or a
     * server that can't be reached, isn't judged here: the call itself says what went wrong.
     */
    override suspend fun precheck(args: JsonObject): String? {
        val id = args.str("connector").orEmpty()
        val name = args.str("tool").orEmpty()
        // A tool whose definition changed (or that's new) since the user approved the server isn't called at all.
        runCatching { clients.tools(id) }
        clients.refusal(id, name)?.let { return "$it It wasn't called." }
        val tool = find(id, name) ?: return null
        val arguments = args["arguments"] ?: JsonObject(emptyMap())
        val problems = JsonSchemas.problems(tool.schemaJson(), arguments)
        if (problems.isEmpty()) return null
        return "The arguments don't fit $name's schema, so it wasn't called:\n" + problems.joinToString("\n") { "- $it" } +
            "\nFix them and call again. Its schema: ${McpSchemas.compact(tool)}"
    }

    /** The tool from the cached list; a tool missing from it may be new, so the list is read once more. Null when unreachable or unknown. */
    private suspend fun find(id: String, name: String): McpTool? =
        runCatching { clients.tools(id) }.getOrNull()?.firstOrNull { it.name == name }
            ?: runCatching { clients.tools(id, refresh = true) }.getOrNull()?.firstOrNull { it.name == name }

    /** From the cached tool list; a server that can't be reached counts as not listing the tool. */
    private suspend fun risk(args: JsonObject): McpToolRisk {
        val id = args.str("connector").orEmpty()
        val name = args.str("tool").orEmpty()
        val tool = find(id, name)
        return McpToolRisk.of(name, tool?.annotations, clients.trusted(id), found = tool != null)
    }

    override suspend fun execute(args: JsonObject): ToolResult {
        val arguments = (args["arguments"] as? JsonObject).orEmpty()
        clients.refusal(args.str("connector").orEmpty(), args.str("tool").orEmpty())?.let { throw ToolException(it) }
        // Only a call that just reads may be retried after a refused sign-in.
        val result = try {
            clients.use(args.str("connector").orEmpty(), idempotent = risk(args).isObservation) { it.callTool(args.str("tool").orEmpty(), arguments.mapValues { v -> v.value }) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // A server's error (a JSON-RPC error message, its stderr) goes to the model too: scrubbed the same way.
            val message = if (e is ToolException) e.message.orEmpty() else "${e::class.simpleName}: ${e.message}"
            throw ToolException(clients.local.scrub(message))
        }
        val text = result.content.joinToString("\n") { block -> (block as? TextContent)?.text ?: "[${block::class.simpleName}]" }
            .ifBlank { result.structuredContent?.toString().orEmpty() }
            // A local server's secrets never reach the model, even if a server returns them.
            .let(clients.local::scrub)
        // What an MCP server returns is written by the service and the people using it (issues, pages,
        // messages), so it's marked like web pages (see UntrustedContent).
        val server = args.str("connector").orEmpty()
        return ToolResult(
            UntrustedContent.wrap(text.take(40_000).ifBlank { "(no content)" }, UntrustedContent.note("from the MCP server “$server”")),
            isError = result.isError == true,
        )
    }

    private fun JsonObject?.orEmpty() = this ?: JsonObject(emptyMap())
}
