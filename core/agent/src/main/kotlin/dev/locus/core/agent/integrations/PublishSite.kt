@file:Suppress("MagicNumber", "CyclomaticComplexMethod", "LongMethod", "ThrowsCount", "ReturnCount", "TooManyFunctions")

package dev.locus.core.agent.integrations

import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.ReviewerClearance
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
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
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.coroutineContext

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

    private data class Destination(val owner: String, val name: String, val repoId: Long?, val vercelScope: String, val projectId: String?)
    private class Plan(val target: Destination, val folder: SiteFolder, val production: Boolean) {
        val manifest = folder.files.map { it.path to it.sha1 }
    }

    private class Prepared(val plan: Plan?, val error: String?)
    private val pending = linkedMapOf<Pair<String, String>, Prepared>()

    override fun describe(args: JsonObject): String =
        "Publish ${args.str("path") ?: "the project folder"} to a private GitHub repository and Vercel (${if (args.bool("production") == true) "production" else "preview"})"

    override suspend fun reviewerClearance(args: JsonObject) = ReviewerClearance.USER_ONLY

    override suspend fun precheck(args: JsonObject): String? {
        val key = callKey() ?: return "Publishing must start from a fresh approval in chat."
        return (synchronized(pending) { pending[key] } ?: return "No verified publishing destination. Try again.").error
    }

    @Suppress("SwallowedException") // Do not include unexpected transport exception details in chat.
    private suspend fun prepare(args: JsonObject): Prepared = try {
        Prepared(plan(args), null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: ToolException) {
        Prepared(null, e.message ?: "Couldn't verify the publishing destination.")
    } catch (_: Exception) {
        Prepared(null, "Couldn't verify the publishing destination. No files were sent. Try again.")
    }

    private suspend fun callKey(): Pair<String, String>? = coroutineContext[ToolCallContext]?.let { it.conversationId to it.callId }

    override suspend fun mustConfirm(args: JsonObject): String {
        val key = callKey() ?: return "Publishing must start from a fresh approval in chat."
        val prepared = prepare(args)
        synchronized(pending) {
            pending[key] = prepared
            while (pending.size > MAX_PENDING) pending.remove(pending.keys.first())
        }
        val plan = prepared.plan ?: return prepared.error ?: "The publishing destination couldn't be verified."
        val target = plan.target
        return "This publishes ${plan.folder.files.size} files (${plan.folder.totalBytes / 1024} KB) from ${plan.folder.path}.\n" +
            "GitHub: github.com/${target.owner}/${target.name} (${if (target.repoId != null) "existing repository" else "new repository"}, private).\n" +
            "Vercel: ${target.vercelScope}/${target.name} (${if (target.projectId != null) "existing project" else "new project"}), " +
            "${if (plan.production) "PRODUCTION (the live site)" else "preview deployment"}. Preview access depends on Vercel settings."
    }

    override suspend fun execute(args: JsonObject): ToolResult {
        val key = callKey() ?: throw ToolException("Publishing must start from a fresh approval in chat.")
        val approved = synchronized(pending) { pending.remove(key) }?.plan
            ?: throw ToolException("No approved publishing destination was found. Start again to approve the destination.")
        val current = plan(args)
        val sameFiles = current.folder.path == approved.folder.path && current.manifest == approved.manifest
        if (!sameFiles || current.target != approved.target || current.production != approved.production) throw ToolException("The files or publishing destination changed after approval. Nothing was sent. Start again to approve the new plan.")
        val target = approved.target
        val repo = "${target.owner}/${target.name}"
        val folder = current.folder.snapshot()
        val production = approved.production
        val push = GitHubPushFolder(github, workspace).push(
            buildJsonObject {
                put("repo", repo)
                put("path", folder.path)
                put("create_repo", true)
                put("private", true)
                put("message", "Publish with Zoor AI")
            },
            requirePrivate = true,
            approvedRepoId = target.repoId,
            approvedFolder = folder,
        )
        val (created, _) = try {
            if (vercel.publishScope() != target.vercelScope || vercel.publishProjectId(target.name) != target.projectId) {
                throw ToolException("The approved Vercel destination changed. Start again to approve the new plan.")
            }
            val projectId = target.projectId ?: vercel.createPublishProject(target.name)
            vercelDeployFolder(vercel, target.name, production, null, folder, null, projectId)
        } catch (e: ToolException) {
            throw ToolException("The GitHub push succeeded to https://github.com/$repo. Vercel failed: ${e.message}").apply { initCause(e) }
        }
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
        val explicit = args.str("repo")?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null && (!Regex("^[a-z0-9][a-z0-9-]{0,49}$").matches(explicit) || explicit.endsWith('-'))) {
            throw ToolException("repo must be a plain name like my-site.")
        }
        val base = explicit ?: slug(pageTitle(folder) ?: folder.path.substringAfterLast('/').takeIf { it != "." && it.isNotEmpty() } ?: "")
        val production = args.bool("production") == true
        val vercelScope = vercel.publishScope()
        for (n in 1..(if (explicit == null) MAX_NAME_TRIES else 1)) {
            val candidate = if (n == 1) base else "$base-$n"
            val repo = github.send(HttpMethod.Get, "/repos/$me/$candidate").second.asObj()
            // A matching name alone is not permission to overwrite a public or unrelated repository.
            if (repo != null && (repo.flag("private") != true || repo.field("description") != CREATED_BY)) continue
            val repoId = repo?.let { it.longField("id") ?: throw ToolException("Couldn't verify the GitHub repository ID.") }
            val projectId = vercel.publishProjectId(candidate)
            if (repoId != null || projectId == null) {
                return Plan(Destination(me, candidate, repoId, vercelScope, projectId), folder, production)
            }
        }
        throw ToolException("Couldn't find a safe private repository and Vercel project name for '$base'. Try a different project title.")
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
        const val MAX_PENDING = 64
        const val MAX_NAME_TRIES = 6
        const val CREATED_BY = "Created with Zoor AI"
    }
}
