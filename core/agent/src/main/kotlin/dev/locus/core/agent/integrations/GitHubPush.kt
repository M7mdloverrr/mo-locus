@file:Suppress("MagicNumber", "CyclomaticComplexMethod", "LongMethod", "MatchingDeclarationName", "ThrowsCount")

package dev.locus.core.agent.integrations

import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.bool
import dev.locus.core.agent.str
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import io.ktor.http.HttpMethod
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64

/**
 * Pushes a workspace folder to a GitHub repository as one commit (Git Data API), creating the repository
 * first when it doesn't exist. Together with vercel_deploy it is the "make a page on GitHub, publish it on
 * Vercel" job. Files already in the repository that aren't in the folder are left alone.
 */
internal class GitHubPushFolder(private val api: GitHubApi, private val workspace: Workspace) : Tool {
    override val risk = ToolRisk.NETWORK
    override val defaultPolicy = ToolPolicy.ASK
    override val spec = ToolSpec(
        "github_push_folder",
        "Upload a workspace folder to a GitHub repository as one commit. Creates the repository under the user's account if it doesn't exist " +
            "(public unless private is true). Then deploy the same folder with vercel_deploy to publish it. Files already in the repository that " +
            "are not in the folder stay as they are.",
        ObjectSchema()
            .string("repo", "owner/name, or just a name for the user's own account (letters, digits, . _ -).")
            .string("path", "Workspace folder to upload (e.g. site).")
            .string("message", "Commit message. Defaults to \"Update site\".", required = false)
            .boolean("private", "Create the repository as private if it doesn't exist. Defaults to false (public).")
            .build(),
    )

    override fun describe(args: JsonObject): String {
        val visibility = if (args.bool("private") == true) "private" else "public"
        return "Push ${args.str("path")} to GitHub ${args.str("repo")} ($visibility if new)"
    }

    override suspend fun execute(args: JsonObject): ToolResult {
        val requested = args.str("repo")?.trim().orEmpty()
        val name = requested.substringAfter('/')
        if (!Regex("^[A-Za-z0-9._-]{1,100}$").matches(name) || name == "." || name == "..") {
            throw ToolException("repo must be a name like my-site or owner/my-site (letters, digits, . _ -).")
        }
        val folder = collectSiteFiles(workspace, args.str("path") ?: throw ToolException("Give path (a workspace folder)."), maxFiles = 300, maxBytes = 25L * 1024 * 1024)

        val me = api.send(HttpMethod.Get, "/user").second.asObj()?.field("login") ?: throw ToolException("Couldn't tell which GitHub account the token belongs to.")
        val owner = if ('/' in requested) requested.substringBefore('/') else me
        if (!Regex("^[A-Za-z0-9-]{1,39}$").matches(owner)) throw ToolException("The owner in repo isn't a valid GitHub name.")
        val full = "$owner/$name"

        var created = false
        var repo = api.send(HttpMethod.Get, "/repos/$full").second.asObj()
        if (repo == null) {
            if (!owner.equals(me, ignoreCase = true)) throw ToolException("$full doesn't exist, and new repositories can only be created under your own account ($me).")
            repo = api.send(
                HttpMethod.Post,
                "/user/repos",
                buildJsonObject {
                    put("name", name)
                    put("private", args.bool("private") == true)
                    put("auto_init", true)
                    put("description", "Created with Al-Musaed")
                },
            ).second.asObj() ?: throw ToolException("GitHub didn't create the repository.")
            created = true
        }
        val branch = repo.field("default_branch") ?: "main"

        // A repository that was just created can take a moment before its first commit is readable.
        var head: String? = null
        repeat(6) { attempt ->
            if (head == null) {
                head = api.send(HttpMethod.Get, "/repos/$full/git/ref/heads/$branch").second.asObj()?.get("object").asObj()?.field("sha")
                if (head == null && attempt < 5) kotlinx.coroutines.delay(1_500)
            }
        }
        val parent = head ?: throw ToolException("$full has no commits on $branch yet. Add a first commit (a README) on GitHub, then try again.")
        val baseTree = api.send(HttpMethod.Get, "/repos/$full/git/commits/$parent").second.asObj()?.get("tree").asObj()?.field("sha")
            ?: throw ToolException("Couldn't read the repository's latest commit.")

        val entries = folder.files.map { f ->
            val sha = api.send(
                HttpMethod.Post,
                "/repos/$full/git/blobs",
                buildJsonObject {
                    put("content", Base64.getEncoder().encodeToString(f.bytes()))
                    put("encoding", "base64")
                },
            ).second.asObj()?.field("sha") ?: throw ToolException("GitHub didn't accept ${f.path}.")
            f.path to sha
        }
        val tree = api.send(
            HttpMethod.Post,
            "/repos/$full/git/trees",
            buildJsonObject {
                put("base_tree", baseTree)
                put(
                    "tree",
                    buildJsonArray {
                        entries.forEach { (path, sha) ->
                            add(
                                buildJsonObject {
                                    put("path", path)
                                    put("mode", "100644")
                                    put("type", "blob")
                                    put("sha", sha)
                                },
                            )
                        }
                    },
                )
            },
        ).second.asObj()?.field("sha") ?: throw ToolException("GitHub didn't build the file tree.")
        val commit = api.send(
            HttpMethod.Post,
            "/repos/$full/git/commits",
            buildJsonObject {
                put("message", args.str("message")?.takeIf { it.isNotBlank() }?.take(500) ?: "Update site")
                put("tree", tree)
                put("parents", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(parent)) })
            },
        ).second.asObj()?.field("sha") ?: throw ToolException("GitHub didn't create the commit.")
        api.send(HttpMethod.Patch, "/repos/$full/git/refs/heads/$branch", buildJsonObject { put("sha", commit) })

        val url = repo.field("html_url") ?: "https://github.com/$full"
        return ToolResult(
            (if (created) "Created $url (${if (repo.flag("private") == true) "private" else "public"}) and pushed " else "Pushed ") +
                "${folder.files.size} files from ${folder.path} to $branch: $url/commit/${commit.take(7)}\n" +
                "To publish it, call vercel_deploy with path=${folder.path}.",
        )
    }
}
