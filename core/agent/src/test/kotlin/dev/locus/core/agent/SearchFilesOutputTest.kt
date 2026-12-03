package dev.locus.core.agent

import dev.locus.core.agent.tools.Workspace
import dev.locus.core.agent.tools.workspaceTools
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** search_files' whole output over one fixture tree, for each output mode and filter. The model reads this text. */
class SearchFilesOutputTest {
    private val base: File = Files.createTempDirectory("locus").toFile()
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"))
    private val tools = ToolRegistry(workspaceTools(ws))
    private var mtime = 1_700_000_000_000L

    @AfterTest
    fun cleanup() {
        base.deleteRecursively()
    }

    private fun json(v: Any): JsonElement = when (v) {
        is Boolean -> JsonPrimitive(v)
        is Int -> JsonPrimitive(v)
        else -> JsonPrimitive(v.toString())
    }

    private suspend fun search(vararg args: Pair<String, Any>): String {
        val obj = JsonObject(args.associate { (k, v) -> k to json(v) })
        return try {
            tools["search_files"]!!.execute(obj).content
        } catch (e: ToolException) {
            "error: ${e.message}"
        }
    }

    /** Each file changes a minute after the one before, so output=files has one order. */
    private fun write(path: String, text: String) = writeBytes(path, text.toByteArray())

    private fun writeBytes(path: String, bytes: ByteArray) = ws.resolve(path).apply {
        parentFile?.mkdirs()
        writeBytes(bytes)
        mtime += 60_000
        setLastModified(mtime)
    }

    private fun fixture() {
        write("src/main.kt", "package demo\n// TODO first\nfun main() {\n    val a = 1\n    // TODO second\n    println(a)\n}\n\n\n\n// TODO third\n")
        write("src/util/Helper.kt", "// todo lowercase\nfun help(): Nothing = TODO()\n")
        write("src/test_util.py", "# TODO py\n")
        write("docs/notes.md", "TODO (literal) [x]\nnot this\n")
        write("node_modules/pkg/index.js", "// TODO dep\n")
        write("build/gen.kt", "// TODO generated\n")
        write(".gitignore", "secret/\n*.log\n")
        write("secret/key.txt", "TODO secret\n")
        write("app.log", "TODO log\n")
        write(".hidden/conf.txt", "TODO hidden\n")
        writeBytes("blob.bin", "TODO".toByteArray() + byteArrayOf(0) + "TODO".toByteArray())
        write("long.txt", "TODO " + "x".repeat(400) + "\n")
        writeBytes("big.txt", "TODO big\n".toByteArray() + ByteArray(5 * 1024 * 1024) { 'a'.code.toByte() })
    }

    @Test
    fun `content mode with context, paths and globs`() = runTest {
        fixture()
        assertEquals(
            ".hidden/conf.txt:1: TODO hidden\n" +
                "docs/notes.md:1: TODO (literal) [x]\n" +
                "long.txt:1: TODO " + "x".repeat(295) + "\n" +
                "src/main.kt:2: // TODO first\n" +
                "src/main.kt:5:     // TODO second\n" +
                "src/main.kt:11: // TODO third\n" +
                "src/test_util.py:1: # TODO py\n" +
                "src/util/Helper.kt:2: fun help(): Nothing = TODO()",
            search("pattern" to "TODO"),
        )
        assertEquals(
            "src/main.kt-1- package demo\n" +
                "src/main.kt:2: // TODO first\n" +
                "src/main.kt-3- fun main() {\n" +
                "src/main.kt-4-     val a = 1\n" +
                "src/main.kt:5:     // TODO second\n" +
                "src/main.kt-6-     println(a)\n" +
                "--\n" +
                "src/main.kt-10- \n" +
                "src/main.kt:11: // TODO third",
            search("pattern" to "TODO", "path" to "src/main.kt", "context" to 1),
        )
        assertEquals(
            "src/main.kt-1- package demo\n" +
                "src/main.kt:2: // TODO first\n" +
                "src/main.kt-3- fun main() {\n" +
                "src/main.kt-4-     val a = 1\n" +
                "src/main.kt:5:     // TODO second\n" +
                "src/main.kt-6-     println(a)\n" +
                "src/main.kt-7- }\n" +
                "--\n" +
                "src/main.kt-9- \n" +
                "src/main.kt-10- \n" +
                "src/main.kt:11: // TODO third\n" +
                "--\n" +
                "src/util/Helper.kt-1- // todo lowercase\n" +
                "src/util/Helper.kt:2: fun help(): Nothing = TODO()",
            search("pattern" to "TODO", "glob" to "*.kt", "context" to 2),
        )
        assertEquals(
            "src/main.kt-1- package demo\n" +
                "src/main.kt:2: // TODO first\n" +
                "src/main.kt-3- fun main() {\n" +
                "src/main.kt-4-     val a = 1\n" +
                "src/main.kt:5:     // TODO second\n" +
                "…stopped at 2 matches; narrow the search.",
            search("pattern" to "TODO", "path" to "src/main.kt", "context" to 3, "max_results" to 2),
        )
        assertEquals(
            "src/main.kt-1- package demo\n" +
                "src/main.kt:2: // TODO first\n" +
                "src/main.kt-3- fun main() {\n" +
                "src/main.kt-4-     val a = 1\n" +
                "src/main.kt:5:     // TODO second\n" +
                "src/main.kt-6-     println(a)\n" +
                "src/main.kt-7- }\n" +
                "src/main.kt-8- \n" +
                "src/main.kt-9- \n" +
                "src/main.kt-10- \n" +
                "src/main.kt:11: // TODO third\n" +
                "--\n" +
                "src/test_util.py:1: # TODO py\n" +
                "--\n" +
                "src/util/Helper.kt-1- // todo lowercase\n" +
                "src/util/Helper.kt:2: fun help(): Nothing = TODO()",
            search("pattern" to "TODO", "path" to "src", "context" to 99),
        )
        assertEquals("src/test_util.py:1: # TODO py", search("pattern" to "TODO", "glob" to "src/**/test_*.py"))
        assertEquals(
            "src/main.kt:2: // TODO first\n" +
                "src/main.kt:5:     // TODO second\n" +
                "src/main.kt:11: // TODO third",
            search("pattern" to "TODO", "path" to "src/main.kt", "glob" to "main.kt"),
        )
        assertEquals("No matches.", search("pattern" to "TODO", "path" to "src/main.kt", "glob" to "*.py"))
        assertEquals("src/util/Helper.kt:2: fun help(): Nothing = TODO()", search("pattern" to "TODO", "path" to "src", "glob" to "util/*.kt"))
        assertEquals("docs/notes.md:1: TODO (literal) [x]", search("pattern" to "(literal) [x]", "literal" to true, "file_suffix" to ".md"))
        assertEquals(
            "src/main.kt:2: // TODO first\n" +
                "src/main.kt:5:     // TODO second\n" +
                "src/main.kt:11: // TODO third\n" +
                "src/test_util.py:1: # TODO py\n" +
                "src/util/Helper.kt:1: // todo lowercase\n" +
                "src/util/Helper.kt:2: fun help(): Nothing = TODO()",
            search("pattern" to "todo", "ignore_case" to true, "path" to "src"),
        )
        assertEquals(
            ".hidden/conf.txt:1: TODO hidden\n" +
                "app.log:1: TODO log\n" +
                "build/gen.kt:1: // TODO generated\n" +
                "docs/notes.md:1: TODO (literal) [x]\n" +
                "long.txt:1: TODO " + "x".repeat(295) + "\n" +
                "node_modules/pkg/index.js:1: // TODO dep\n" +
                "secret/key.txt:1: TODO secret\n" +
                "src/main.kt:2: // TODO first\n" +
                "src/main.kt:5:     // TODO second\n" +
                "src/main.kt:11: // TODO third\n" +
                "src/test_util.py:1: # TODO py\n" +
                "src/util/Helper.kt:2: fun help(): Nothing = TODO()",
            search("pattern" to "TODO", "include_ignored" to true),
        )
        assertEquals(
            ".hidden/conf.txt:1: TODO hidden\n" +
                "docs/notes.md:1: TODO (literal) [x]\n" +
                "…stopped at 2 matches; narrow the search.",
            search("pattern" to "TODO", "max_results" to 2),
        )
        assertEquals(
            ".hidden/conf.txt:1: TODO hidden\n" +
                "…stopped at 1 match; narrow the search.",
            search("pattern" to "TODO", "max_results" to 0),
        )
        assertEquals("No matches.", search("pattern" to "NOTHING_HERE"))
    }

    @Test
    fun `files and count modes`() = runTest {
        fixture()
        assertEquals(
            "long.txt\n" +
                ".hidden/conf.txt\n" +
                "docs/notes.md\n" +
                "src/test_util.py\n" +
                "src/util/Helper.kt\n" +
                "src/main.kt",
            search("pattern" to "TODO", "output" to "files"),
        )
        assertEquals(
            "src/test_util.py\n" +
                "src/util/Helper.kt\n" +
                "src/main.kt",
            search("pattern" to "TODO", "output" to "FILES", "glob" to "**/*.{kt,py}"),
        )
        assertEquals(
            "long.txt\n" +
                ".hidden/conf.txt\n" +
                "app.log\n" +
                "secret/key.txt\n" +
                "build/gen.kt\n" +
                "node_modules/pkg/index.js\n" +
                "docs/notes.md\n" +
                "src/test_util.py\n" +
                "src/util/Helper.kt\n" +
                "src/main.kt",
            search("pattern" to "TODO", "output" to "files", "include_ignored" to true),
        )
        assertEquals(
            ".hidden/conf.txt\n" +
                "docs/notes.md\n" +
                "…stopped at 2 files; narrow the search.",
            search("pattern" to "TODO", "output" to "files", "max_results" to 2),
        )
        assertEquals("No matches.", search("pattern" to "NOTHING_HERE", "output" to "files"))
        assertEquals(
            ".hidden/conf.txt: 1\n" +
                "docs/notes.md: 1\n" +
                "long.txt: 1\n" +
                "src/main.kt: 3\n" +
                "src/test_util.py: 1\n" +
                "src/util/Helper.kt: 1\n" +
                "8 matching lines in 6 files.",
            search("pattern" to "TODO", "output" to "count"),
        )
        assertEquals(
            "src/main.kt: 3\n" +
                "src/test_util.py: 1\n" +
                "src/util/Helper.kt: 2\n" +
                "6 matching lines in 3 files.",
            search("pattern" to "todo", "output" to "count", "ignore_case" to true, "path" to "src"),
        )
        assertEquals(
            ".hidden/conf.txt: 1\n" +
                "1 matching line in 1 file.\n" +
                "…stopped at 1 file; narrow the search.",
            search("pattern" to "TODO", "output" to "count", "max_results" to 1),
        )
        assertEquals("No matches.", search("pattern" to "NOTHING_HERE", "output" to "count"))
        assertEquals("src/test_util.py: 1\n1 matching line in 1 file.", search("pattern" to "TODO", "output" to "count", "glob" to "*.py"))
        assertEquals(
            ".hidden/conf.txt\n" +
                "…stopped at 1 file; narrow the search.",
            search("pattern" to "TODO", "output" to "files", "max_results" to 1),
        )
    }

    @Test
    fun `bad arguments`() = runTest {
        fixture()
        assertEquals("error: output must be content, files or count.", search("pattern" to "x", "output" to "lines"))
        assertEquals("error: Invalid glob '{a,b'.", search("pattern" to "x", "glob" to "{a,b"))
        assertEquals("error: Invalid glob 'src/{main,util.kt'.", search("pattern" to "TODO", "glob" to "src/{main,util.kt"))
        assertEquals("error: 'nope' does not exist.", search("pattern" to "x", "path" to "nope"))
        assertEquals("error: Missing 'pattern'.", search("path" to "src"))
        val bad = search("pattern" to "foo(")
        assertTrue(bad.startsWith("error: Invalid pattern: ") && bad.endsWith(". Escape special characters, or set literal to true."), bad)
    }

    @Test
    fun `a long search stops at the output limit`() = runTest {
        write("many/rows.txt", (1..250).joinToString("") { "ROW $it " + "y".repeat(300) + "\n" })
        // Each shown line is cut to 300 characters; the output stops once it passes 60,000, before max_results.
        val shown = (1..188).joinToString("\n") { n -> "many/rows.txt:$n: " + ("ROW $n " + "y".repeat(300)).take(300) }
        assertEquals(
            "$shown\n…stopped at the output limit after 188 matches; narrow the search.",
            search("pattern" to "ROW", "path" to "many", "max_results" to 1000),
        )
        // max_results reached first still names max_results.
        val first = (1..3).joinToString("\n") { n -> "many/rows.txt:$n: " + ("ROW $n " + "y".repeat(300)).take(300) }
        assertEquals("$first\n…stopped at 3 matches; narrow the search.", search("pattern" to "ROW", "path" to "many", "max_results" to 3))
    }
}
