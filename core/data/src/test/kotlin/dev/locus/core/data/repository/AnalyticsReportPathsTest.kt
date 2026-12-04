package dev.locus.core.data.repository

import dev.locus.core.database.AuditStatRow
import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.MessageStatRow
import dev.locus.core.database.UsageEventEntity
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.UsageSource
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Paths of [AnalyticsRepository.buildReport] that [AnalyticsReportTest] doesn't reach: spans, day boundaries, keys, tools, chats, tasks, ordering. */
class AnalyticsReportPathsTest {
    private val zone = ZoneOffset.UTC
    private val day = 24 * 60 * 60 * 1000L
    private val today = LocalDate.of(2026, 10, 31).atStartOfDay(zone).toInstant().toEpochMilli()
    private val now = today + 12 * 60 * 60 * 1000L
    private val week = today - 6 * day
    private val settings = AppSettings(
        providers = listOf(
            ProviderConfig("p", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-x"),
            ProviderConfig("q", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "gpt-y"),
            ProviderConfig("d", "On this phone", ApiFormat.ON_DEVICE, "", "gemma"),
        ),
        defaultProviderId = "q",
    )

    /** claude-x is priced (at any provider); nothing else is. */
    private val prices: PriceLookup = { _, model -> if (model == "claude-x") ModelPrice(input = 3.0, output = 15.0) else null }

    private fun chat(id: String, title: String = id, at: Long = today) =
        ConversationEntity(id = id, title = title, providerId = "p", systemPrompt = "", createdAt = at, updatedAt = at)

    private fun usage(input: Int, output: Int = 0) = """{"input":$input,"output":$output}"""

    private fun reply(chat: String, at: Long, tokens: String? = usage(100), provider: String? = "p", model: String? = "claude-x") =
        MessageStatRow(chat, "ASSISTANT", at, tokens, providerId = provider, model = model)

    private fun event(source: UsageSource, at: Long, tokens: String? = usage(100), provider: String? = "p", model: String? = "claude-x", chat: String? = "a") =
        UsageEventEntity(conversationId = chat, source = source.wire, createdAt = at, providerId = provider, model = model, usageJson = tokens, totalMs = 1)

    private fun report(
        period: AnalyticsPeriod = AnalyticsPeriod.Week,
        since: Long = week,
        messages: List<MessageStatRow> = emptyList(),
        audit: List<AuditStatRow> = emptyList(),
        chats: List<ConversationEntity> = listOf(chat("a")),
        tasks: List<ScheduledTask> = emptyList(),
        events: List<UsageEventEntity> = emptyList(),
        price: PriceLookup = prices,
        at: Long = now,
        zone: ZoneId = this.zone,
    ) = AnalyticsRepository.buildReport(period, since, at, messages, audit, chats, settings, tasks, zone, events, price, pricesOn = true)

    @Test
    fun `All starts on the first day anything happened, in weekly bars past 60 days`() {
        // The title 75 days ago is the first thing: 76 days, so 11 weekly bars, the last one ending today.
        val r = report(AnalyticsPeriod.All, 0, messages = listOf(reply("a", today - 70 * day + 1_000)), events = listOf(event(UsageSource.TITLE, today - 75 * day)))
        assertEquals(7, r.bucketDays)
        assertEquals(11, r.buckets.size)
        assertEquals(today - 76 * day, r.from)
        assertEquals(today - 69 * day, r.buckets[1].start)
        assertEquals(today - 6 * day, r.buckets.last().start)
        assertEquals(2, r.buckets[0].requests)
        assertEquals(11, r.cost.buckets.size)
        assertEquals(2, r.cost.buckets[0].priced)

        // Exactly 60 days stay daily.
        val sixty = report(AnalyticsPeriod.All, 0, messages = listOf(reply("a", today - 59 * day)))
        assertEquals(1, sixty.bucketDays)
        assertEquals(60, sixty.buckets.size)
        assertEquals(today - 59 * day, sixty.from)

        // A tool call or a scheduled run alone sets the first day too.
        val tool = report(AnalyticsPeriod.All, 0, audit = listOf(AuditStatRow("a", "run_command", "AUTO_ALLOWED", false, today - 3 * day, today - 3 * day)))
        assertEquals(4, tool.buckets.size)
        assertEquals(1, tool.buckets.first().toolCalls)
        val run = report(AnalyticsPeriod.All, 0, chats = listOf(chat("s", "Scheduled: News · 1", at = today - 2 * day)))
        assertEquals(3, run.buckets.size)
    }

    @Test
    fun `All with nothing in it is one empty bar for today`() {
        val r = report(AnalyticsPeriod.All, 0, chats = emptyList())
        assertTrue(r.isEmpty)
        assertEquals(1, r.bucketDays)
        assertEquals(listOf(UsageBucket(today)), r.buckets)
        assertEquals(today, r.from)
        assertEquals(now, r.to)
        assertNull(r.replyMedianMs)
        assertNull(r.replyP95Ms)
        assertNull(r.firstTokenMedianMs)
        assertEquals(emptyList(), r.models)
        assertEquals(emptyList(), r.sources)
        assertEquals(ToolStats(), r.tools)
        assertNull(r.tools.successRate)
        assertEquals(emptyList(), r.chats)
        assertEquals(emptyList(), r.tasks)
        assertEquals(CostReport(pricesOn = true, buckets = listOf(CostEstimate())), r.cost)
    }

    @Test
    fun `days are local days, a 25-hour one included, and today's spend starts at local midnight`() {
        val ny = ZoneId.of("America/New_York")
        fun at(d: Int, h: Int, m: Int = 0) = LocalDateTime.of(2026, 11, d, h, m).atZone(ny).toInstant().toEpochMilli()
        val midnight = LocalDate.of(2026, 11, 2).atStartOfDay(ny).toInstant().toEpochMilli()
        val since = LocalDate.of(2026, 10, 27).atStartOfDay(ny).toInstant().toEpochMilli()
        val messages = listOf(
            reply("a", at(1, 0) - 1, usage(1_000_000)),
            // 1 November ends daylight saving time: the day is 25 hours long.
            reply("a", at(1, 23, 30), usage(1_000_000)),
            reply("a", midnight, usage(1_000_000)),
        )
        val r = report(since = since, messages = messages, at = at(2, 12), zone = ny)
        assertEquals((27..31).map { LocalDate.of(2026, 10, it) } + (1..2).map { LocalDate.of(2026, 11, it) }, r.buckets.map { java.time.Instant.ofEpochMilli(it.start).atZone(ny).toLocalDate() })
        assertTrue(r.buckets.all { java.time.Instant.ofEpochMilli(it.start).atZone(ny).toLocalTime() == java.time.LocalTime.MIDNIGHT })
        assertEquals(25 * 60 * 60 * 1000L, r.buckets[6].start - r.buckets[5].start)
        assertEquals(listOf(0, 0, 0, 0, 1, 1, 1), r.buckets.map { it.requests })
        assertEquals(3.0, r.cost.today.usd, 1e-9)
        assertEquals(1, r.cost.today.requests)
        assertEquals(9.0, r.cost.week.usd, 1e-9)
        val widget = AnalyticsRepository.usageToday(r, pricesOn = true)
        assertEquals(1, widget.requests)
        assertEquals(listOf(0, 0, 0, 0, 1, 1, 1), widget.week.map { it.requests })
        assertEquals(3.0, widget.cost.usd, 1e-9)
    }

    @Test
    fun `the spend's windows read every reply and side request up to now, the rest only the period`() {
        val messages = listOf(
            // Before the period: only the month window counts it.
            reply("a", today - 10 * day, usage(1_000_000)),
            // The month's first moment counts; a day older doesn't.
            reply("a", today - 29 * day, usage(1_000_000)),
            reply("a", today - 31 * day, usage(1_000_000)),
            // A user message is never a request, whatever it stores.
            MessageStatRow("a", "USER", today + 1_000, usage(1_000_000)),
            // After now: counted in the period, not in the windows.
            reply("a", now + 1_000, usage(1_000_000)),
        )
        val events = listOf(event(UsageSource.TITLE, today - 8 * day, usage(1_000_000)), event(UsageSource.TITLE, today + 2_000, usage(1_000_000)))
        val r = report(messages = messages, events = events)
        assertEquals(2, r.requests)
        assertEquals(CostEstimate(6.0, 2, 0), r.cost.period)
        assertEquals(CostEstimate(3.0, 1, 0), r.cost.today)
        assertEquals(CostEstimate(3.0, 1, 0), r.cost.week)
        assertEquals(CostEstimate(12.0, 4, 0), r.cost.month)
        assertEquals(2_000_000L, r.tokens.input)
    }

    @Test
    fun `requests are keyed by their stored provider and model, filled in from settings where missing`() {
        val looked = mutableListOf<Pair<String?, String?>>()
        val messages = listOf(
            // A provider without a model: that provider's model.
            reply("a", today + 1, usage(500), model = null),
            // A model without a provider.
            reply("a", today + 2, usage(400), provider = null, model = "gpt-z"),
            // A removed provider without a model.
            reply("a", today + 3, usage(300), provider = "gone", model = null),
            // Neither, in a chat that isn't there: the default provider's model.
            reply("x", today + 4, usage(200), provider = null, model = null),
            reply("a", today + 5, usage(50), provider = "d", model = "gemma"),
        )
        val events = listOf(event(UsageSource.OTHER, today + 6, usage(100), provider = null, model = null, chat = null))
        val r = report(messages = messages, events = events, price = { p, m -> looked += p to m; null })

        assertEquals(listOf("p" to "claude-x", null to "gpt-z", "gone" to null, "q" to "gpt-y", "d" to "gemma"), looked)
        assertEquals(
            listOf(
                ModelUsage("p", "Anthropic", "https://api.anthropic.com", "claude-x", false, ApiFormat.ANTHROPIC_MESSAGES, 500, 1),
                ModelUsage(null, "a removed provider", "", "gpt-z", false, null, 400, 1),
                ModelUsage("q", "OpenRouter", "https://openrouter.ai/api/v1", "gpt-y", false, ApiFormat.OPENAI_CHAT, 300, 2),
                ModelUsage("gone", "Removed model", "", "", false, null, 300, 1),
                ModelUsage("d", "On this phone", "", "gemma", true, ApiFormat.ON_DEVICE, 50, 1),
            ),
            r.models,
        )
        assertEquals(("q" to "gpt-y"), r.cost.models.first().let { it.providerId to it.model })
        assertEquals(
            mapOf(
                ("p" to "claude-x") to "Anthropic", (null to "gpt-z") to "a removed provider", ("q" to "gpt-y") to "OpenRouter",
                ("gone" to "") to "a removed provider", ("d" to "gemma") to "On this phone",
            ),
            r.cost.models.associate { (it.providerId to it.model) to it.providerName },
        )
        assertTrue(r.cost.models.all { it.cost.unknown })
    }

    @Test
    fun `a reply with unreadable counts is a request with no tokens and no price`() {
        val r = report(messages = listOf(reply("a", today + 1_000, "not json")))
        assertEquals(1, r.requests)
        assertEquals(TokenTotals(), r.tokens)
        assertEquals(CostEstimate(0.0, 0, 1), r.cost.period)
        assertEquals(CostEstimate(0.0, 0, 1), r.cost.today)
        assertEquals(listOf(SourceUsage(UsageSource.CHAT, 0, 1)), r.sources)
        assertEquals(0L to 1, r.models.single().let { it.tokens to it.requests })
        assertEquals(ChatUsage("a", "a", 0, 1, 0), r.chats.single())
    }

    @Test
    fun `tool calls are counted by decision, failures only where the call ran or was invalid`() {
        fun call(tool: String, decision: String, error: Boolean, start: Long = today, end: Long = today) = AuditStatRow("a", tool, decision, error, start, end)
        val audit = listOf(
            call("run_command", "AUTO_ALLOWED", true, end = today + 1_000),
            call("run_command", "REVIEWER_ALLOWED", true),
            call("read_file", "REMEMBERED_ALLOWED", false),
            call("write_file", "USER_APPROVED", true),
            call("delete_path", "POLICY_DENIED", true),
            call("delete_path", "REVIEWER_DENIED", false),
            call("bad_tool", "INVALID_INPUT", false),
            call("web_fetch", "PROPOSED", true),
            call("web_fetch", "SOMETHING_NEW", true),
            // Finished before it started: timed as 0.
            call("read_file", "AUTO_ALLOWED", false, start = today + 500, end = today + 100),
        )
        val r = report(audit = audit)
        assertEquals(10, r.tools.calls)
        assertEquals(4, r.tools.failures)
        assertEquals(4, r.tools.autoAllowed)
        assertEquals(1, r.tools.userApproved)
        assertEquals(2, r.tools.denied)
        assertEquals(1, r.tools.invalid)
        assertEquals(0.5f, r.tools.successRate!!, 1e-6f)
        assertEquals(UsageBucket(today, toolCalls = 10, toolFailures = 4), r.buckets.last())
        assertEquals(listOf(ToolTiming("run_command", 2, 2, 1_000, 1_000), ToolTiming("read_file", 2, 0, 0, 0)), r.tools.slowest)
        assertEquals(ChatUsage("a", "a", 0, 0, 10), r.chats.single())
    }

    @Test
    fun `the slowest five tools are timed by average and 95th percentile`() {
        val audit = (1..6).map { AuditStatRow("a", "t$it", "AUTO_ALLOWED", false, today, today + it * 100L) } +
            listOf(200L, 400L).map { AuditStatRow("a", "t1", "AUTO_ALLOWED", false, today, today + it) }
        val r = report(audit = audit)
        assertEquals(listOf("t6", "t5", "t4", "t1", "t3"), r.tools.slowest.map { it.name })
        assertEquals(ToolTiming("t1", 3, 0, 233, 400), r.tools.slowest[3])
    }

    @Test
    fun `older replies are timed from the chat's previous message, within 15 minutes`() {
        val gap = 15 * 60 * 1000L
        val messages = listOf(
            MessageStatRow("a", "USER", today, null),
            MessageStatRow("b", "USER", today + 1_000, null),
            // Timed before the message it answers: not timed.
            MessageStatRow("b", "ASSISTANT", today + 2_000, null, parentCreatedAt = today + 3_000),
            // From a's previous message, not b's.
            MessageStatRow("a", "ASSISTANT", today + 4_000, null),
            MessageStatRow("a", "ASSISTANT", today + 4_000 + gap + 1, null),
            MessageStatRow("a", "ASSISTANT", today + 4_000 + 2 * gap + 1, null),
            // A first-token time without a total is not used.
            MessageStatRow("a", "ASSISTANT", today + 9_000 + 2 * gap + 1, null, firstTokenMs = 100),
        )
        val r = report(messages = messages, chats = listOf(chat("a"), chat("b")))
        assertEquals(5_000L, r.replyMedianMs)
        assertEquals(gap, r.replyP95Ms)
        assertNull(r.firstTokenMedianMs)
        assertNull(r.firstTokenP95Ms)
        assertEquals(5, r.requests)
    }

    @Test
    fun `top chats fold helpers into their parent and leave hidden and unknown chats out`() {
        val chats = listOf(
            chat("a"), chat("h1").copy(parentConversationId = "a", hidden = true),
            chat("o").copy(parentConversationId = "missing"), chat("z").copy(hidden = true),
            chat("c1"), chat("c2"), chat("c3"), chat("c4"),
        )
        val messages = listOf(
            reply("a", today + 1, usage(100)), reply("h1", today + 2, usage(200)), reply("o", today + 3, usage(250)),
            reply("c1", today + 4, usage(50)), reply("c2", today + 5, usage(50)), reply("c3", today + 6, usage(40)),
            reply("c4", today + 7, usage(30)), reply("z", today + 8, usage(1_000)), reply("ghost", today + 9, usage(2_000)),
        )
        val audit = listOf(
            AuditStatRow("h1", "read_file", "AUTO_ALLOWED", false, today, today),
            AuditStatRow("c2", "read_file", "AUTO_ALLOWED", false, today, today),
            AuditStatRow("c2", "read_file", "AUTO_ALLOWED", false, today, today),
        )
        val r = report(messages = messages, audit = audit, chats = chats)
        assertEquals(
            listOf(ChatUsage("a", "a", 300, 2, 1), ChatUsage("o", "o", 250, 1, 0), ChatUsage("c2", "c2", 50, 1, 2), ChatUsage("c1", "c1", 50, 1, 0), ChatUsage("c3", "c3", 40, 1, 0)),
            r.chats,
        )
        assertEquals(mapOf(UsageSource.CHAT to (100L + 50 + 50 + 40 + 30 + 1_000 + 2_000), UsageSource.HELPER to 450L), r.sources.associate { it.source to it.tokens })
    }

    @Test
    fun `tasks list every task and every run in the period, most runs first`() {
        fun task(id: String, title: String, enabled: Boolean, lastRunAt: Long?) = ScheduledTask(id, title, "", 60, enabled, lastRunAt, null)
        val tasks = listOf(task("1", "News", true, today - 5 * day), task("2", "Idle", false, null))
        val chats = listOf(
            chat("n1", "Scheduled: News · 10/29/26, 9:00 AM", today - 2 * day),
            chat("n2", "Scheduled: News · 10/30/26, 9:00 AM", today - day),
            chat("o1", "Scheduled: Old · Mon · 9:00", today - 3 * day),
            chat("f1", "Scheduled: Fresh · 9:00", today - day),
            // Before the period: not a run.
            chat("g1", "Scheduled: Gone · 9:00", today - 8 * day),
            chat("plain", "Not scheduled", today),
        )
        val r = report(chats = chats, tasks = tasks)
        assertEquals(4, r.taskRuns)
        assertEquals(
            listOf(TaskRuns("News", 2, today - 5 * day, true), TaskRuns("Fresh", 1, today - day, null), TaskRuns("Old · Mon", 1, today - 3 * day, null), TaskRuns("Idle", 0, null, false)),
            r.tasks,
        )
        assertTrue(!r.isEmpty)
    }

    @Test
    fun `tasks with as many runs sort by last run, one that never ran last, without crashing`() {
        // lastRunAt ?: 0 compared a Long with an Int: ClassCastException once a task that never ran
        // tied with one that had (here both have no runs in the period).
        fun task(id: String, title: String, lastRunAt: Long?) = ScheduledTask(id, title, "", 60, true, lastRunAt, null)
        val tasks = listOf(task("1", "New", null), task("2", "Weekly", today - 20 * day), task("3", "Daily", today - 10 * day))
        val r = report(tasks = tasks)
        assertEquals(listOf("Daily", "Weekly", "New"), r.tasks.map { it.title })
    }

    @Test
    fun `spend by model and source puts the most spent first and unknown ones last by requests`() {
        val messages = listOf(reply("a", today + 1, usage(1_000)))
        val events = listOf(
            event(UsageSource.TITLE, today + 2, usage(1_000_000), provider = "q", model = "claude-x"),
            event(UsageSource.SUGGESTIONS, today + 3, usage(10), model = "other"),
            event(UsageSource.SUGGESTIONS, today + 4, usage(10), model = "other"),
            event(UsageSource.REVIEWER, today + 5, usage(10), provider = "q", model = "gpt-y"),
        )
        val r = report(messages = messages, events = events)
        assertEquals(
            listOf(
                listOf("q", "OpenRouter", "claude-x", 1, 0),
                listOf("p", "Anthropic", "claude-x", 1, 0),
                listOf("p", "Anthropic", "other", 0, 2),
                listOf("q", "OpenRouter", "gpt-y", 0, 1),
            ),
            r.cost.models.map { listOf(it.providerId, it.providerName, it.model, it.cost.priced, it.cost.unpriced) },
        )
        assertEquals(listOf(3.0, 0.003, 0.0, 0.0), r.cost.models.map { it.cost.usd }.map { kotlin.math.round(it * 1e9) / 1e9 })
        assertEquals(listOf(UsageSource.TITLE, UsageSource.CHAT, UsageSource.SUGGESTIONS, UsageSource.REVIEWER), r.cost.sources.map { it.source })
        assertEquals(3.003, r.cost.period.usd, 1e-9)
        assertEquals(2 to 3, r.cost.period.priced to r.cost.period.unpriced)
        assertTrue(r.cost.period.partial)
        assertEquals(listOf(SourceUsage(UsageSource.TITLE, 1_000_000, 1), SourceUsage(UsageSource.CHAT, 1_000, 1), SourceUsage(UsageSource.SUGGESTIONS, 20, 2), SourceUsage(UsageSource.REVIEWER, 10, 1)), r.sources)
    }
}
