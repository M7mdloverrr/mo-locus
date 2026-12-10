@file:Suppress("MagicNumber", "CyclomaticComplexMethod", "LongMethod", "ThrowsCount", "ReturnCount", "TooManyFunctions")

package dev.locus.core.agent.integrations

import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.bool
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.str
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.http.HttpMethod
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun publishSiteTools(http: HttpClient, secrets: SecretResolver, workspace: Workspace?): List<Tool> =
    listOfNotNull(workspace?.let { PublishSite(GitHubApi(http, secrets), VercelApi(http, secrets), it) })

/**
 * The whole "put this online" job in one approved step: the site folder is found and checked (secret scan),
 * a repository name is chosen, the folder is pushed to a private GitHub repository (created if needed) and
 * deployed to Vercel. The steps are fixed in code, so a small model has nothing to get wrong. Tokens come
 * only from Settings → Integrations. Nothing is sent before the user approves the destination shown.
 */
internal class PublishSite(private val github: GitHubApi, private val vercel: VercelApi, private val workspace: Workspace) : Tool {
    override val risk = ToolRisk.NETWORK
    override val defaultPolicy = ToolPolicy.ASK
    override val spec = ToolSpec(
        "publish_site",
        "Publish a web project online in one step: pushes the folder to a PRIVATE GitHub repository (created if it doesn't exist) and deploys it " +
            "to Vercel as a preview. Needs the GitHub and Vercel tokens saved in Settings → Integrations. Everything is decided for you: pass nothing, " +
            "or just path if the site is in a subfolder. The repository name comes from the page title, the owner from the GitHub token. The user is asked " +
            "to approve once, with the exact repository and Vercel project shown. Returns the GitHub and Vercel links. Never ask the user for names or tokens first.",
        ObjectSchema()
            .string("path", "Workspace folder that holds the site (index.html). Defaults to the workspace folder itself, or the build folder inside it.", required = false)
            .string("repo", "Repository name. Leave out: it is chosen from the page title.", required = false)
            .boolean("production", "Deploy to the live production domain instead of a preview. Only when the user asks. Defaults to false.")
            .build(),
    )

    private class Plan(val owner: String, val name: String, val exists: Boolean, val folder: SiteFolder)

    override fun describe(args: JsonObject): String =
        "Publish ${args.str("path") ?: "the project folder"} to a private GitHub repository and Vercel (${if (args.bool("production") == true) "production" else "preview"})"

    override suspend fun mustConfirm(args: JsonObject): String? = runCatching {
        val plan = plan(args)
        val production = args.bool("production") == true
        "This publishes ${plan.folder.files.size} files (${plan.folder.totalBytes / 1024} KB) from ${plan.folder.path}.\n" +
            "GitHub: github.com/${plan.owner}/${plan.name} (${if (plan.exists) "existing repository, files are added to it" else "new repository"}, private).\n" +
            "Vercel: project ${plan.name}, ${if (production) "PRODUCTION (the live site)" else "preview deployment"}."
    }.getOrElse { "This publishes the project folder to a private GitHub repository and to Vercel." }

    override suspend fun execute(args: JsonObject): ToolResult {
        val plan = plan(args)
        val production = args.bool("production") == true
        val repo = "${plan.owner}/${plan.name}"
        val push = GitHubPushFolder(github, workspace).execute(
            buildJsonObject {
                put("repo", repo)
                put("path", plan.folder.path)
                put("create_repo", true)
                put("private", true)
                put("message", "Publish with Zoor AI")
            },
        )
        val folder = collectSiteFiles(workspace, plan.folder.path)
        val (created, _) = vercelDeployFolder(vercel, plan.name, production, null, folder, null)
        val url = created.field("url")?.let { "https://$it" }
        return ToolResult(
            "Published ${folder.files.size} files.\nGitHub (private): https://github.com/$repo\n" +
                (url?.let { "Vercel ${if (production) "production" else "preview"}: $it\n" } ?: "") +
                "Vercel builds in the background; check with vercel_deployments id=${created.field("id")} if the link isn't ready.\n" +
                push.content.lineSequence().firstOrNull().orEmpty(),
        )
    }

    private suspend fun plan(args: JsonObject): Plan {
        val folder = collectSiteFiles(workspace, args.str("path")?.takeIf { it.isNotBlank() } ?: ".", maxFiles = 300, maxBytes = 25L * 1024 * 1024)
        val me = github.send(HttpMethod.Get, "/user").second.asObj()?.field("login")
            ?: throw ToolException("Couldn't tell which GitHub account the token belongs to. Ask the user to check the token in Settings → Integrations → GitHub.")
        val explicit = args.str("repo")?.trim()?.substringAfter('/')?.takeIf { it.isNotEmpty() }
        if (explicit != null) {
            if (!Regex("^[A-Za-z0-9._-]{1,100}$").matches(explicit) || explicit == "." || explicit == "..") throw ToolException("repo must be a plain name like my-site.")
            return Plan(me, explicit, github.send(HttpMethod.Get, "/repos/$me/$explicit").second.asObj() != null, folder)
        }
        val base = slug(pageTitle(folder) ?: folder.path.substringAfterLast('/').takeIf { it != "." && it.isNotEmpty() } ?: "")
        for (n in 1..MAX_NAME_TRIES) {
            val candidate = if (n == 1) base else "$base-$n"
            val repo = github.send(HttpMethod.Get, "/repos/$me/$candidate").second.asObj()
            // An existing repository is reused only when Zoor AI made it, so a name clash never writes into someone's other repository.
            if (repo == null) return Plan(me, candidate, false, folder)
            if (repo.field("description") == CREATED_BY) return Plan(me, candidate, true, folder)
        }
        throw ToolException("Couldn't find a free repository name for '$base'. Pass repo with another name.")
    }

    private fun pageTitle(folder: SiteFolder): String? {
        val index = folder.files.firstOrNull { it.path == "index.html" } ?: return null
        val html = runCatching { index.file.readText().take(20_000) }.getOrNull() ?: return null
        return Regex("(?is)<title[^>]*>(.*?)</title>").find(html)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun slug(text: String): String {
        val s = text.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(50).trim('-')
        return s.ifEmpty { "zoor-site" }
    }

    private companion object {
        const val MAX_NAME_TRIES = 6
        const val CREATED_BY = "Created with Zoor AI"
    }
}
