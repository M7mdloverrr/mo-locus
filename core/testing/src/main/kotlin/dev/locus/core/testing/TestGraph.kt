package dev.locus.core.testing

import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.browser.AgentBrowser
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.agent.HelperModel
import dev.locus.core.data.agent.ReviewerModel
import dev.locus.core.data.agent.SentRequests
import dev.locus.core.data.agent.SideQuestions
import dev.locus.core.data.agent.SubagentRunner
import dev.locus.core.data.agent.UserQuestions
import dev.locus.core.data.auth.ChatGptSignIn
import dev.locus.core.data.auth.ProviderAccess
import dev.locus.core.data.integrations.TelegramSetup
import dev.locus.core.data.mcp.LocalMcpServers
import dev.locus.core.data.mcp.McpClients
import dev.locus.core.data.mcp.McpPreference
import dev.locus.core.data.network.ProviderHttpClients
import dev.locus.core.data.mcp.StdioLauncher
import dev.locus.core.data.mcp.McpSignIn
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.LibraryRepository
import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.data.repository.UsageLog
import dev.locus.core.data.repository.WorkspaceRepository
import dev.locus.core.data.script.SandboxScriptEngine
import dev.locus.core.data.ssh.SshService
import dev.locus.core.data.tasks.DailySlot
import dev.locus.core.data.tasks.DailySlots
import dev.locus.core.data.tasks.TaskRepository
import dev.locus.core.datastore.SecretStore
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.model.AppSettings
import dev.locus.core.ondevice.OnDeviceEngines
import dev.locus.core.ondevice.OnDeviceModels
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.nio.file.Files

/**
 * The app's data layer wired as Hilt wires it (see DataModule and the @Inject constructors), with the
 * platform swapped out: an in-memory database and DataStores, a [TestContext] under a temp directory,
 * and an HTTP client whose answers come from [http]. Nothing reaches the network or the device.
 *
 * [scope] stands in for the application scope: pass runTest's backgroundScope so the runner's
 * long-lived collectors end with the test. Then drive it with runCurrent() (or advanceTimeBy):
 * advanceUntilIdle() doesn't wait for work in backgroundScope.
 *
 * [dispatcher], when given, stands in for Dispatchers.IO and Default wherever the app injects them
 * (@IoDispatcher, @DefaultDispatcher). View-model tests pass a test dispatcher on runTest's scheduler,
 * so the library, workspace and change reads behind a screen's state run in virtual time: runCurrent()
 * finishes them, and nothing the test waits on races on a real thread. Left null, the real ones are used.
 */
class TestGraph(
    val scope: CoroutineScope,
    settings: AppSettings = AppSettings(),
    val root: File = Files.createTempDirectory("locus-test").toFile(),
    dispatcher: CoroutineDispatcher? = null,
    /**
     * A real HTTP engine instead of the scripted one (the benchmark harness, `:bench`, which talks to a
     * real provider and local fixture servers). With it, [http] and [requests] are unused.
     */
    realEngine: (() -> HttpClientEngine)? = null,
) {
    /** What @IoDispatcher gives in the app. */
    val io: CoroutineDispatcher = dispatcher ?: Dispatchers.IO

    /** What @DefaultDispatcher gives in the app. */
    val compute: CoroutineDispatcher = dispatcher ?: Dispatchers.Default

    /** Answers every HTTP request; replace it to script a provider. Unscripted requests get a 404. */
    var http: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { respond("", HttpStatusCode.NotFound) }

    /**
     * Requests made so far, oldest first. Thread-safe: the engine runs [http] outside its own lock, so
     * requests made together (every provider's model list at once) are recorded from several threads.
     */
    val requests: MutableList<HttpRequestData> = java.util.concurrent.CopyOnWriteArrayList()

    /**
     * The scripted engine answers on [dispatcher] when one is given, like everything else here. On its
     * default (a real IO thread) a reply would race the test's virtual clock: while it's in flight the
     * runner's stream ticker keeps the scheduler busy, so virtual time runs on and timeouts that wrap a
     * request (the safety reviewer's, an approval's) can fire before a reply that took no time at all.
     */
    private val engine: () -> HttpClientEngine = realEngine ?: {
        MockEngine(
            MockEngineConfig().apply {
                dispatcher?.let { this.dispatcher = it }
                addHandler { request -> requests += request; http(request) }
            },
        )
    }

    val httpClient = HttpClient(engine()) { expectSuccess = false }

    val context = TestContext(root)
    val database = FakeDatabase()
    val settingsStore = InMemoryDataStore(settings)
    val secretStore = InMemoryDataStore(emptyMap<String, String>())
    val secrets = SecretStore(secretStore)

    val home = AgentHome(File(context.filesDir, "agent-home"))
    /** Connected folders over plain directories ([FakeFolderGrants]). */
    val folderGrants = FakeFolderGrants()
    val connectedFolders = dev.locus.core.data.folders.ConnectedFolderRepository(settingsStore, folderGrants, scope = null, io = io)
    val workspace = Workspace(File(context.filesDir, "workspace"), File(context.filesDir, "workspace-trash"), connectedFolders = connectedFolders)

    /** As DataModule provides it: connectors only ever see the `connector:` namespace. */
    val secretResolver = SecretResolver { name -> secrets.get(SecretStore.connectorSecret(name)) }

    val chatGpt = ChatGptSignIn(context, secrets, httpClient)
    /** Providers with network settings get their own client over the same scripted [http]. */
    val providerClients = ProviderHttpClients.withEngine(httpClient, secrets, settingsStore, engine)
    /** Default-network switches; call `available` with a new network to end streams in flight. */
    val networkSwitches = dev.locus.core.llm.NetworkSwitches()
    /** Where failed responses' bodies go (Settings → About & privacy → Diagnostics). */
    val diagnosticsLog = dev.locus.core.datastore.DiagnosticsLog(File(context.filesDir, "diagnostics"))
    val access = ProviderAccess(secrets, chatGpt, providerClients, networkSwitches, dev.locus.core.data.diagnostics.ProviderErrorLog(diagnosticsLog))
    val settingsRepository = SettingsRepository(settingsStore, secrets, access, chatGpt)
    val mcpSignIn = McpSignIn(context, secrets, httpClient)
    val linux = LinuxEnvironment(context)
    /** Linux install, repair and removal; installs run inline in [scope] rather than as a WorkManager job. */
    val linuxSetup = dev.locus.core.data.linux.LinuxSetup(dev.locus.core.data.linux.EnvironmentLinuxOps(linux), scope, background = null)

    /** Starts local MCP servers; Linux isn't installed in tests, so replace it to run a fake one. */
    var stdioLauncher: StdioLauncher = StdioLauncher { linux.startPiped(it.command, it.env); error("unreachable") }
    val localMcp = LocalMcpServers({ stdioLauncher.launch(it) }, secretResolver, scope, linux.redactor)
    /** Which address each connector key was saved for, in the vault. */
    val keyOrigins = dev.locus.core.data.mcp.ConnectorKeyOrigins(secrets, home)
    /** The approved MCP tool definitions, in [settingsStore]. */
    val mcpPins = dev.locus.core.data.mcp.McpToolPinStore(settingsStore, database.conversationDao)
    val mcp = McpClients(home, secretResolver, mcpSignIn, localMcp, okhttp3.OkHttpClient(), keyOrigins, mcpPins)
    val mcpPreference = McpPreference(home, secrets, settingsStore, mcp)
    val projects = dev.locus.core.data.repository.ProjectRepository(database.projectDao, database.conversationDao, home, settingsRepository, workspace, io)
    /**
     * Whether a chat starting on a model is chat only. Null (the default): the app's own rule, from what
     * [directory] knows of the model. Tests set their own to start chats on a model that can't use tools.
     */
    var chatOnlyRule: dev.locus.core.data.repository.ChatOnlyRule? = null
    /** What browser steps' pages looked like (docs/design/browser.md, "The page as it was"), shared by the browser and the chats. */
    val browserPages = dev.locus.core.browser.BrowserPages(context)
    val conversations = ConversationRepository(
        database.conversationDao, database.messageDao, database.auditDao, settingsRepository, home, mcpPreference, projects,
        // Read at each use: the directory is made below, and tests may swap the rule.
        chatOnlyRule = { p, m -> (chatOnlyRule ?: dev.locus.core.data.repository.ModelChatOnlyRule(settingsRepository, directory)).startsChatOnly(p, m) },
        browserPages = browserPages,
    )
    val library = LibraryRepository(home, secrets, mcp, mcpSignIn, linux, httpClient, secretResolver, context, io, database.conversationDao, database.projectDao, keyOrigins)
    val ssh = SshService(settingsRepository)
    /** Saved site logins, in the vault (docs/design/browser.md, "Saved logins"). */
    val siteLogins = dev.locus.core.data.logins.SiteLoginStore(secrets)
    val browser = AgentBrowser(context, workspace, siteLogins, browserPages)
    val onDeviceModels = OnDeviceModels(context)
    /** The phone's heat, battery and network; set it to drive Battery & heat decisions. */
    val conditions = dev.locus.core.llm.FixedDeviceConditions()
    val ggufModels = dev.locus.core.ondevice.gguf.GgufModels(context, onDeviceModels)
    val onDevice = OnDeviceEngines(context, onDeviceModels, conditions, ggufModels)
    val usage = UsageLog(database.usageEventDao)
    val helper = HelperModel(access, settingsRepository, usage, database.conversationDao, database.projectDao)
    val reviewer = ReviewerModel(access, helper, usage)
    /** Library → Memory → Tidy up (docs/design/memory-approval.md). */
    val memoryTidy = dev.locus.core.data.repository.MemoryTidyRepository(home, helper, settingsRepository, access, database.projectDao, library, io)
    /** Library → Memory → Suggest memories from imported chats (docs/design/import-chats.md). */
    val memorySuggest by lazy { dev.locus.core.data.repository.MemorySuggestRepository(home, helper, settingsRepository, conversations, memoryTidy, io) }
    /** WorkManager for tasks, in memory. */
    val taskWork = FakeTaskWork()
    val tasks = TaskRepository(
        database.scheduledTaskDao, database.triggerEventDao, taskWork, secrets,
        // The time of day the fake was asked for, as the real one records it.
        DailySlots { id -> taskWork.timesOfDay[id]?.let { DailySlot(it, null) } },
    )

    /** remind_me's alarms and notifications, recorded instead of set (docs/design/phone-integrations.md). */
    val reminderAlarms = FakeReminderAlarms()
    val reminderNotifier = FakeReminderNotifier()
    val reminders = dev.locus.core.data.device.Reminders(settingsRepository, reminderAlarms, reminderNotifier)
    val workspaceRepository = WorkspaceRepository(context, workspace, io)
    val fileReads = dev.locus.core.agent.tools.FileReads()
    val changes = dev.locus.core.data.repository.ChangeRepository(database.fileChangeDao, workspace, fileReads, io)
    val telegram = TelegramSetup(httpClient, secrets, settingsRepository)
    val reachMe = dev.locus.core.data.integrations.ReachMeSetup(httpClient, secrets)
    val email = dev.locus.core.data.integrations.EmailSetup(httpClient, secrets)
    val deferred = dev.locus.core.data.agent.DeferredWork(scope, conditions, settingsRepository)
    val directory = ModelDirectory(settingsRepository, httpClient, context, scope, deferred, onDeviceModels, ggufModels, database.conversationDao, database.projectDao)

    /** Remote execution for projects linked to an SSH machine (docs/design/remote-execution.md). */
    val remote = dev.locus.core.data.remote.RemoteExecution(settingsRepository, ssh, workspace, changes, secrets, context)

    private lateinit var subagentRunner: SubagentRunner
    val questions = UserQuestions { subagentRunner }
    val tools = ToolCatalog(
        workspace, httpClient, browser, linux, home, secretResolver, mcp, ssh, settingsRepository, context,
        SandboxScriptEngine(context), conversations, { subagentRunner }, questions, fileReads, changes, secrets, remote,
    )
    val subagents = SubagentRunner(scope, access, conversations, settingsRepository, tools, helper, home, workspace, usage, directory).also { subagentRunner = it }

    val sentRequests = SentRequests(secrets, conversations)

    val receipts = dev.locus.core.data.repository.TaskReceiptRepository(
        database.taskRunDao, database.receiptDao, conversations, changes, settingsRepository, directory, io,
    )

    /** The clock proposals are stamped and expired by; tests move it to make one expire. */
    var proposalClock: Long = 1_000_000L

    /** Needs you's proposals (docs/design/needs-you.md), on [proposalClock]. */
    val proposals = dev.locus.core.data.needsyou.ProposalRepository(database.proposalDao, { proposalClock }, { java.util.UUID.randomUUID().toString() })

    /** Created on first use: its init starts recovery and helper tracking in [scope]. */
    val runner: AgentRunner by lazy {
        AgentRunner(context, scope, access, conversations, settingsRepository, tools, library, onDevice, helper, reviewer, subagents, sentRequests, questions, usage, directory, receipts, projects, deferred, changes, proposals)
    }

    /** Deletes temporary chats when they're left (docs/design/temporary-chats.md). */
    val temporaryChats: dev.locus.core.data.repository.TemporaryChats by lazy {
        dev.locus.core.data.repository.TemporaryChats(
            database.conversationDao, database.messageDao, database.usageEventDao, database.auditDao, conversations, runner, workspace, scope,
        )
    }

    /** Without its time limit: on virtual time a request in flight would hit it at once. */
    val sideQuestions: SideQuestions by lazy { SideQuestions(scope, access, conversations, settingsRepository, tools, helper, usage, runner).also { it.timeoutMs = null } }

    /** The update check's Android side, WorkManager and cache, in memory (docs/design/updates.md). */
    val updatePlatform = FakeUpdatePlatform(File(root, "updates"))
    val updateWork = FakeUpdateWork()
    val updateCache = InMemoryUpdateCache()

    /** A GitHub release build of 0.1.4 (APK code 53) unless [build] says otherwise; GitHub answers through [http]. */
    fun updates(build: dev.locus.core.data.updates.UpdateBuild = FakeUpdatePlatform.RELEASE_BUILD, now: () -> Long = System::currentTimeMillis) =
        dev.locus.core.data.updates.Updates(
            settingsRepository, dev.locus.core.data.updates.ReleaseSource(httpClient, now), updateCache, updateWork, updatePlatform, build, scope, io, "dev.locus", now,
        )

    /**
     * Imports one read-only chat through the real importer, from a minimal export of [source]
     * (docs/design/import-chats.md): [turns] alternate user and assistant, starting with the user.
     * Returns its Locus id.
     */
    suspend fun importChat(
        source: dev.locus.core.model.ChatImportSource,
        sourceId: String,
        title: String,
        turns: List<String>,
        createdAt: Long = 1_700_000_000_000L,
        updatedAt: Long = createdAt,
    ): String {
        fun str(s: String) = kotlinx.serialization.json.JsonPrimitive(s).toString()
        fun iso(t: Long) = str(java.time.Instant.ofEpochMilli(t).toString())
        val json = when (source) {
            dev.locus.core.model.ChatImportSource.CLAUDE -> {
                val messages = turns.mapIndexed { i, text ->
                    """{"uuid":"$sourceId-m$i","sender":"${if (i % 2 == 0) "human" else "assistant"}","text":${str(text)},"created_at":${iso(createdAt + i)}}"""
                }
                """[{"uuid":"$sourceId","name":${str(title)},"created_at":${iso(createdAt)},"updated_at":${iso(updatedAt)},"chat_messages":[${messages.joinToString(",")}]}]"""
            }
            dev.locus.core.model.ChatImportSource.CHATGPT -> {
                val nodes = turns.mapIndexed { i, text ->
                    val parent = if (i == 0) "null" else "\"n${i - 1}\""
                    val children = if (i == turns.lastIndex) "[]" else "[\"n${i + 1}\"]"
                    """"n$i":{"id":"n$i","parent":$parent,"children":$children,"message":{"id":"n$i","author":{"role":"${if (i % 2 == 0) "user" else "assistant"}"},""" +
                        """"create_time":${(createdAt + i) / 1000.0},"content":{"content_type":"text","parts":[${str(text)}]}}}"""
                }
                """[{"id":"$sourceId","title":${str(title)},"create_time":${createdAt / 1000.0},"update_time":${updatedAt / 1000.0},""" +
                    """"current_node":"n${turns.lastIndex}","mapping":{${nodes.joinToString(",")}}}]"""
            }
        }
        val bytes = json.toByteArray()
        val file = dev.locus.core.data.chatimport.ExportFile("conversations.json", bytes.size.toLong()) { bytes.inputStream() }
        val importer = dev.locus.core.data.chatimport.ChatImporter(conversations)
        val plan = importer.scan(listOf(file)).plan()
        importer.import(listOf(file), plan.ids)
        return dev.locus.core.model.ImportedChats.chatId(source, sourceId)
    }
}
