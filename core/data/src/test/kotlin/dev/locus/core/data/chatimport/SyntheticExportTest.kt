package dev.locus.core.data.chatimport

import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.ImportedChats
import dev.locus.core.model.Role
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Test
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Whole exports, zip to chats in the database, on synthetic exports built to the structure current
 * exports have (src/test/resources/chatimport/synthetic, docs/design/import-chats.md#the-export-formats).
 * They're invented, not real exports: a check with a real export on the phone is still owed.
 *
 * - ChatGPT, November 2026: one zip, conversations sharded, nodes without `children`, no `recipient`
 *   on most messages, a reasoning preamble without its flag, citation and highlight markers, an
 *   interactive reply with its Markdown fallback, voice transcripts, a dangling `current_node`.
 * - Claude, since August 2026: the manifest the email link downloads and one zip per category; branches
 *   by `parent_message_uuid`, injected prompt blocks, renamed tools, a pasted text without a name, an
 *   image block, and an older flat chat.
 */
class SyntheticExportTest {
    private val dir = "chatimport/synthetic"

    private fun resource(path: String): File = File(requireNotNull(javaClass.classLoader!!.getResource("$dir/$path")) { path }.toURI())

    private fun export(path: String): ExportFile = resource(path).let { f -> ExportFile(f.name, f.length()) { f.inputStream() } }

    private val gpt get() = export("chatgpt-2026-11.zip")
    private val claudeDownload get() = listOf(
        "manifest-acc00000-1795000000-ab12cd-2026-11-20T10-00-00.json", "conversations-000.zip", "projects-000.zip", "memories-000.zip",
    ).map { export("claude-2026-11-download/$it") }

    private val texts = ImportTexts(notImported = { names, images -> "NOT: ${names.joinToString()} +$images" })

    @Test
    fun `the zips are built from the readable trees next to them`() {
        fun entries(zip: File): Map<String, ByteArray> = ZipInputStream(zip.inputStream()).use { z ->
            generateSequence { z.nextEntry }.filterNot { it.isDirectory }.associate { it.name to z.readBytes() }
        }
        fun same(tree: File, zip: File) {
            val packed = entries(zip)
            val files = tree.walkTopDown().filter { it.isFile }.associateBy { it.relativeTo(tree).invariantSeparatorsPath }
            assertEquals(files.keys, packed.keys, zip.name)
            files.forEach { (name, file) ->
                if (name.endsWith(".json")) {
                    assertEquals(Json.parseToJsonElement(file.readText()), Json.parseToJsonElement(packed.getValue(name).decodeToString()), name)
                } else {
                    assertTrue(file.readBytes().contentEquals(packed.getValue(name)), name)
                }
            }
        }
        same(resource("chatgpt-2026-11"), resource("chatgpt-2026-11.zip"))
        listOf("conversations-000", "projects-000", "memories-000").forEach { same(resource("claude-2026-11/$it"), resource("claude-2026-11-download/$it.zip")) }
        // Claude ships its conversations on one line with every non-ASCII character escaped.
        val claudeJson = entries(resource("claude-2026-11-download/conversations-000.zip")).getValue("conversations.json")
        assertTrue(claudeJson.all { it >= 0 } && '\n'.code.toByte() !in claudeJson)
    }

    @Test
    fun `a current chatgpt export imports what the user saw, nothing of the plumbing`() = runTest {
        val g = TestGraph(backgroundScope)
        val importer = ChatImporter(g.conversations)
        val scan = importer.scan(listOf(gpt))
        // Three chats across two shards; `{}` unreadable; a chat with only its system message empty.
        // sectioned_conversations.json and shared_conversations.json aren't conversations.
        assertEquals(3, scan.chats.size)
        assertEquals(1, scan.unreadable)
        assertEquals(1, scan.empty)
        assertFalse(scan.truncated)
        assertTrue(scan.chats.all { it.source == ChatImportSource.CHATGPT && it.unknownParts == 0 }, scan.chats.toString())
        assertEquals(ImportResult(imported = 3, updated = 0, failed = 0), importer.import(listOf(gpt), scan.plan().ids, texts))

        val herbs = ImportedChats.chatId(ChatImportSource.CHATGPT, "6a1f0c2e-5b7d-4c11-9e3a-2b8d4f6a0001")
        assertEquals("Balcony herb garden", assertNotNull(g.conversations.get(herbs)).title)
        // current_node is the older branch: the table, not the newer "easiest" question.
        val shown = g.conversations.history(herbs)
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.USER, Role.ASSISTANT), shown.map { it.role })
        assertEquals("Which herbs grow well on a north-facing balcony?\n\nNOT: balcony.jpg +0", shown[0].text)
        // The preamble before the reasoning isn't part of the answer, and no marker is left in it.
        assertEquals("Mint, parsley and chives cope with shade. Water them less often than on a sunny balcony.", shown[1].text)
        assertEquals("Can you make it a table?", shown[2].text)
        // The interactive reply is its Markdown fallback, an escaped character kept literal.
        assertEquals("| Herb | Light |\n|---|---|\n| Mint | shade |\n| Chives | part shade\\* |", shown[3].text)
        val everything = g.database.messageRows.filter { it.conversationId == herbs }.joinToString("\n") { it.searchText.orEmpty() }
        listOf("Thinking about", "Mint, parsley and chives tolerate", "Thought for", "search_query", "Search results", "short answers", "DIL.useState").forEach {
            assertFalse(it in everything, it)
        }
        assertFalse(everything.any { it in '\uE000'..'\uF8FF' }, "a private-use marker is left")
        // The edit is a branch one switch away, its tool step merged away.
        assertTrue(g.conversations.switchBranch(herbs, ImportedChats.messageId(herbs, "u2b00000-0000-4000-8000-00000000000a")))
        assertEquals(
            listOf("Which of them is easiest to keep alive?", "Chives are the easiest: they regrow after every cut."),
            g.conversations.history(herbs).takeLast(2).map { it.text },
        )

        // Voice: the transcripts are the text. current_node points nowhere: the newest leaf is shown.
        val bike = ImportedChats.chatId(ChatImportSource.CHATGPT, "6a1f0c2e-5b7d-4c11-9e3a-2b8d4f6a0002")
        assertEquals(
            listOf("My rear brake squeaks when it rains.", "Clean the rim and the pads first, then check the pad angle."),
            g.conversations.history(bike).map { it.text },
        )
        // No title: named by its first question. The code the model ran and its output are hidden.
        val untitled = ImportedChats.chatId(ChatImportSource.CHATGPT, "6a1f0c2e-5b7d-4c11-9e3a-2b8d4f6a0003")
        assertEquals("Convert 180 °C to Fahrenheit", g.conversations.get(untitled)?.title)
        assertEquals(listOf("Convert 180 °C to Fahrenheit", "180 °C is 356 °F."), g.conversations.history(untitled).map { it.text })
        assertEquals(1_787_000_000_750L, g.conversations.get(untitled)?.createdAt)
    }

    @Test
    fun `claude's per-category download imports from the conversations zip, the rest picked with it is skipped`() = runTest {
        val g = TestGraph(backgroundScope)
        val importer = ChatImporter(g.conversations)
        // Everything the manifest lists, picked at once together with the manifest itself.
        val scan = importer.scan(claudeDownload)
        assertEquals(2, scan.chats.size)
        assertEquals(0, scan.unreadable)
        assertEquals(1, scan.empty)
        assertTrue(scan.chats.all { it.source == ChatImportSource.CLAUDE && it.unknownParts == 0 }, scan.chats.toString())
        // trail-map.png and the image block.
        assertEquals(2, scan.plan().notImported)
        assertEquals(ImportResult(imported = 2, updated = 0, failed = 0), importer.import(claudeDownload, scan.plan().ids, texts))

        val hike = ImportedChats.chatId(ChatImportSource.CLAUDE, "5c1a7e00-0000-4000-8000-0000000000c1")
        val shown = g.conversations.history(hike)
        // The retry is newer than the first answer, so its branch is the one shown.
        assertEquals(
            listOf(
                "What should I pack for a two-day hike? Bergwanderung 🥾\n\nRoute: ridge loop, 18 km.\n\nNOT: trail-map.png +0",
                "Retry: layers, a filter, a headlamp and spare socks.",
                "Voice note\nDo I need a stove?\n\nNOT:  +1",
                "A small stove helps for a hot dinner.",
            ),
            shown.map { it.text },
        )
        assertTrue(g.conversations.switchBranch(hike, ImportedChats.messageId(hike, "a1000000-0000-4000-8000-0000000000c1")))
        assertEquals("Pack layers, a water filter and a headlamp.", g.conversations.history(hike).last().text)
        val everything = g.database.messageRows.filter { it.conversationId == hike }.joinToString("\n") { it.searchText.orEmpty() }
        listOf("Today is a Saturday", "Two days, one night", "Bring a headlamp", "two day hike packing list").forEach { assertFalse(it in everything, it) }

        // The older flat chat, out of order in the file, without a name.
        val quinoa = ImportedChats.chatId(ChatImportSource.CLAUDE, "5c1a7e00-0000-4000-8000-0000000000c2")
        assertEquals("How do I cook quinoa?", g.conversations.get(quinoa)?.title)
        assertEquals(listOf("How do I cook quinoa?", "Rinse it twice, then simmer for 15 minutes."), g.conversations.history(quinoa).map { it.text })

        // The conversations zip on its own reads the same.
        assertEquals(scan.chats.map { it.id }, importer.scan(listOf(export("claude-2026-11-download/conversations-000.zip"))).chats.map { it.id })
    }

    @Test
    fun `the parts of claude's download without chats say which one to pick`() = runTest {
        suspend fun problem(vararg names: String) = assertFailsWith<ExportException> {
            ExportReader().read(names.map { export("claude-2026-11-download/$it") }) {}
        }.problem
        assertEquals(ExportProblem.NoConversations, problem("manifest-acc00000-1795000000-ab12cd-2026-11-20T10-00-00.json"))
        assertEquals(ExportProblem.NoConversations, problem("projects-000.zip"))
        assertEquals(ExportProblem.NoConversations, problem("manifest-acc00000-1795000000-ab12cd-2026-11-20T10-00-00.json", "projects-000.zip", "memories-000.zip"))
    }
}
