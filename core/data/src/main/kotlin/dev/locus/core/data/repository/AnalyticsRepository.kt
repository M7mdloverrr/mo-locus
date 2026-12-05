package dev.locus.core.data.repository

import dev.locus.core.data.tasks.TaskRepository
import dev.locus.core.database.AuditDao
import dev.locus.core.database.AuditStatRow
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.MessageDao
import dev.locus.core.database.MessageStatRow
import dev.locus.core.database.UsageEventDao
import dev.locus.core.database.UsageEventEntity
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.TASK_BUDGET_ENTRY
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.UsageSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

enum class AnalyticsPeriod(val days: Int?) { Week(7), Month(30), All(null) }

/** Tokens over a span. [input] already includes cached input (every adapter reports it that way). */
data class TokenTotals(
    val input: Long = 0,
    /** Reasoning included. */
    val output: Long = 0,
    val cacheRead: Long = 0,
    val cacheWrite: Long = 0,
    /** The part of [output] providers reported as reasoning (thinking). */
    val reasoning: Long = 0,
    /** The part of [cacheWrite] kept for an hour (Anthropic's frozen prefix). */
    val cacheWrite1h: Long = 0,
) {
    val total: Long get() = input + output

    /** Share of input tokens served from the provider's prompt cache, or null with no input. */
    val cachedShare: Float? get() = if (input > 0) cacheRead.toFloat() / input else null

    operator fun plus(u: TokenUsage) = TokenTotals(
        input + u.input, output + u.output, cacheRead + u.cacheRead, cacheWrite + u.cacheWrite, reasoning + u.reasoning, cacheWrite1h + u.cacheWrite1h,
    )
}

/** One bar of the charts: a day, or a week when the span is long. */
data class UsageBucket(
    val start: Long,
    val tokens: TokenTotals = TokenTotals(),
    val requests: Int = 0,
    val toolCalls: Int = 0,
    val toolFailures: Int = 0,
)

/**
 * Usage per provider and model: the one stored with each reply and side request (database v9), or for
 * older replies, the one their chat uses now.
 */
data class ModelUsage(
    val providerId: String?,
    val providerName: String,
    val providerUrl: String,
    val model: String,
    val onDevice: Boolean,
    /** The provider's API, for looking the model up in the models.dev catalogue; null for a removed provider. */
    val format: ApiFormat? = null,
    val tokens: Long,
    val requests: Int,
)

/** Tokens and requests for one [UsageSource]: "Where tokens went". */
data class SourceUsage(val source: UsageSource, val tokens: Long, val requests: Int)

data class ToolTiming(val name: String, val calls: Int, val failures: Int, val avgMs: Long, val p95Ms: Long)

data class ToolStats(
    val calls: Int = 0,
    /** Ran and returned an error, or the model sent invalid input. Denials are not failures. */
    val failures: Int = 0,
    val autoAllowed: Int = 0,
    val userApproved: Int = 0,
    val denied: Int = 0,
    val invalid: Int = 0,
    /** Slowest first, timed on calls that ran without asking (approved calls include the wait for you). */
    val slowest: List<ToolTiming> = emptyList(),
) {
    val successRate: Float? get() = (calls - denied).takeIf { it > 0 }?.let { 1f - failures.toFloat() / it }
}

data class ChatUsage(val conversationId: String, val title: String, val tokens: Long, val requests: Int, val toolCalls: Int)

data class TaskRuns(val title: String, val runs: Int, val lastRunAt: Long?, val enabled: Boolean?)

data class AnalyticsReport(
    val period: AnalyticsPeriod,
    val from: Long,
    val to: Long,
    /** 1 for daily bars, 7 for weekly. */
    val bucketDays: Int,
    val buckets: List<UsageBucket>,
    val tokens: TokenTotals,
    val requests: Int,
    /**
     * How long replies took: the stored time from request to finished turn (v9), or for older replies
     * the time since the message they answer, a proxy.
     */
    val replyMedianMs: Long?,
    val replyP95Ms: Long?,
    /** Time to the first streamed output, from replies that stored it (v9); null when none did. */
    val firstTokenMedianMs: Long? = null,
    val firstTokenP95Ms: Long? = null,
    val models: List<ModelUsage>,
    /** Chat replies, helpers and side requests, most tokens first; only sources that were used. */
    val sources: List<SourceUsage> = emptyList(),
    val tools: ToolStats,
    val chats: List<ChatUsage>,
    val tasks: List<TaskRuns>,
    val taskRuns: Int,
    /** Estimated spend from models.dev prices (see [CostReport]). */
    val cost: CostReport = CostReport(),
) {
    val isEmpty: Boolean get() = requests == 0 && tools.calls == 0 && taskRuns == 0
}

/**
 * An estimated spend: what the requests with a known price cost, and how many had none. Requests with
 * no price (or no token counts) are never counted as free: with none priced the spend is [unknown],
 * and with some priced the sum is a floor ([partial]).
 */
data class CostEstimate(val usd: Double = 0.0, val priced: Int = 0, val unpriced: Int = 0) {
    val requests: Int get() = priced + unpriced

    /** Requests ran but none had a price: the spend is unknown, not zero. */
    val unknown: Boolean get() = unpriced > 0 && priced == 0

    /** Some requests had no price, so [usd] is at least what was spent. */
    val partial: Boolean get() = unpriced > 0 && priced > 0

    /** This estimate with one more request, of [cost] dollars or null for an unknown price. */
    operator fun plus(cost: Double?): CostEstimate = if (cost == null) copy(unpriced = unpriced + 1) else copy(usd = usd + cost, priced = priced + 1)
}

/** Estimated spend for one model ([providerId], [model]); [providerName] for display. */
data class ModelCost(val providerId: String?, val providerName: String, val model: String, val cost: CostEstimate)

/** Estimated spend for one [UsageSource]: chat replies, helpers, the reviewer, titles… */
data class SourceCost(val source: UsageSource, val cost: CostEstimate)

/**
 * Estimated spend, from the opt-in models.dev prices that budgets and task receipts use (1-hour cache
 * writes and long-context prices included, see [ModelPrice.cost]). A reply a backup model wrote is
 * priced as that model, since each reply stores the model that answered.
 */
data class CostReport(
    /** Whether models.dev prices are on (Settings → Models). Off: every estimate is unknown. */
    val pricesOn: Boolean = false,
    /** Today, the last 7 days and the last 30 days, whatever the selected period. */
    val today: CostEstimate = CostEstimate(),
    val week: CostEstimate = CostEstimate(),
    val month: CostEstimate = CostEstimate(),
    /** The selected period, and each of its chart bars (as [AnalyticsReport.buckets]). */
    val period: CostEstimate = CostEstimate(),
    val buckets: List<CostEstimate> = emptyList(),
    /** In the selected period, most spent first; a model or source without prices comes last. */
    val models: List<ModelCost> = emptyList(),
    val sources: List<SourceCost> = emptyList(),
)

/**
 * Prices by (provider id, model id), as budgets and receipts look them up: from the models.dev
 * catalogue when it's on, none otherwise. A model running on the phone costs nothing.
 */
internal fun priceLookup(settings: AppSettings, catalog: ModelCatalogIndex?): PriceLookup = { providerId, model ->
    // A removed provider's requests are unpriced, not priced as the default provider's; a request that
    // stored no provider (before v9) is the default one's, as the budget assumes.
    (if (providerId == null) settings.provider(null) else settings.providers.firstOrNull { it.id == providerId })?.let { p ->
        if (p.format == ApiFormat.ON_DEVICE) ModelPrice(input = 0.0, output = 0.0)
        else catalog?.takeIf { settings.modelCatalog }?.lookup(p.baseUrl, p.format, model?.ifBlank { null } ?: p.model)?.price
    }
}

/**
 * Today's usage across every provider (the usage widget): [tokens] and [requests] as Insights totals them,
 * and the estimated [cost] from models.dev prices, [pricesOn] when those are switched on. [week] is the
 * last seven days, oldest first and today last, and [weekCost] their spend (Insights' 7-day window).
 */
data class UsageToday(
    val tokens: Long = 0,
    val requests: Int = 0,
    val cost: CostEstimate = CostEstimate(),
    val pricesOn: Boolean = false,
    val week: List<UsageDay> = emptyList(),
    val weekCost: CostEstimate = CostEstimate(),
)

/** One day of [UsageToday.week]: its tokens and requests as Insights' daily bars count them, and its spend. */
data class UsageDay(val tokens: Long = 0, val requests: Int = 0, val cost: CostEstimate = CostEstimate())

/**
 * The start of each local day, in epoch millis: today's at once, then the next one at each midnight while
 * collected. A delay, not polling: one wake-up a day.
 */
internal fun dayStarts(zone: ZoneId, clock: () -> Long = System::currentTimeMillis): Flow<Long> = kotlinx.coroutines.flow.flow {
    while (true) {
        val today = Instant.ofEpochMilli(clock()).atZone(zone).toLocalDate()
        emit(today.atStartOfDay(zone).toInstant().toEpochMilli())
        val next = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        kotlinx.coroutines.delay((next - clock()).coerceAtLeast(1_000L))
    }
}

/** Read-only usage figures computed from the local database: tokens, requests, tools and tasks. */
@Singleton
class AnalyticsRepository @Inject constructor(
    private val messages: MessageDao,
    private val audit: AuditDao,
    private val conversations: ConversationDao,
    private val settings: SettingsRepository,
    private val tasks: TaskRepository,
    private val usageEvents: UsageEventDao,
    private val directory: ModelDirectory,
) {
    /**
     * Live report for [period], re-computed as chats and tool calls land. Each new state of the database is
     * built at most once, newest first ([conflate]): a chat that keeps writing while Insights is open never
     * holds the report back (a debounce would wait for a quiet half second that never comes), and states that
     * arrive while a report is being built are skipped for the latest one.
     */
    fun report(period: AnalyticsPeriod, zone: ZoneId = ZoneId.systemDefault()): Flow<AnalyticsReport> {
        val now = System.currentTimeMillis()
        val since = period.days?.let { LocalDate.now(zone).minusDays(it - 1L).atStartOfDay(zone).toInstant().toEpochMilli() } ?: 0L
        // Requests are read back at least 30 days, for the spend's month window; everything else uses [since].
        val requestsSince = minOf(since, LocalDate.now(zone).minusDays(COST_DAYS - 1L).atStartOfDay(zone).toInstant().toEpochMilli())
        return combine(
            combine(messages.observeStats(requestsSince), usageEvents.observeSince(requestsSince), directory.catalog, ::Triple),
            audit.observeStats(since),
            conversations.observeAll(),
            settings.settings,
            tasks.tasks,
        ) { (m, e, catalog), a, c, s, t -> ReportInputs(m, e, catalog, a, c, s, t) }
            .distinctUntilChanged()
            .conflate()
            // The spend's windows end now, not when the screen opened: a request made while Insights is open counts today.
            .map { i -> buildReport(period, since, maxOf(now, System.currentTimeMillis()), i.messages, i.audit, i.conversations, i.settings, i.tasks, zone, i.events, priceLookup(i.settings, i.catalog), i.settings.modelCatalog) }
            .flowOn(Dispatchers.Default)
    }

    /** What a report is built from; equal inputs build the same report, so a repeated database emission is skipped. */
    private data class ReportInputs(
        val messages: List<MessageStatRow>,
        val events: List<UsageEventEntity>,
        val catalog: ModelCatalogIndex?,
        val audit: List<AuditStatRow>,
        val conversations: List<ConversationEntity>,
        val settings: AppSettings,
        val tasks: List<ScheduledTask>,
    )

    /**
     * Today's usage across every provider and source, counted exactly as Insights counts it ([buildReport]'s
     * daily bars and `cost.today`), and the last seven days, for the usage widget. Reads only the week's
     * requests, starts over at local midnight while collected, and re-computes as requests land, newest
     * state first (see [report]).
     *
     * The prices come from [ModelDirectory.catalog], which holds the catalogue only once something in this
     * process has loaded it (a chat screen, Insights, a run with a budget). A process started for the widget
     * alone had none, so every request was unpriced and the widget said "cost unknown" until Al-Musaed was
     * opened; collecting this loads the saved copy first ([ModelDirectory.index], no network wait).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun today(zone: ZoneId = ZoneId.systemDefault()): Flow<UsageToday> = dayStarts(zone).onStart { directory.index() }.flatMapLatest { from ->
        val weekFrom = Instant.ofEpochMilli(from).atZone(zone).toLocalDate().minusDays(WEEK_DAYS - 1L).atStartOfDay(zone).toInstant().toEpochMilli()
        combine(messages.observeStats(weekFrom), usageEvents.observeSince(weekFrom), directory.catalog, settings.settings) { m, e, catalog, s -> TodayInputs(weekFrom, m, e, catalog, s) }
            .distinctUntilChanged()
            .conflate()
            .map { i ->
                // No chats or tool log: the week's rows all store their provider and model (v9), and only totals are read.
                val report = buildReport(AnalyticsPeriod.Week, i.from, System.currentTimeMillis(), i.messages, emptyList(), emptyList(), i.settings, emptyList(), zone, i.events, priceLookup(i.settings, i.catalog), i.settings.modelCatalog)
                usageToday(report, i.settings.modelCatalog)
            }
    }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)

    private data class TodayInputs(
        val from: Long,
        val messages: List<MessageStatRow>,
        val events: List<UsageEventEntity>,
        val catalog: ModelCatalogIndex?,
        val settings: AppSettings,
    )

    internal companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private const val SCHEDULED_PREFIX = "Scheduled: "
        private const val MAX_REPLY_GAP_MS = 15 * 60 * 1000L

        /** Insights lists the chats that used most, this many. */
        private const val TOP_CHATS = 5

        /** The spend's longest window, in days: requests are read back at least this far. */
        const val COST_DAYS = 30

        /** The usage widget's week, in days, today included. */
        const val WEEK_DAYS = 7

        /** The usage widget's figures from a one-week [report] whose last daily bar is today. */
        fun usageToday(report: AnalyticsReport, pricesOn: Boolean): UsageToday {
            val week = report.buckets.mapIndexed { i, b -> UsageDay(b.tokens.total, b.requests, report.cost.buckets.getOrElse(i) { CostEstimate() }) }
            val today = week.lastOrNull() ?: UsageDay()
            return UsageToday(today.tokens, today.requests, report.cost.today, pricesOn, week, report.cost.week)
        }

        fun buildReport(
            period: AnalyticsPeriod,
            since: Long,
            now: Long,
            /** Messages since [since], or earlier (for the spend's windows): only those since [since] count elsewhere. */
            messageRows: List<MessageStatRow>,
            audit: List<AuditStatRow>,
            conversations: List<ConversationEntity>,
            settings: AppSettings,
            tasks: List<ScheduledTask>,
            zone: ZoneId,
            eventRows: List<UsageEventEntity> = emptyList(),
            price: PriceLookup = { _, _ -> null },
            pricesOn: Boolean = false,
        ): AnalyticsReport {
            val messages = messageRows.filter { it.createdAt >= since }
            val events = eventRows.filter { it.createdAt >= since }
            val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            val scheduled = conversations.filter { it.title.startsWith(SCHEDULED_PREFIX) && it.createdAt >= since }
            val bars = Bars(firstDay(period, today, zone, messages, events, audit, scheduled), today, zone)
            val keys = ReportKeys(settings, conversations)
            val pricing = Pricing(price)
            val tally = RequestTally(bars, keys, pricing).apply { countReplies(messages); countEvents(events) }
            val spend = SpendWindows(today, zone, now).apply { countAll(messageRows, eventRows, keys, pricing) }
            val tools = ToolTally(bars, audit)
            return AnalyticsReport(
                period = period,
                from = bars.bucketStartMillis.first(),
                to = now,
                bucketDays = bars.bucketDays,
                buckets = (0 until bars.count).map { i ->
                    UsageBucket(bars.bucketStartMillis[i], tally.bucketTokens[i], tally.bucketRequests[i], tools.bucketTools[i], tools.bucketFailures[i])
                },
                tokens = tally.totals,
                requests = tally.requests,
                replyMedianMs = tally.replyTimes.takeIf { it.isNotEmpty() }?.let { percentile(it, 0.5) },
                replyP95Ms = tally.replyTimes.takeIf { it.isNotEmpty() }?.let { percentile(it, 0.95) },
                firstTokenMedianMs = tally.firstTokenTimes.takeIf { it.isNotEmpty() }?.let { percentile(it, 0.5) },
                firstTokenP95Ms = tally.firstTokenTimes.takeIf { it.isNotEmpty() }?.let { percentile(it, 0.95) },
                models = tally.models(),
                sources = tally.sources(),
                tools = tools.stats(),
                chats = topChats(keys, tally, tools),
                tasks = taskRows(tasks, scheduled),
                taskRuns = scheduled.size,
                cost = tally.costReport(pricesOn, spend),
            )
        }

        /** The report's first day: the period's, or for "All" the first day with anything in it. */
        private fun firstDay(
            period: AnalyticsPeriod,
            today: LocalDate,
            zone: ZoneId,
            messages: List<MessageStatRow>,
            events: List<UsageEventEntity>,
            audit: List<AuditStatRow>,
            scheduled: List<ConversationEntity>,
        ): LocalDate = period.days?.let { today.minusDays(it - 1L) }
            ?: listOfNotNull(messages.minOfOrNull { it.createdAt }, events.minOfOrNull { it.createdAt }, audit.minOfOrNull { it.startedAt }, scheduled.minOfOrNull { it.createdAt })
                .minOrNull()?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() } ?: today

        /** The report's bars, from [firstDay] to [today]: a day each, or a week each past 60 days. */
        private class Bars(firstDay: LocalDate, today: LocalDate, zone: ZoneId) {
            private val spanDays = (today.toEpochDay() - firstDay.toEpochDay() + 1).toInt().coerceAtLeast(1)
            val bucketDays = if (spanDays > 60) 7 else 1
            // Buckets end today; weekly buckets are aligned so the last one ends today.
            val count = (spanDays + bucketDays - 1) / bucketDays
            private val starts = (0 until count).map { i -> today.minusDays(((count - 1 - i) * bucketDays + bucketDays - 1).toLong()) }
            val bucketStartMillis = starts.map { it.atStartOfDay(zone).toInstant().toEpochMilli() }
            fun bucketOf(t: Long): Int {
                val i = bucketStartMillis.indexOfLast { it <= t }
                return i.coerceAtLeast(0)
            }
        }

        /** What requests and tool calls are filed under: providers and chats by id. */
        private class ReportKeys(private val settings: AppSettings, conversations: List<ConversationEntity>) {
            val byConversation = conversations.associateBy { it.id }
            fun exactProvider(id: String?) = settings.providers.firstOrNull { it.id == id }

            /**
             * The stored provider and model; for rows from before v9, what the chat would run on now (its
             * provider, or the default one it falls back to, and its override, else the provider's model).
             * Either way the id is one a provider had, so a missing one below means it was removed.
             */
            fun modelKey(providerId: String?, model: String?, c: ConversationEntity?): Pair<String?, String> =
                if (providerId != null || model != null) providerId to (model ?: exactProvider(providerId)?.model.orEmpty())
                else settings.provider(c?.providerId).let { p -> p?.id to (c?.modelOverride ?: p?.model.orEmpty()) }

            // Helper (sub-agent) chats are hidden; their work counts toward the chat that started them.
            fun owner(id: String): String = byConversation[id]?.parentConversationId?.takeIf { it in byConversation } ?: id
        }

        // Each request's usage is decoded once and each model's price looked up once: a report reads every
        // request of the last 30 days, often thousands, and is rebuilt as requests land.
        private class Pricing(private val price: PriceLookup) {
            private val usages = java.util.IdentityHashMap<Any, TokenUsage?>()
            private val prices = HashMap<Pair<String?, String>, ModelPrice?>()
            private fun usageOf(usageJson: String?) = usageJson?.let { runCatching { json.decodeFromString(TokenUsage.serializer(), it) }.getOrNull() }
            fun usageFor(row: Any, usageJson: String?): TokenUsage? =
                if (usages.containsKey(row)) usages[row] else usageOf(usageJson).also { usages[row] = it }
            private fun priceOf(model: Pair<String?, String>): ModelPrice? =
                if (prices.containsKey(model)) prices[model] else price(model.first, model.second.ifBlank { null }).also { prices[model] = it }
            /** One request's estimated cost; null when its model has no known price or it has no token counts. */
            fun costOf(model: Pair<String?, String>, usage: TokenUsage?): Double? =
                usage?.let { u -> priceOf(model)?.cost(u) }
        }

        /** The period's requests: totals, per bar, chat, model and source, their spend, and reply times. */
        private class RequestTally(private val bars: Bars, private val keys: ReportKeys, private val pricing: Pricing) {
            val bucketTokens = Array(bars.count) { TokenTotals() }
            val bucketRequests = IntArray(bars.count)
            val chatTokens = HashMap<String, Long>()
            val chatRequests = HashMap<String, Int>()
            // Keyed by (provider, model).
            private val providerTokens = HashMap<Pair<String?, String>, Long>()
            private val providerRequests = HashMap<Pair<String?, String>, Int>()
            private val sourceTokens = HashMap<UsageSource, Long>()
            private val sourceRequests = HashMap<UsageSource, Int>()
            private val bucketCost = Array(bars.count) { CostEstimate() }
            private var periodCost = CostEstimate()
            private val modelCost = HashMap<Pair<String?, String>, CostEstimate>()
            private val sourceCost = HashMap<UsageSource, CostEstimate>()
            var totals = TokenTotals()
            var requests = 0
            val replyTimes = ArrayList<Long>()
            val firstTokenTimes = ArrayList<Long>()

            /** One billed request: see [count]. */
            private fun countOne(at: Long, conversationId: String?, model: Pair<String?, String>, source: UsageSource, usage: TokenUsage?) {
                requests++
                val b = bars.bucketOf(at)
                bucketRequests[b]++
                conversationId?.let { chatRequests.merge(it, 1, Int::plus) }
                providerRequests.merge(model, 1, Int::plus)
                sourceRequests.merge(source, 1, Int::plus)
                val cost = pricing.costOf(model, usage)
                periodCost += cost
                bucketCost[b] = bucketCost[b] + cost
                modelCost[model] = (modelCost[model] ?: CostEstimate()) + cost
                sourceCost[source] = (sourceCost[source] ?: CostEstimate()) + cost
                if (usage == null) return
                totals += usage
                bucketTokens[b] = bucketTokens[b] + usage
                conversationId?.let { chatTokens.merge(it, usage.context.toLong(), Long::plus) }
                providerTokens.merge(model, usage.context.toLong(), Long::plus)
                sourceTokens.merge(source, usage.context.toLong(), Long::plus)
            }

            /**
             * Counts one model request everywhere it shows up: totals, its bar, its chat, its model and its source.
             * A summary the provider wrote inside the request ([TokenUsage.serverCompaction]) was billed as one
             * more request: it's counted on its own, under "compaction".
             */
            private fun count(at: Long, conversationId: String?, model: Pair<String?, String>, source: UsageSource, all: TokenUsage?) {
                countOne(at, conversationId, model, source, all?.withoutCompaction)
                all?.serverCompaction?.let { countOne(at, conversationId, model, UsageSource.COMPACTION, it) }
            }

            /** The period's replies, counted and timed. */
            fun countReplies(messages: List<MessageStatRow>) {
                val lastAt = HashMap<String, Long>()
                for (row in messages) {
                    val previous = lastAt.put(row.conversationId, row.createdAt)
                    if (row.role != "ASSISTANT") continue
                    val chat = keys.byConversation[row.conversationId]
                    val source = if (chat?.parentConversationId != null) UsageSource.HELPER else UsageSource.CHAT
                    count(row.createdAt, row.conversationId, keys.modelKey(row.providerId, row.model, chat), source, pricing.usageFor(row, row.usageJson))
                    val totalMs = row.totalMs
                    if (totalMs != null) {
                        replyTimes += totalMs
                        row.firstTokenMs?.let(firstTokenTimes::add)
                    } else {
                        // Before v9: timed from the message it answers (its parent), so a regenerated reply isn't timed from another branch.
                        (row.parentCreatedAt ?: previous)?.let { from -> (row.createdAt - from).takeIf { it in 0..MAX_REPLY_GAP_MS }?.let(replyTimes::add) }
                    }
                }
            }

            /** The period's side requests. */
            fun countEvents(events: List<UsageEventEntity>) {
                for (e in events) {
                    count(e.createdAt, e.conversationId, keys.modelKey(e.providerId, e.model, null), UsageSource.parse(e.source), pricing.usageFor(e, e.usageJson))
                }
            }

            fun models(): List<ModelUsage> = (providerRequests.keys + providerTokens.keys).map { id ->
                val p = keys.exactProvider(id.first)
                ModelUsage(
                    providerId = id.first,
                    // A provider removed since: the stored model still names what answered.
                    providerName = p?.name ?: if (id.second.isBlank()) "Removed model" else "a removed provider",
                    providerUrl = p?.baseUrl.orEmpty(),
                    model = id.second,
                    onDevice = p?.format == ApiFormat.ON_DEVICE,
                    format = p?.format,
                    tokens = providerTokens[id] ?: 0,
                    requests = providerRequests[id] ?: 0,
                )
            }.sortedWith(compareByDescending<ModelUsage> { it.tokens }.thenByDescending { it.requests })

            fun sources(): List<SourceUsage> = sourceRequests.keys.map { SourceUsage(it, sourceTokens[it] ?: 0, sourceRequests[it] ?: 0) }
                .sortedWith(compareByDescending<SourceUsage> { it.tokens }.thenByDescending { it.requests })

            fun costReport(pricesOn: Boolean, spend: SpendWindows) = CostReport(
                pricesOn = pricesOn,
                today = spend.todayCost,
                week = spend.weekCost,
                month = spend.monthCost,
                period = periodCost,
                buckets = bucketCost.toList(),
                models = modelCost.map { (id, c) ->
                    ModelCost(id.first, keys.exactProvider(id.first)?.name ?: "a removed provider", id.second, c)
                }.sortedWith(compareBy(byCost) { it.cost }),
                sources = sourceCost.map { (src, c) -> SourceCost(src, c) }.sortedWith(compareBy(byCost) { it.cost }),
            )
        }

        /** Most spent first; unknown ones (nothing priced) last, by how many requests they made. */
        private val byCost = compareByDescending<CostEstimate> { it.priced > 0 }.thenByDescending { it.usd }.thenByDescending { it.requests }

        // The spend's fixed windows (today, 7 and 30 days, ending today), from every request read.
        private class SpendWindows(private val today: LocalDate, private val zone: ZoneId, private val now: Long) {
            private fun dayStart(daysBack: Long) = today.minusDays(daysBack).atStartOfDay(zone).toInstant().toEpochMilli()
            private val todayFrom = dayStart(0)
            private val weekFrom = dayStart(6)
            private val monthFrom = dayStart(COST_DAYS - 1L)
            var todayCost = CostEstimate()
            var weekCost = CostEstimate()
            var monthCost = CostEstimate()
            private fun window(at: Long, model: Pair<String?, String>, usage: TokenUsage?, pricing: Pricing) {
                if (at < monthFrom || at > now) return
                val cost = pricing.costOf(model, usage)
                monthCost += cost
                if (at >= weekFrom) weekCost += cost
                if (at >= todayFrom) todayCost += cost
            }

            fun countAll(messageRows: List<MessageStatRow>, eventRows: List<UsageEventEntity>, keys: ReportKeys, pricing: Pricing) {
                messageRows.filter { it.role == "ASSISTANT" }.forEach { row -> window(row.createdAt, keys.modelKey(row.providerId, row.model, keys.byConversation[row.conversationId]), pricing.usageFor(row, row.usageJson), pricing) }
                eventRows.forEach { e -> window(e.createdAt, keys.modelKey(e.providerId, e.model, null), pricing.usageFor(e, e.usageJson), pricing) }
            }
        }

        /** The period's tool calls: by decision, per bar, chat and tool, and the auto-allowed ones' timings. */
        private class ToolTally(bars: Bars, audit: List<AuditStatRow>) {
            val bucketTools = IntArray(bars.count)
            val bucketFailures = IntArray(bars.count)
            val chatTools = HashMap<String, Int>()
            private var failures = 0
            private var auto = 0
            private var approved = 0
            private var denied = 0
            private var invalid = 0
            private val durations = HashMap<String, MutableList<Long>>()
            private val toolCalls = HashMap<String, Int>()
            private val toolFailures = HashMap<String, Int>()
            // A task's budget entries (a pause, its answer, the total) are in the log but aren't tool calls.
            private val toolRows = audit.filter { it.toolName != TASK_BUDGET_ENTRY }

            init {
                for (row in toolRows) {
                    val decision = runCatching { ApprovalDecision.valueOf(row.decision) }.getOrNull()
                    val failed = decision == ApprovalDecision.INVALID_INPUT ||
                        (row.isError && (decision == ApprovalDecision.AUTO_ALLOWED || decision == ApprovalDecision.USER_APPROVED || decision == ApprovalDecision.REVIEWER_ALLOWED || decision == ApprovalDecision.REMEMBERED_ALLOWED))
                    countDecision(decision)
                    if (failed) failures++
                    val b = bars.bucketOf(row.startedAt)
                    bucketTools[b]++
                    if (failed) bucketFailures[b]++
                    chatTools.merge(row.conversationId, 1, Int::plus)
                    toolCalls.merge(row.toolName, 1, Int::plus)
                    if (failed) toolFailures.merge(row.toolName, 1, Int::plus)
                    if (decision == ApprovalDecision.AUTO_ALLOWED) {
                        durations.getOrPut(row.toolName) { ArrayList() } += (row.finishedAt - row.startedAt).coerceAtLeast(0)
                    }
                }
            }

            private fun countDecision(decision: ApprovalDecision?) {
                when (decision) {
                    ApprovalDecision.AUTO_ALLOWED, ApprovalDecision.REVIEWER_ALLOWED, ApprovalDecision.REMEMBERED_ALLOWED -> auto++
                    ApprovalDecision.USER_APPROVED -> approved++
                    ApprovalDecision.USER_DENIED, ApprovalDecision.POLICY_DENIED, ApprovalDecision.REVIEWER_DENIED -> denied++
                    ApprovalDecision.INVALID_INPUT -> invalid++
                    // Not run yet: waiting in Needs you, where the user's answer is counted if it runs.
                    ApprovalDecision.PROPOSED, null -> Unit
                }
            }

            fun stats(): ToolStats {
                val slowest = durations.map { (name, list) ->
                    ToolTiming(name, toolCalls[name] ?: list.size, toolFailures[name] ?: 0, list.average().toLong(), percentile(list, 0.95))
                }.sortedByDescending { it.p95Ms }.take(5)
                return ToolStats(toolRows.size,failures, auto, approved, denied, invalid, slowest)
            }
        }

        /** The five chats that used most, each with its helpers' requests and tool calls. */
        private fun topChats(keys: ReportKeys, tally: RequestTally, tools: ToolTally): List<ChatUsage> {
            val (chatTokens, chatRequests, chatTools) = Triple(tally.chatTokens, tally.chatRequests, tools.chatTools)
            return (chatRequests.keys + chatTools.keys).groupBy(keys::owner).mapNotNull { (id, ids) ->
                val c = keys.byConversation[id]?.takeIf { !it.hidden } ?: return@mapNotNull null
                ChatUsage(id, c.title, ids.sumOf { chatTokens[it] ?: 0 }, ids.sumOf { chatRequests[it] ?: 0 }, ids.sumOf { chatTools[it] ?: 0 })
            }.sortedWith(compareByDescending<ChatUsage> { it.tokens }.thenByDescending { it.requests + it.toolCalls }).take(TOP_CHATS)
        }

        /** Every task and every task that ran in the period, most runs first. */
        private fun taskRows(tasks: List<ScheduledTask>, scheduled: List<ConversationEntity>): List<TaskRuns> {
            val runsByTitle = scheduled.groupBy { it.title.removePrefix(SCHEDULED_PREFIX).substringBeforeLast(" · ") }
            return (tasks.map { it.title } + runsByTitle.keys).distinct().map { title ->
                val task = tasks.firstOrNull { it.title == title }
                TaskRuns(title, runsByTitle[title]?.size ?: 0, task?.lastRunAt ?: runsByTitle[title]?.maxOf { it.createdAt }, task?.enabled)
            }.sortedWith(compareByDescending<TaskRuns> { it.runs }.thenByDescending { it.lastRunAt ?: 0L })
        }

        /** Nearest-rank percentile. */
        fun percentile(values: List<Long>, p: Double): Long {
            if (values.isEmpty()) return 0
            val sorted = values.sorted()
            val rank = kotlin.math.ceil(p * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }
    }
}
