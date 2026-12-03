package dev.locus.core.data.agent

import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.ModelRef
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.Workflow
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The note telling a project chat's agent which files the user undid names them from the project's folder, as its
 * tools do (docs/design/projects.md), also when no run of the chat has happened since the app started: the note
 * then goes out before the turn's run, which is what used to learn the folder (#434). Each test's runner is fresh
 * and the chat's history is stored directly, as after a restart.
 */
class ProjectUndoNoteTest {
    private val other = ScriptedProvider.config.copy(id = "other", name = "Other", model = "other-model")
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config, other), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Fixture(val graph: TestGraph, val chat: String, val folder: String)

    /** A project chat with one finished turn, and an undo of two of the project's files pending for its agent. */
    private suspend fun TestScope.projectChat(): Fixture {
        val g = TestGraph(backgroundScope, settings)
        val project = assertNotNull(g.projects.create("Garden"))
        val chat = g.conversations.create(ScriptedProvider.config.id, projectId = project.id).id
        g.conversations.appendUserMessage(chat, "write the notes")
        g.conversations.append(Message("a1", chat, Role.ASSISTANT, listOf(Part.Text("Written.")), 1_000L))
        g.runner.noteUndo(chat, listOf("${project.folder}/todo.md", "${project.folder}/notes/plan.md"))
        return Fixture(g, chat, project.folder)
    }

    private suspend fun Fixture.idle() {
        graph.runner.states.first { it[chat]?.running != true }
        while (graph.runner.activeCount > 0) delay(5)
    }

    /** Every string in the chat's requests, unescaped: the texts the model reads. */
    private fun Fixture.texts(): List<String> {
        fun walk(e: JsonElement): List<String> = when (e) {
            is JsonObject -> e.values.flatMap(::walk)
            is JsonArray -> e.flatMap(::walk)
            is JsonPrimitive -> if (e.isString) listOf(e.content) else emptyList()
        }
        return graph.requests.filter { it.url.host == "llm.test" }
            .flatMap { walk(Json.parseToJsonElement((it.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())) }
    }

    private fun Fixture.assertProjectPaths() {
        val texts = texts()
        val note = ModeNote.userUndid(listOf("todo.md", "notes/plan.md"))
        assertTrue(texts.any { note in it }, texts.joinToString("\n"))
        assertTrue(texts.none { "$folder/todo.md" in it }, texts.joinToString("\n"))
    }

    @Test
    fun `send`() = runTest {
        val f = projectChat()
        f.graph.script(ScriptedProvider.text("Okay."))
        f.graph.runner.send(f.chat, "carry on")
        f.idle()
        f.assertProjectPaths()
    }

    @Test
    fun `edit`() = runTest {
        val f = projectChat()
        f.graph.script(ScriptedProvider.text("Okay."))
        val first = f.graph.conversations.history(f.chat).first { it.role == Role.USER }
        assertTrue(f.graph.runner.edit(f.chat, first.id, "write the notes again"))
        f.idle()
        f.assertProjectPaths()
    }

    @Test
    fun `approving a plan to run on another model`() = runTest {
        val f = projectChat()
        f.graph.conversations.setPlanMode(f.chat, true)
        f.graph.script(ScriptedProvider.text("Done."))
        f.graph.runner.approvePlan(f.chat, ModelRef(other.id, other.model))
        f.graph.conversations.observeMessages(f.chat).first { m -> m.lastOrNull()?.text == "Done." }
        f.idle()
        f.assertProjectPaths()
    }

    @Test
    fun `starting a workflow`() = runTest {
        val f = projectChat()
        f.graph.script(ScriptedProvider.text("Tidied."))
        val rendered = WorkflowRender.render(Workflow(id = "w", name = "Tidy", goal = "Tidy the notes"), emptyMap())
        assertNotNull(f.graph.runner.sendWorkflow(f.chat, rendered))
        f.idle()
        f.assertProjectPaths()
    }
}
