package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.ModelRef
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * One turn of a chat as the runner drives it: a provider that isn't ready, the live thinking time,
 * a backup model taking over, and a summary that works. Pinned before AgentRunner.run is split (#359).
 */
class RunTurnTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private fun TestGraph.chatRequests() = requests.count { it.url.host == "llm.test" }

    private fun TestGraph.models(): List<String> = synchronized(requests) {
        requests.filter { it.url.host == "llm.test" }.map {
            val body = (it.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            Json.parseToJsonElement(body).jsonObject.getValue("model").jsonPrimitive.content
        }
    }

    @Test
    fun `a provider that isn't ready fails the task with its reason and sends nothing`() = runTest {
        val keyed = ScriptedProvider.config.copy(id = "keyed", name = "Keyed", requiresKey = true)
        val g = TestGraph(backgroundScope, settings.copy(providers = listOf(keyed), defaultProviderId = keyed.id))
        g.script(ScriptedProvider.text("never sent"))
        val chat = g.conversations.create(keyed.id).id
        val runner = g.runner
        runCurrent()

        runner.send(chat, "hi")
        val done = runner.states.first { it[chat]?.running == false }.getValue(chat)

        assertEquals("Keyed has no API key. Add it in Settings → Models.", done.error)
        assertEquals(RunNote.ProviderNotReady::class, done.errorNote?.let { it::class })
        assertEquals(0, g.chatRequests())
        assertEquals("failed", g.database.taskRunRows.single().outcome)
        assertEquals("Keyed has no API key. Add it in Settings → Models.", g.database.taskRunRows.single().detail)
    }

    @Test
    fun `thinking is timed from the first reasoning to the first answer text, then the saved turn takes over`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val body = ByteChannel()
        g.http = { request ->
            if (request.url.host == "llm.test") {
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val runner = g.runner
        runCurrent()

        runner.send(chat, "think first")
        body.writeStringUtf8("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"Let me see.\"}}]}\n\n")
        body.flush()
        val thinking = runner.states.first { it[chat]?.thinkingSince != null }.getValue(chat)
        assertNull(thinking.thoughtMs, "still thinking")

        body.writeStringUtf8("data: {\"choices\":[{\"delta\":{\"content\":\"Answer.\"}}]}\n\n")
        body.flush()
        val answering = runner.states.first { it[chat]?.thoughtMs != null }.getValue(chat)
        assertEquals(thinking.thinkingSince, answering.thinkingSince, "the start stays while the answer streams")
        assertTrue(answering.thoughtMs!! >= 0)

        body.writeStringUtf8("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
        body.flush()
        body.close()
        val done = runner.states.first { it[chat]?.running == false }.getValue(chat)

        assertNull(done.thinkingSince)
        assertNull(done.thoughtMs)
        assertEquals("", done.reasoning)
        val reply = g.conversations.history(chat).last()
        assertEquals("Answer.", reply.text)
        assertEquals("Let me see.", reply.parts.filterIsInstance<Part.Reasoning>().single().content)
    }

    @Test
    fun `a backup model answers when the chat's model is refused, and What was sent shows the backup`() = runTest {
        val backup = ScriptedProvider.config.copy(id = "backup", name = "Backup", model = "backup-model")
        val g = TestGraph(
            backgroundScope,
            settings.copy(providers = listOf(ScriptedProvider.config, backup), fallbackModels = listOf(ModelRef(backup.id, backup.model))),
        )
        var calls = 0
        g.http = { request ->
            if (request.url.host == "llm.test") {
                calls++
                if (calls == 1) {
                    respond("""{"error":{"message":"bad key"}}""", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    respond(ScriptedProvider.text("From the backup."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                }
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val runner = g.runner
        runCurrent()

        runner.send(chat, "hi")
        val done = runner.states.first { it[chat]?.running == false && calls == 2 }.getValue(chat)

        assertNull(done.error)
        assertEquals(listOf("test-model", "backup-model"), g.models())
        val reply = g.conversations.history(chat).last()
        assertEquals("From the backup.", reply.text)
        assertEquals("backup", reply.reply?.providerId)
        val sent = assertNotNull(g.sentRequests.view(chat, null))
        assertEquals("Backup", sent.provider)
        assertEquals("backup-model", sent.model)
    }

    @Test
    fun `a summary that works records its usage and says how many messages it replaced`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.script(ScriptedProvider.text("The user is planning a three-day spring trip; day 1 is by the lake."), ScriptedProvider.text("Here's day 2."))
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        // The last reply used 95% of the scripted model's window, so the next send summarises first.
        listOf("plan a trip", "three days?", "yes, in spring", "Day 1: lakeside…").forEachIndexed { i, text ->
            val role = if (i % 2 == 0) Role.USER else Role.ASSISTANT
            val usage = if (i == 3) TokenUsage(input = 95_000, output = 100) else null
            g.conversations.append(Message("m$i", chat, role, listOf(Part.Text(text)), i + 1L, usage = usage))
        }
        val runner = g.runner
        runCurrent()

        runner.send(chat, "and day 2?")
        val done = runner.states.first { it[chat]?.running == false && g.chatRequests() == 2 }.getValue(chat)

        assertEquals("Here's day 2.", g.conversations.history(chat).last().text)
        val note = done.noticeNote
        assertTrue(note is RunNote.Compacted, done.notice)
        assertEquals(note.english, done.notice)
        assertEquals("", done.progress)
        val compaction = g.database.usageEventRows.single { it.source == "compaction" }
        assertEquals(chat, compaction.conversationId)
        assertEquals(ScriptedProvider.config.id, compaction.providerId)
        assertEquals("test-model", compaction.model)
    }
}
