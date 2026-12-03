package dev.locus.core.data.agent

import dev.locus.core.agent.BudgetLimit
import dev.locus.core.agent.BudgetText
import dev.locus.core.agent.RunBudget
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.model.AppSettings
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.TaskBudget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes

/**
 * Each running task's budget, by chat (see [RunBudget]; helpers reach it through their parent's call): made when a
 * task starts, the pause at a limit until the user answers Continue or Stop, and the task's entries in Activity.
 * Its meter and pause show through [slot]'s run state.
 */
internal class TaskBudgets(
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val directory: ModelDirectory,
    private val slot: ChatSlot,
) {
    private val budgets = ConcurrentHashMap<String, RunBudget>()
    private val answers = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    /** [conversationId]'s running task's budget; null with none. */
    operator fun get(conversationId: String): RunBudget? = budgets[conversationId]

    /** The running task's token budget as its requests send it (see [dev.locus.core.llm.ChatRequest.taskBudget]); null with none. */
    fun tokens(conversationId: String): Long? = budgets[conversationId]?.budget?.tokens

    /** The user's answer to a budget pause: Continue (one more increment) or Stop. */
    fun answer(conversationId: String, continueTask: Boolean) {
        answers.remove(conversationId)?.complete(continueTask)
    }

    /** Gives [conversationId]'s task a new budget ([newBudget]) when one applies; an earlier one stays otherwise. */
    suspend fun start(conversationId: String, own: TaskBudget? = null, runsOn: ModelRef? = null) {
        newBudget(conversationId, own, runsOn)?.let { budgets[conversationId] = it }
    }

    /**
     * A workflow that carries its own budget ([own], the research workflow) runs with it instead of the chat's.
     * When the user chose no budget for this run, not even the chat's own applies.
     */
    suspend fun startOwn(conversationId: String, own: TaskBudget) {
        val budget = newBudget(conversationId, own)
        if (budget != null) {
            budgets[conversationId] = budget
        } else {
            budgets.remove(conversationId)
            slot.update(conversationId) { it.copy(budget = null) }
        }
    }

    /** The task ended: its budget goes, with its summary in Activity. */
    suspend fun finish(conversationId: String) {
        budgets.remove(conversationId)?.let { b -> record(conversationId, b, null, null) }
    }

    /**
     * The budget for a new task in [conversationId]: [own] (a workflow's, docs/design/deep-research.md),
     * else the chat's own, else the default from Settings. Null when it's off. Prices come from the models.dev catalogue when the user turned it on; the
     * cost limit applies only when the chat model's prices are known.
     */
    private suspend fun newBudget(conversationId: String, own: TaskBudget? = null, runsOn: ModelRef? = null): RunBudget? {
        val conversation = conversations.get(conversationId) ?: return null
        val current = settings.current()
        val limits = own ?: TaskBudget.effective(current.taskBudget, conversation.disabledTools)
        return if (limits.isOff) null else priced(conversationId, conversation, current, limits, runsOn)
    }

    /** [limits] as [newBudget] makes them, with prices for the models the task may use. */
    private suspend fun priced(conversationId: String, conversation: Conversation, current: AppSettings, limits: TaskBudget, runsOn: ModelRef?): RunBudget {
        val catalog = if (current.modelCatalog) directory.index() else null
        fun price(providerId: String?, model: String?): dev.locus.core.model.ModelPrice? =
            current.provider(providerId)?.let { p -> catalog?.lookup(p.baseUrl, p.format, model?.ifBlank { null } ?: p.model)?.price }
        val chat = taskModel(current, conversation, runsOn)
        val chatPrice = chat?.let { price(it.id, it.model) }
        val why = costUnavailable(limits, current, chat, chatPrice)
        return RunBudget(
            limits,
            price = ::price,
            costKnown = chatPrice != null,
            costUnavailable = why,
            onChange = { b -> slot.update(conversationId) { it.copy(budget = b.meter()) } },
        ).also { b -> slot.update(conversationId) { it.copy(budget = b.meter()) } }
    }

    /** Pauses the task at a limit until the user answers; unanswered for 30 minutes, it stops. */
    suspend fun ask(conversationId: String, budget: RunBudget, limit: BudgetLimit): Boolean {
        val answer = CompletableDeferred<Boolean>()
        answers[conversationId] = answer
        slot.update(conversationId) { it.copy(budgetPause = BudgetPause(limit, budget.pauseMessage(limit), budget.reached(limit, paused = true)), budget = budget.meter(), activeTool = null, progress = "") }
        val goOn = try {
            budget.waitingForUser { withTimeoutOrNull(30.minutes) { answer.await() } ?: false }
        } finally {
            answers.remove(conversationId, answer)
            slot.update(conversationId) { it.copy(budgetPause = null) }
        }
        record(conversationId, budget, limit, goOn)
        return goOn
    }

    /**
     * Writes the task's budget to Activity: each pause and what the user chose, and a summary when the
     * task ends ([limit] null). Nothing for a task that never sent a request.
     */
    private suspend fun record(conversationId: String, budget: RunBudget, limit: BudgetLimit?, continued: Boolean?) {
        val m = budget.meter()
        if (limit == null && m.tokens == 0L) return
        val used = BudgetText.used(m)
        val preview = if (limit == null) "Used $used." else "${budget.pauseMessage(limit)} Used $used. ${if (continued == true) "You chose Continue." else "Stopped."}"
        val now = System.currentTimeMillis()
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            runCatching {
                conversations.record(
                    AuditEntry(
                        id = UUID.randomUUID().toString(),
                        conversationId = conversationId,
                        callId = "budget-${UUID.randomUUID()}",
                        toolName = dev.locus.core.model.TASK_BUDGET_ENTRY,
                        argumentsJson = BudgetText.entryArgs(budget.budget, limit),
                        decision = when (continued) {
                            true -> dev.locus.core.model.ApprovalDecision.USER_APPROVED
                            false -> dev.locus.core.model.ApprovalDecision.USER_DENIED
                            null -> dev.locus.core.model.ApprovalDecision.AUTO_ALLOWED
                        },
                        resultPreview = preview,
                        isError = false,
                        startedAt = now,
                        finishedAt = now,
                    ),
                )
            }
        }
    }
}

/** Why a task's cost limit is off while model details (the models.dev catalogue) are turned off. */
private const val COST_NEEDS_CATALOG = "Cost needs model prices: turn on model details (models.dev) in Settings → Models. Until then the cost limit is off."

/** The model a task runs on: the chat's, or the one an approved plan runs on ([runsOn], docs/design/plan-run.md). */
private fun taskModel(current: AppSettings, conversation: Conversation, runsOn: ModelRef?): ProviderConfig? =
    runsOn?.let { r -> dev.locus.core.model.PlanRun.available(current, r)?.let { chatProvider(it, conversation.copy(modelOverride = r.model)) } }
        ?: current.provider(conversation.providerId)?.let { chatProvider(it, conversation) }

/** Why [limits]' cost limit is off for a task on [chat] ([chatPrice] its price, null when unknown); null when it applies or there's none. */
private fun costUnavailable(limits: TaskBudget, current: AppSettings, chat: ProviderConfig?, chatPrice: dev.locus.core.model.ModelPrice?): String? = when {
    limits.costUsd == null -> null
    !current.modelCatalog -> COST_NEEDS_CATALOG
    chatPrice == null -> "models.dev lists no price for ${chat?.model ?: "this model"}, so the cost limit is off."
    else -> null
}
