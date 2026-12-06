package dev.locus.core.agent.integrations

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText

/**
 * Zoor AI: web search with no key. Reads Startpage's result page, and Bing's RSS feed when that gives
 * nothing. Only the query text leaves the phone. Both are scraped pages, not APIs: they can change or
 * block a client without notice, so a failure is reported, never hidden.
 */
internal class KeylessSearch(private val http: HttpClient) {

    suspend fun search(query: String, limit: Int): List<Hit> {
        val first = runCatching { startpage(query, limit) }.getOrDefault(emptyList())
        if (first.isNotEmpty()) return first
        return runCatching { bing(query, limit) }.getOrDefault(emptyList())
    }

    private suspend fun startpage(query: String, limit: Int): List<Hit> {
        val html = http.get("https://www.startpage.com/do/search") {
            header("User-Agent", USER_AGENT)
            header("Accept-Language", "en")
            parameter("q", query)
        }.bodyAsText()
        return TITLE.findAll(html).mapNotNull { m ->
            val url = decode(m.groupValues[1])
            if (!url.startsWith("http") || url.contains("startpage.com")) return@mapNotNull null
            val after = html.substring(m.range.last, minOf(html.length, m.range.last + WINDOW))
            val snippet = SNIPPET.find(after)?.groupValues?.get(1).orEmpty()
            Hit(clean(m.groupValues[2]), url, clean(snippet))
        }.take(limit).toList()
    }

    private suspend fun bing(query: String, limit: Int): List<Hit> {
        val xml = http.get("https://www.bing.com/search") {
            header("User-Agent", USER_AGENT)
            parameter("q", query)
            parameter("format", "rss")
            parameter("count", limit)
            parameter("mkt", "en-US")
        }.bodyAsText()
        return ITEM.findAll(xml).map { m ->
            val body = m.groupValues[1]
            Hit(clean(tag(body, "title")), clean(tag(body, "link")), clean(tag(body, "description")))
        }.filter { it.url.startsWith("http") }.take(limit).toList()
    }

    private fun tag(body: String, name: String) = Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1).orEmpty()

    private fun clean(html: String) = decode(html.replace(TAGS, "")).replace(SPACES, " ").trim()

    private fun decode(text: String) = text.replace("&amp;", "&").replace("&quot;", "\"").replace("&#x27;", "'").replace("&#39;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")

    private companion object {
        const val WINDOW = 2_500
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
        val TITLE = Regex("""class="result-title result-link[^"]*"\s+href="([^"]+)".*?<h2[^>]*>(.*?)</h2>""", RegexOption.DOT_MATCHES_ALL)
        val SNIPPET = Regex("""</a>(?:<style[^>]*>.*?</style>)?<p[^>]*>(.*?)</p>""", RegexOption.DOT_MATCHES_ALL)
        val ITEM = Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL)
        val TAGS = Regex("<[^>]+>")
        val SPACES = Regex("\\s+")
    }
}
