@file:Suppress("MagicNumber", "CyclomaticComplexMethod", "LongMethod", "MatchingDeclarationName", "ThrowsCount", "ReturnCount")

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
            .boolean("create_repo", "Allow creating the repository when it doesn't exist. Without it a missing repository stops the push.")
            .boolean("dry_run", "Only report the destination and the files that would be uploaded. Nothing is created or sent. Do this first.")
            .build(),
    )

    override fun describe(args: JsonObject): String {
        val visibility = if (args.bool("private") == true) "private" else "public"
        val create = if (args.bool("create_repo") == true) ", creating it as $visibility if it doesn't exist" else ", an existing repository only"
        val dry = if (args.bool("dry_run") == true) " (dry run, nothing is sent)" else ""
        return "Push ${args.str("path")} to GitHub ${args.str("repo")}$create$dry"
    }

    /** Pushing and creating a repository always ask, even when the tool is set to Allow. A dry run sends nothing. */
    override suspend fun mustConfirm(args: JsonObject): String? {
        if (args.bool("dry_run") == true) return null
        return "This publishes the files to GitHub, where anyone with access to the repository can read them." + destinationNote(args)
    }

    /** The exact repository (owner included) and whether it exists and is public or private, read from GitHub before the user decides. */
    private suspend fun destinationNote(args: JsonObject): String = runCatching {
        val requested = args.str("repo")?.trim().orEmpty()
        val me = api.send(HttpMethod.Get, "/user").second.asObj()?.field("login") ?: return@runCatching ""
        val full = if ('/' in requested) requested else "$me/$requested"
        val repo = api.send(HttpMethod.Get, "/repos/$full").second.asObj()
        val state = when {
            repo != null -> "exists, ${if (repo.flag("private") == true) "private" else "public"}"
            args.bool("create_repo") == true -> "doesn't exist, will be created ${if (args.bool("private") == true) "private" else "public"}"
            else -> "doesn't exist, and won't be created"
        }
        "\nDestination: github.com/$full ($state)."
    }.getOrDefault("")

    override suspend fun execute(args: JsonObject): ToolResult = push(args)

    internal suspend fun push(
        args: JsonObject,
        requirePrivate: Boolean = false,
        approvedRepoId: Long? = null,
        approvedFolder: SiteFolder? = null,
    ): ToolResult {
        val requested = args.str("repo")?.trim().orEmpty()
        val name = requested.substringAfter('/')
        if (!Regex("^[A-Za-z0-9._-]{1,100}$").matches(name) || name == "." || name == "..") {
            throw ToolException("repo must be a name like my-site or owner/my-site (letters, digits, . _ -).")
        }
        val folder = approvedFolder ?: collectSiteFiles(workspace, args.str("path") ?: throw ToolException("Give path (a workspace folder)."), maxFiles = 300, maxBytes = 25L * 1024 * 1024)

        val me = api.send(HttpMethod.Get, "/user").second.asObj()?.field("login") ?: throw ToolException("Couldn't tell which GitHub account the token belongs to.")
        val owner = if ('/' in requested) requested.substringBefore('/') else me
        if (!Regex("^[A-Za-z0-9-]{1,39}$").matches(owner)) throw ToolException("The owner in repo isn't a valid GitHub name.")
        val full = "$owner/$name"

        var created = false
        var repo = api.send(HttpMethod.Get, "/repos/$full").second.asObj()
        if (requirePrivate) {
            val sameOwner = owner.equals(me, ignoreCase = true)
            val sameRepo = if (repo == null) approvedRepoId == null else repo.flag("private") == true && repo.longField("id") == approvedRepoId
            if (!sameOwner || !sameRepo) throw ToolException("The approved private GitHub destination changed. No files were sent.")
        }
        if (repo == null) {
            if (args.bool("dry_run") == true) {
                return ToolResult(dryRun(full, folder, "doesn't exist yet", if (args.bool("create_repo") == true) "would be created (${if (args.bool("private") == true) "private" else "public"})" else "will NOT be created: pass create_repo=true after the user agrees"))
            }
            if (args.bool("create_repo") != true) throw ToolException("$full doesn't exist. Creating a repository needs the user's agreement: run again with create_repo=true once they agree.")
            if (!owner.equals(me, ignoreCase = true)) throw ToolException("$full doesn't exist, and new repositories can only be created under your own account ($me).")
            repo = api.send(
                HttpMethod.Post,
                "/user/repos",
                buildJsonObject {
                    put("name", name)
                    put("private", args.bool("private") == true)
                    put("auto_init", true)
                    put("description", "Created with Zoor AI")
                },
            ).second.asObj() ?: throw ToolException("GitHub didn't create the repository.")
            created = true
        }
        if (args.bool("dry_run") == true) {
            return ToolResult(dryRun(full, folder, "exists (${if (repo.flag("private") == true) "private" else "public"})", "no change"))
        }
        if (requirePrivate && repo.flag("private") != true) throw ToolException("The GitHub destination isn't private. No files were sent.")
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

    private fun dryRun(full: String, folder: SiteFolder, state: String, repoNote: String) = buildString {
        appendLine("Dry run. Nothing was created or sent.")
        appendLine("Destination: https://github.com/$full ($state; repository $repoNote)")
        appendLine("Source folder: ${folder.path}, ${folder.files.size} files, ${folder.totalBytes / 1024} KB. None looked like a secret.")
        folder.files.take(60).forEach { appendLine("  ${it.path} (${it.size} bytes)") }
        if (folder.files.size > 60) appendLine("  ... and ${folder.files.size - 60} more")
    }
}
