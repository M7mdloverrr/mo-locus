package dev.locus.core.agent.tools

import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.int
import dev.locus.core.agent.str
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonObject
import java.net.URLEncoder
import kotlin.random.Random

/**
 * Makes an image from a text prompt with Pollinations' free, keyless Classic API
 * (github.com/pollinations/pollinations, APIDOCS.md). Free and anonymous, so it has limits: one image at
 * a time, at least [PACING_SECONDS] seconds apart per IP address, at most 768 x 768 pixels in area, one
 * model, and a small Pollinations logo on every image. Only the prompt text leaves the phone, in the
 * request address, to image.pollinations.ai. The tool only talks to that host.
 */
class GenerateImage(private val http: HttpClient, private val ws: Workspace) : Tool {
    override val risk = ToolRisk.NETWORK
    override val runsAlone = true
    override val spec = ToolSpec(
        NAME,
        "Create an image from a text description and save it in the workspace as a JPEG. Free service (Pollinations): " +
            "the prompt text is sent to image.pollinations.ai; images are at most 768 x 768 pixels, carry a small Pollinations logo, " +
            "and only one can be made about every $PACING_SECONDS seconds, so make one at a time and tell the user if it is rate-limited. " +
            "Write the prompt in English for the best result. After it succeeds, give the file to the user with send_file.",
        ObjectSchema()
            .string("prompt", "What the image should show, in English, as one detailed description (style, subject, colours, mood).")
            .string("path", "Where to save it in the workspace, e.g. images/bridge.jpg.")
            .integer("width", "Width in pixels, up to 768. Defaults to 768.")
            .integer("height", "Height in pixels, up to 768. Defaults to 768.")
            .build(),
    )

    override fun describe(args: JsonObject): String =
        "Make an image: ${args.str("prompt").orEmpty().take(DESCRIBE_CHARS)} (the prompt is sent to image.pollinations.ai, free: about $PACING_SECONDS s between images, up to 768 px, small logo)"

    private class Answer(val status: HttpStatusCode, val type: String, val retry: String?, val bytes: ByteArray)

    override suspend fun execute(args: JsonObject): ToolResult {
        val prompt = args.str("prompt")?.trim().orEmpty().take(MAX_PROMPT_CHARS)
        if (prompt.isEmpty()) throw ToolException("Missing 'prompt'.")
        val raw = args.str("path")?.trim().orEmpty().ifEmpty { "images/image-${System.currentTimeMillis()}.jpg" }
        val path = withJpgExtension(SendFile.normalize(raw))
        val width = (args.int("width") ?: MAX_SIDE).coerceIn(MIN_SIDE, MAX_SIDE)
        val height = (args.int("height") ?: MAX_SIDE).coerceIn(MIN_SIDE, MAX_SIDE)
        val url = "https://image.pollinations.ai/prompt/" + URLEncoder.encode(prompt, "UTF-8").replace("+", "%20") +
            "?width=$width&height=$height&seed=${Random.nextInt(1, SEED_RANGE)}"
        val file = ws.resolve(path)
        val answer = download(url)
        requireUsable(answer)
        ws.write(file) { it.write(answer.bytes) }
        return ToolResult(
            "Saved ${ws.relative(file)} (${SendFile.readableSize(answer.bytes.size.toLong())}, up to ${width}x$height, small Pollinations logo in the corner). " +
                "Give it to the user with send_file. The free service allows about one image every $PACING_SECONDS seconds.",
        )
    }

    private suspend fun download(url: String): Answer = withContext(Dispatchers.IO) {
        withTimeoutOrNull(TIMEOUT_MS) {
            http.prepareRequest(url) { header("User-Agent", "Zoor-AI") }.execute { response ->
                val bytes = response.bodyAsChannel().readRemaining(MAX_BYTES + 1L).readByteArray()
                Answer(response.status, response.contentType()?.toString().orEmpty(), response.headers["Retry-After"], bytes)
            }
        } ?: throw ToolException("The image service didn't answer within 2 minutes. Try again in a minute.")
    }

    /** Throws the one message that says what went wrong; returns when the answer is a usable image. */
    private fun requireUsable(answer: Answer) {
        val limited = answer.status == HttpStatusCode.PaymentRequired || answer.status == HttpStatusCode.TooManyRequests
        val problem = when {
            limited -> "The free image service is rate-limited right now (one image about every $PACING_SECONDS s per connection)." +
                (answer.retry?.let { " Try again in about $it seconds." } ?: " Try again in a minute.")
            !answer.status.isSuccess() || !answer.type.startsWith("image/") || answer.bytes.isEmpty() ->
                "The image service answered HTTP ${answer.status.value} (${answer.type.ifEmpty { "no type" }}). Try again later."
            answer.bytes.size > MAX_BYTES -> "The image was larger than 6 MB; nothing was saved."
            else -> null
        }
        if (problem != null) throw ToolException(problem)
    }

    companion object {
        const val NAME = "generate_image"
        const val PACING_SECONDS = 45
        private const val SEED_RANGE = 1_000_000
        private const val MAX_SIDE = 768
        private const val MIN_SIDE = 64
        private const val MAX_PROMPT_CHARS = 800
        private const val DESCRIBE_CHARS = 140
        private const val MAX_BYTES = 6_000_000
        private const val TIMEOUT_MS = 120_000L

        /** The `path` argument of a call, for the chat's file card. */
        fun parsePath(argumentsJson: String): String? = SendFile.parse(argumentsJson)?.first?.let(::withJpgExtension)

        private fun withJpgExtension(path: String): String =
            if (path.lowercase().let { it.endsWith(".jpg") || it.endsWith(".jpeg") }) path else "$path.jpg"
    }
}

/** Image generation tools; registered in ToolCatalog. */
fun imageTools(http: HttpClient, ws: Workspace): List<Tool> = listOf(GenerateImage(http, ws))
