package dev.locus.core.agent.integrations

import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.tools.Workspace
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class PublishSiteTest {
    @Test
    fun `skips a public repo even when Zoor created it and rejects post approval changes`() = runTest {
        val temp = createTempDirectory().toFile()
        val workspace = Workspace(File(temp, "workspace"), File(temp, "trash"))
        val index = File(workspace.root, "index.html").apply { writeText("<title>Example</title>") }
        var projectExists = false
        val http = HttpClient(MockEngine { request ->
            check(request.method == HttpMethod.Get) { "No writes should be made" }
            when (request.url.encodedPath) {
                "/user" -> respond("""{"login":"tester"}""")
                "/v2/user" -> respond("""{"user":{"username":"vercel-tester","id":"test-id"}}""")
                "/repos/tester/example" -> respond("""{"private":false,"id":42,"description":"Created with Zoor AI"}""")
                "/repos/tester/example-2" -> respond("{}", HttpStatusCode.NotFound)
                "/v9/projects/example-2" -> if (projectExists) respond("""{"id":"prj_changed"}""") else respond("{}", HttpStatusCode.NotFound)
                "/repos/tester/example-3", "/v9/projects/example-3" -> respond("{}", HttpStatusCode.NotFound)
                else -> error("Unexpected endpoint")
            }
        })
        try {
            val tool = publishSiteTools(http, SecretResolver { "mock-token" }, workspace).single()
            val args = JsonObject(emptyMap())
            withContext(ToolCallContext("chat", "call", 0, null)) {
                val approval = tool.mustConfirm(args).orEmpty()
                assertContains(approval, "github.com/tester/example-2 (new repository, private)")
                assertContains(approval, "Vercel: vercel-tester (test-id)/example-2 (new project), preview deployment")
                assertNull(tool.precheck(args))
                projectExists = true
                assertContains(assertFailsWith<ToolException> { tool.execute(args) }.message.orEmpty(), "changed after approval")
                projectExists = false
                tool.mustConfirm(args)
                index.appendText("changed")
                assertContains(assertFailsWith<ToolException> { tool.execute(args) }.message.orEmpty(), "changed after approval")
            }
        } finally {
            http.close()
            temp.deleteRecursively()
        }
    }
}
