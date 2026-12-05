package dev.locus.core.data.repository

import dev.locus.core.agent.SystemPrompt
import dev.locus.core.agent.TranscriptStore
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.agent.integrations.McpFirst
import dev.locus.core.data.mcp.McpFirstChooser
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.data.search.ChatSearch
import dev.locus.core.data.search.ChatSearchHit
import dev.locus.core.data.search.SearchSource
import dev.locus.core.data.search.SearchText
import dev.locus.core.database.AuditDao
import dev.locus.core.database.AuditEntity
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.MessageDao
import dev.locus.core.database.MessageEntity
import dev.locus.core.database.TreeRow
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.ChatThread
import dev.locus.core.model.MessageTree
import dev.locus.core.model.TreeNode
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ConversationRepository @Inject constructor(
    private val conversations: ConversationDao,
    private val messages: MessageDao,
    private val audit: AuditDao,
    private val settings: SettingsRepository,
    private val home: AgentHome,
    /** Which built-in integrations a new chat reaches through their MCP servers instead (see [McpFirstChooser]). */
    private val mcpFirst: McpFirstChooser = McpFirstChooser.None,
    /** Projects, for chats started in one (docs/design/projects.md); null in tests without projects. */
    private val projects: ProjectRepository? = null,
    /** Whether a new chat on a model starts chat only (see [ChatOnlyRule]). */
    private val chatOnlyRule: ChatOnlyRule = ChatOnlyRule.Never,
    /** What browser steps' pages looked like (docs/design/browser.md, "The page as it was"): deleted with the chat. Null in tests without it. */
    private val browserPages: dev.locus.core.browser.BrowserPages? = null,
) : TranscriptStore {

    /** A project's name, for a memory write's approval card (docs/design/memory-approval.md); null when unknown. */
    suspend fun projectName(projectId: String): String? = projects?.get(projectId)?.name?.takeIf { it.isNotBlank() }

    /**
     * The tool-discovery version new chats freeze ([dev.locus.core.model.Conversation.toolDiscovery]); null
     * makes them declare every tool, as chats made before discovery do. Tests of the full list set it to null.
     */
    internal var discoveryForNewChats: String? = dev.locus.core.model.DiscoveryTools.CURRENT

    /** The user's chats; helper (sub-agent) chats are hidden. */
    val all: Flow<List<Conversation>> = conversations.observeVisible().map { list -> list.map { it.toModel() } }

    /** Every chat, helpers included, for screens that account for work (Activity, Insights). */
    val allWithHelpers: Flow<List<Conversation>> = conversations.observeAll().map { list -> list.map { it.toModel() } }

    /** Ids of chats with no messages yet (opened and left), so lists can hide them. */
    val emptyIds: Flow<Set<String>> = conversations.observeEmptyIds().map { it.toSet() }

    fun observe(id: String): Flow<Conversation?> = conversations.observe(id).map { it?.toModel() }

    /** Serialises writes that read the active leaf and then add to it. */
    private val writes = Mutex()

    private val reader = TranscriptReader(messages::observeVersion, messages::viewRows, TranscriptReader::decode)

    /**
     * The branch of the chat that's shown and continued, as a linear transcript, with where its messages
     * have alternatives. Other branches stay stored but are never shown or sent.
     *
     * For display: it emits only when this chat's messages or active leaf change, reads only new rows,
     * and its messages have no [Message.rawPayload] (see [TranscriptReader]). Requests use [history].
     */
    fun observeThread(id: String): Flow<ChatThread> = reader.observe(id)

    /** The active branch's messages (see [observeThread]). */
    fun observeMessages(id: String): Flow<List<Message>> = observeThread(id).map { it.messages }

    suspend fun get(id: String): Conversation? = conversations.get(id)?.toModel()

    suspend fun allOnce(): List<Conversation> = all.first()

    /** The active branch as a linear transcript: what the model is sent, recovered, compacted and searched. */
    suspend fun history(id: String): List<Message> = thread(id).messages

    suspend fun thread(id: String): ChatThread = messages.tree(id).toThread()

    /**
     * Starts a conversation, freezing today's system prompt, instructions, memory index and catalogs into it.
     * With [projectId], the chat belongs to that project: its instructions, memory scope and connector
     * list are frozen into the prompt too, and its default model is used unless [providerId] is given
     * explicitly with [explicitModel].
     *
     * A [temporary] chat ([Conversation.temporary]) is never in a project; its prompt leaves out the memory
     * index and the recent chats and says it's temporary instead. Its tool list is a normal chat's: memory
     * tools are refused at run time ([dev.locus.core.agent.ChatPolicy.temporaryDenial]), not removed. Fixed
     * here, for the chat's life (docs/design/temporary-chats.md).
     */
    suspend fun create(providerId: String?, projectId: String? = null, explicitModel: Boolean = false, temporary: Boolean = false): Conversation {
        val now = System.currentTimeMillis()
        val built = buildPrompt(providerId, projectId.takeUnless { temporary }, explicitModel, discoveryForNewChats, temporary)
        val entity = ConversationEntity(
            UUID.randomUUID().toString(), "New chat", built.providerId, built.system, now, now,
            modelOverride = built.model,
            mcpFirst = built.mcpFirst,
            projectId = built.project?.id,
            projectMemory = built.project?.memoryScope?.name,
            toolDiscovery = discoveryForNewChats,
            chatOnly = chatOnlyRule.startsChatOnly(built.providerId, built.model),
            // Kept out of the chat list, search and history like a helper's chat, but with no parent.
            hidden = temporary,
        )
        conversations.upsert(entity)
        if (built.project != null) projects?.touch(built.project.id)
        return entity.toModel()
    }

    private class BuiltPrompt(val system: String, val mcpFirst: String, val providerId: String?, val model: String?, val project: dev.locus.core.model.Project?)

    /**
     * Moves a chat into [projectId] (or out of projects with null) when that's cache-safe: only a chat
     * with no messages yet, whose prompt is then built again for the project. Returns false for a chat
     * that has messages: its frozen prompt and workspace paths can't change (docs/design/projects.md).
     */
    suspend fun moveToProject(id: String, projectId: String?): Boolean = writes.withLock {
        val chat = conversations.get(id) ?: return@withLock false
        if (messages.leaf(id) != null) return@withLock false
        // A temporary chat stays out of projects: it would read the project's memory.
        if (chat.hidden && chat.parentConversationId == null) return@withLock false
        val built = buildPrompt(chat.providerId, projectId, explicitModel = true, discovery = chat.toolDiscovery)
        conversations.setProject(id, built.project?.id, built.project?.memoryScope?.name, built.system, built.mcpFirst)
        true
    }

    private suspend fun buildPrompt(providerId: String?, projectId: String?, explicitModel: Boolean, discovery: String?, temporary: Boolean = false): BuiltPrompt {
        val current = settings.current()
        val custom = current.customInstructions
        val project = projectId?.let { projects?.get(it) }
        val projectPrompt = project?.let { projects?.promptFor(it) }
        // The project's default model, unless the caller chose one.
        val useProjectModel = project?.providerId != null && !explicitModel
        val chosenProvider = if (useProjectModel) project?.providerId else providerId
        val chosenModel = if (useProjectModel) project?.model else null
        // A few recent titles, so "our last chat" makes sense; frozen like the rest of the prompt.
        // A project-only chat sees only its project's chats.
        // Imported chats (ChatGPT, Claude) are left out: their titles were written outside Al-Musaed, and the
        // prompt is trusted text. The agent still finds them with chat_history_search, marked as outside content.
        val recentPool = allOnce().filter { it.title != "New chat" && !dev.locus.core.model.ImportedChats.isImported(it.id) }
            .filter { project == null || project.memoryScope != dev.locus.core.model.MemoryScope.PROJECT_ONLY || it.projectId == project.id }
        // A temporary chat doesn't see the user's other chats (docs/design/temporary-chats.md).
        val recent = if (temporary) "" else recentPool.take(8).joinToString("\n") { c ->
            "- “${c.title}” (id ${c.id}, last active ${java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(c.updatedAt))})"
        }
        // The prompt is sized for the chat's model when it starts: small windows (on-device Gemma) get a compact one.
        val window = current.provider(chosenProvider)?.let { p ->
            p.contextWindow ?: if (p.format == ApiFormat.ON_DEVICE) dev.locus.core.ondevice.ON_DEVICE_CONTEXT_TOKENS else null
        }
        // Decided once, here: the chat's tool list is part of its cached prefix and never changes later.

        val chosen = runCatching { mcpFirst.choose() }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it else emptyMap() }
            // A project that doesn't allow a vendor's MCP server keeps that vendor's built-in tools.
            .filterValues { connector -> projectPrompt?.allowedConnectors?.contains(connector) ?: true }
        val system = SystemPrompt.forNewChat(custom, { budget -> home.snapshot(budget, projectPrompt, withMemory = !temporary) }, window, recentChats = recent, agentName = home.agentName()) +
            McpFirst.promptNote(chosen.mapKeys { (id, _) -> Integrations.all.firstOrNull { it.id == id }?.name ?: id }).let { if (it.isEmpty()) "" else "\n\n$it" } +
            // A chat that finds the tools it rarely needs on demand says so (docs/design/tool-discovery.md); frozen like the rest.
            (if (discovery != null) "\n\n" + dev.locus.core.agent.ToolDiscovery.PROMPT_NOTE else "") +
            // Set once, here: a chat is temporary from its creation to its deletion.
            (if (temporary) "\n\n" + dev.locus.core.agent.ChatPolicy.TEMPORARY_PROMPT_NOTE else "")
        return BuiltPrompt(system, chosen.keys.sorted().joinToString("\n"), chosenProvider, chosenModel, project)
    }

    /** [modeNote], when set, rides on the message for the model only (see [dev.locus.core.model.ModeNote]). */
    /**
     * With [replacing] (an earlier user message's id), the new message is an edit of that one: a sibling
     * under the same parent, starting a new branch. Otherwise it's added at the end of the active branch.
     */
    suspend fun appendUserMessage(
        conversationId: String,
        text: String,
        attachments: List<Part.Attachment> = emptyList(),
        modeNote: String? = null,
        extraNotes: List<String> = emptyList(),
        replacing: String? = null,
        /** Outside text for the model alone, already marked (an element picked in the browser): kept out of the user's words. */
        results: List<String> = emptyList(),
    ): Message {
        val parts = attachments + listOfNotNull(Part.Text(text).takeIf { text.isNotBlank() }) +
            results.map { Part.Text(dev.locus.core.model.ModeNote.result(it)) } +
            listOfNotNull(modeNote?.let { Part.Text(dev.locus.core.model.ModeNote.wrap(it)) }) +
            extraNotes.map { Part.Text(dev.locus.core.model.ModeNote.wrap(it)) }
        val message = Message(UUID.randomUUID().toString(), conversationId, Role.USER, parts, System.currentTimeMillis())
        if (replacing == null) {
            // The first message fixes the chat's tool list: settle it from the model it starts on, as known now.
            if (messages.leaf(conversationId) == null) settleChatOnly(conversationId)
            append(message)
        } else {
            writes.withLock { messages.insertAsLeaf(message.toEntity(parentId = messages.parentOf(replacing)), message.createdAt) }
        }
        val conversation = conversations.get(conversationId)
        if (conversation != null && conversation.title == "New chat") {
            conversations.rename(conversationId, text.lineSequence().first().take(60).ifBlank { attachments.firstOrNull()?.name ?: "New chat" })
        }
        return message
    }

    suspend fun rename(id: String, title: String) = conversations.rename(id, title)

    /** Renames the chat to [title] only if its title is still [expected] (an automatic title never overwrites the user's). */
    suspend fun renameIf(id: String, expected: String?, title: String): Boolean =
        expected != null && conversations.renameIf(id, expected, title) > 0

    // ---- Branches ----------------------------------------------------------------------------------

    /** The last message of the active branch; null for an empty chat. */
    suspend fun activeLeaf(conversationId: String): String? = messages.leaf(conversationId)

    /**
     * Makes the branch end at [messageId] (which may be an inner message, e.g. the user message a
     * regenerated reply will follow). Nothing is removed; later messages stay reachable as a branch.
     */
    suspend fun setActiveLeaf(conversationId: String, messageId: String) = writes.withLock { conversations.setActiveLeaf(conversationId, messageId) }

    /** Shows the branch through [messageId]: its newest message becomes the leaf. Returns false if it isn't in this chat. */
    suspend fun switchBranch(conversationId: String, messageId: String): Boolean = writes.withLock {
        val rows = messages.tree(conversationId)
        val tree = MessageTree(rows.map { TreeNode(it.message.id, it.message.parentId) })
        if (messageId !in tree) return@withLock false
        conversations.setActiveLeaf(conversationId, tree.newestUnder(messageId))
        true
    }

    /**
     * Starts a new chat with the active branch up to [upTo] (included when [inclusive]). It keeps the
     * source's frozen system prompt and per-chat settings, so copied provider payloads stay valid; the
     * copies remember their source ([MessageEntity.copiedFrom]) so their usage isn't counted twice.
     * Returns null when [upTo] isn't on the active branch.
     */
    suspend fun fork(conversationId: String, upTo: String, inclusive: Boolean): Conversation? {
        // An imported archive can't be forked: the copy would be a Al-Musaed chat whose next turn sends another
        // assistant's messages to a provider (docs/design/import-chats.md). "Continue in Al-Musaed" reads it instead.
        if (dev.locus.core.model.ImportedChats.isImported(conversationId)) return null
        val source = conversations.get(conversationId) ?: return null
        val path = history(conversationId)
        if (path.none { it.id == upTo }) return null
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val copies = MessageTree.forkCopies(path, upTo, inclusive, id) { UUID.randomUUID().toString() }
        conversations.upsert(
            source.copy(
                id = id, title = forkTitle(source.title), createdAt = now, updatedAt = now, pinned = false,
                // A copy of a temporary chat is temporary too: its prompt has no memory and it says so.
                parentConversationId = null, parentCallId = null, agentType = null, agentStatus = null, hidden = source.hidden && source.parentConversationId == null,
                activeLeafId = copies.lastOrNull()?.id,
            ),
        )
        messages.insertAll(copies.mapIndexed { i, copy -> copy.toEntity(parentId = copies.getOrNull(i - 1)?.id, copiedFrom = path[i].id) })
        // Forked mid-step: answer calls that have no result yet, as recovery would, so the new chat can continue.
        val missing = dev.locus.core.agent.recoverTranscript(copies).missingResults
        if (missing.isNotEmpty()) append(Message(UUID.randomUUID().toString(), id, Role.TOOL, missing, now))
        return conversations.get(id)?.toModel()
    }

    // ---- Helper (sub-agent) chats ------------------------------------------------------------------

    /** A hidden chat for a helper, linked to the parent's call that started it. */
    suspend fun createHelper(
        id: String,
        parentConversationId: String,
        parentCallId: String,
        agentType: String,
        title: String,
        providerId: String?,
        model: String?,
        systemPrompt: String,
        /** The parent's [Conversation.mcpFirst], so the helper declares the same tools as its chat. */
        mcpFirst: Set<String> = emptySet(),
        /** The parent's [Conversation.toolDiscovery], for the same reason. */
        toolDiscovery: String? = null,
        /** The parent's project, so its permissions apply to the helper too. */
        projectId: String? = null,
        projectMemory: dev.locus.core.model.MemoryScope? = null,
    ): Conversation {
        val now = System.currentTimeMillis()
        val entity = ConversationEntity(
            id = id, title = title, providerId = providerId, systemPrompt = systemPrompt, createdAt = now, updatedAt = now,
            mcpFirst = mcpFirst.sorted().joinToString("\n"),
            toolDiscovery = toolDiscovery,
            projectId = projectId, projectMemory = projectMemory?.name,
            modelOverride = model, parentConversationId = parentConversationId, parentCallId = parentCallId, agentType = agentType,
            agentStatus = dev.locus.core.model.SubagentStatus.RUNNING.wire, hidden = true,
        )
        conversations.upsert(entity)
        return entity.toModel()
    }

    suspend fun helpers(parentConversationId: String): List<Conversation> = conversations.children(parentConversationId).map { it.toModel() }

    fun observeHelperByCall(parentCallId: String): Flow<Conversation?> = conversations.observeByParentCall(parentCallId).map { it?.toModel() }

    suspend fun helperByCall(parentCallId: String): Conversation? = conversations.byParentCall(parentCallId)?.toModel()

    suspend fun helpersWithStatus(status: dev.locus.core.model.SubagentStatus): List<Conversation> =
        conversations.helpersWithStatus(status.wire).map { it.toModel() }

    suspend fun countHelpers(parentConversationId: String, agentType: String): Int = conversations.countChildren(parentConversationId, agentType)

    suspend fun setHelperStatus(id: String, status: dev.locus.core.model.SubagentStatus) = conversations.setAgentStatus(id, status.wire)

    /** Later turns use this provider; earlier turns stay as they were (providers replay what they can). */
    suspend fun setProvider(id: String, providerId: String) = conversations.setProvider(id, providerId)

    /** Switches provider and model together; a null [model] means the provider's own default. */
    suspend fun setModel(id: String, providerId: String, model: String?) = writes.withLock {
        val override = model?.trim()?.takeIf { it.isNotEmpty() }
        conversations.setProvider(id, providerId)
        conversations.setModelOverride(id, override)
        // Nothing has been sent yet, so the tool list can still follow the model the chat will start on.
        // Once the first message is in, it's fixed: changing it would break the cached prefix.
        if (messages.leaf(id) == null) conversations.setChatOnly(id, chatOnlyRule.startsChatOnly(providerId, override))
    }

    /** Sets an empty chat's [Conversation.chatOnly] from the model it's on now ([ChatOnlyRule]). */
    private suspend fun settleChatOnly(id: String) {
        val chat = conversations.get(id) ?: return
        val chatOnly = chatOnlyRule.startsChatOnly(chat.providerId, chat.modelOverride?.takeIf { it.isNotBlank() })
        if (chatOnly != chat.chatOnly) conversations.setChatOnly(id, chatOnly)
    }

    suspend fun setEffort(id: String, effort: dev.locus.core.model.Effort?) = conversations.setEffort(id, effort?.name)

    /**
     * The one-tap move of provider [providerId] from its old "high" to the model's own effort
     * (docs/design/cost.md#effort). Effort is part of the provider's cached prefix, so chats that already have
     * messages and follow the provider's setting first get the level they've been sending as their own: their
     * next request is byte for byte what it would have been, and their cache holds. New chats, and chats with
     * nothing sent yet, use the model's default. Returns how many chats kept their level; nothing changes
     * when the provider is gone or isn't offered the move.
     */
    suspend fun moveToModelDefaultEffort(providerId: String): Int {
        val current = settings.current()
        val provider = current.providers.firstOrNull { it.id == providerId } ?: return 0
        if (!dev.locus.core.model.EffortDefaults.offersModelDefault(current, provider)) return 0
        val level = dev.locus.core.model.Effort.fromWire(provider.effort)
        val kept = conversations.keepEffort(
            providerId = providerId,
            orphans = current.provider(null)?.id == providerId,
            known = current.providers.map { it.id },
            effort = level.name,
        )
        settings.useModelDefaultEffort(providerId)
        return kept
    }

    suspend fun setPlanMode(id: String, on: Boolean) = conversations.setPlanMode(id, on)

    suspend fun setDisabledTools(id: String, keys: Set<String>) = conversations.setDisabledTools(id, keys.sorted().joinToString("\n"))

    /** Deletes the chat, the "Allow for this chat" approvals that went with it, and the browser pages it kept. */
    suspend fun delete(id: String) {
        val helpers = runCatching { conversations.children(id).map { it.id } }.getOrDefault(emptyList())
        conversations.delete(id)
        settings.forgetRememberedApprovals(conversationId = id)
        forgetBrowserPages(listOf(id) + helpers)
    }

    /**
     * Deletes the pages browser steps of [ids] kept for "See the page" (a deleted chat and its helpers), in the
     * background: the caller doesn't wait on the disk.
     */
    fun forgetBrowserPages(ids: Collection<String>) {
        browserPages?.forgetSoon(ids)
    }

    suspend fun setPinned(id: String, pinned: Boolean) = conversations.setPinned(id, pinned)

    private val chatSearch = ChatSearch(
        object : SearchSource {
            override suspend fun chats() = allOnce()

            override suspend fun messages(match: String, tokens: Int, limit: Int) = this@ConversationRepository.messages.search(match, tokens, limit)

            override suspend fun shownBranch(conversationId: String): Set<String> {
                val links = this@ConversationRepository.messages.links(conversationId)
                val tree = MessageTree(links.map { TreeNode(it.id, it.parentId) })
                return tree.path(tree.leaf(links.firstOrNull()?.activeLeafId)).toSet()
            }
        },
    )

    /**
     * The user's chats matching [query] (words match as prefixes, "quoted phrases" exactly), one per
     * chat with its newest matching message, newest first. Searches every branch's text and the titles;
     * helper chats are left out. See docs/design/search.md.
     */
    suspend fun search(query: String, limit: Int = ChatSearch.DEFAULT_LIMIT, snippetTokens: Int = ChatSearch.SNIPPET_TOKENS): List<ChatSearchHit> =
        chatSearch.search(query, limit, snippetTokens)

    // ---- Imported chats (docs/design/import-chats.md) -------------------------------------------------

    /** Imported chats already here: id to (last update, pinned). */
    internal suspend fun importedStamps(): Map<String, dev.locus.core.database.ImportedStamp> = conversations.importedStamps().associateBy { it.id }

    /** Writes one imported chat and its messages in one transaction (replacing an older copy when [replacing]). */
    internal suspend fun saveImported(conversation: ConversationEntity, messages: List<MessageEntity>, replacing: Boolean) = writes.withLock {
        this.messages.saveImportedChat(conversation, messages, replacing)
    }

    /** Adds [message] at the end of the active branch and makes it the leaf. */
    override suspend fun append(message: Message) = writes.withLock {
        messages.insertAsLeaf(message.toEntity(parentId = messages.leaf(message.conversationId)), message.createdAt)
    }

    override suspend fun record(entry: AuditEntry) = audit.insert(entry.toEntity())

    /**
     * What the audit log says about [conversationId]'s tool calls that have no result: call id to decision, for those
     * that finished ([dev.locus.core.agent.recoverTranscript] after a restart).
     */
    suspend fun auditedDangling(conversationId: String, history: List<Message>): Map<String, ApprovalDecision> {
        val answered = history.flatMapTo(HashSet()) { m -> m.toolResults.map { it.callId } }
        val dangling = history.flatMap { m -> m.toolCalls.map { it.id } }.filter { it !in answered }
        if (dangling.isEmpty()) return emptyMap()
        return dangling.chunked(500).flatMap { ids -> audit.forCalls(conversationId, ids) }
            .mapNotNull { e -> ApprovalDecision.entries.firstOrNull { it.name == e.decision }?.let { e.callId to it } }
            .toMap()
    }

    fun observeAudit(limit: Int = 500): Flow<List<AuditEntry>> = audit.observeRecent(limit).map { list -> list.map { it.toModel() } }

    internal companion object {
        val json = Json { ignoreUnknownKeys = true; classDiscriminator = "kind" }
        val partsSerializer = ListSerializer(Part.serializer())

        fun ConversationEntity.toModel() = Conversation(
            id, title, providerId, systemPrompt, createdAt, updatedAt, pinned,
            modelOverride = modelOverride?.takeIf { it.isNotBlank() },
            effort = effort?.let { e -> dev.locus.core.model.Effort.entries.firstOrNull { it.name == e } },
            planMode = planMode,
            disabledTools = disabledTools.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            parentConversationId = parentConversationId,
            parentCallId = parentCallId,
            agentType = agentType,
            agentStatus = dev.locus.core.model.SubagentStatus.parse(agentStatus),
            hidden = hidden,
            mcpFirst = mcpFirst.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            toolDiscovery = toolDiscovery?.takeIf { it.isNotBlank() },
            projectId = projectId,
            projectMemory = dev.locus.core.model.MemoryScope.parse(projectMemory),
            chatOnly = chatOnly,
        )

        fun MessageEntity.toModel() = Message(
            id = id,
            conversationId = conversationId,
            role = Role.valueOf(role),
            parts = json.decodeFromString(partsSerializer, partsJson),
            createdAt = createdAt,
            format = format?.let(ApiFormat::valueOf),
            rawPayload = rawPayload,
            usage = usageJson?.let { runCatching { json.decodeFromString(dev.locus.core.model.TokenUsage.serializer(), it) }.getOrNull() },
            reply = if (providerId == null && model == null && firstTokenMs == null && totalMs == null && fallbackFrom == null) null
            else dev.locus.core.model.ReplyInfo(providerId, model, firstTokenMs, totalMs, fallbackFrom),
        )

        /** "Title (fork)", with a long title cut at a word so it doesn't end mid-word ("…prints th (fork)"). */
        fun forkTitle(title: String): String {
            val base = title.removeSuffix(FORK_SUFFIX).trim()
            if (base.length <= FORK_TITLE_MAX) return base + FORK_SUFFIX
            val cut = base.take(FORK_TITLE_MAX).substringBeforeLast(' ').ifBlank { base.take(FORK_TITLE_MAX) }
            return cut.trimEnd(' ', ',', '.', ';', ':', '-') + "…" + FORK_SUFFIX
        }

        private const val FORK_TITLE_MAX = 40

        const val FORK_SUFFIX = " (fork)"

        /** The active path of a chat's tree; only its messages are decoded. */
        fun List<TreeRow>.toThread(): ChatThread {
            if (isEmpty()) return ChatThread(emptyList())
            val tree = MessageTree(map { TreeNode(it.message.id, it.message.parentId) })
            val path = tree.path(tree.leaf(first().activeLeafId))
            val byId = associateBy { it.message.id }
            return ChatThread(path.map { byId.getValue(it).message.toModel() }, tree.branches(path), path.lastOrNull()?.let { tree.childrenOf(it).lastOrNull() })
        }

        fun Message.toEntity(parentId: String?, copiedFrom: String? = null) = MessageEntity(
            id = id,
            conversationId = conversationId,
            role = role.name,
            partsJson = json.encodeToString(partsSerializer, parts),
            createdAt = createdAt,
            format = format?.name,
            rawPayload = rawPayload,
            usageJson = usage?.let { json.encodeToString(dev.locus.core.model.TokenUsage.serializer(), it) },
            parentId = parentId,
            copiedFrom = copiedFrom,
            searchText = SearchText.of(role, parts),
            // Forks copy these too; Insights skips copies by [copiedFrom], so nothing is counted twice.
            providerId = reply?.providerId,
            model = reply?.model,
            firstTokenMs = reply?.firstTokenMs,
            totalMs = reply?.totalMs,
            fallbackFrom = reply?.fallbackFrom,
        )

        fun AuditEntry.toEntity() = AuditEntity(id, conversationId, callId, toolName, argumentsJson, decision.name, resultPreview, isError, startedAt, finishedAt)

        fun AuditEntity.toModel() = AuditEntry(id, conversationId, callId, toolName, argumentsJson, ApprovalDecision.valueOf(decision), resultPreview, isError, startedAt, finishedAt)
    }
}
