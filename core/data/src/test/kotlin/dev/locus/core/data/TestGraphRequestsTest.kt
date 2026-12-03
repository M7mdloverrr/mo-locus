package dev.locus.core.data

import dev.locus.core.model.AppSettings
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals

/**
 * The scripted engine answers concurrent requests on several threads at once (a model sheet lists every
 * provider together), so [TestGraph.requests] must take them all: an unsynchronised list lost some and,
 * once, threw out of a request, which ModelDirectory showed as a failed list (PickerSeedTest on CI).
 */
class TestGraphRequestsTest {
    @Test
    fun `requests made at the same time are all recorded and all answered`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings()).apply { http = { respond("ok", HttpStatusCode.OK) } }
        val total = ROUNDS * PER_ROUND
        withContext(Dispatchers.IO) {
            repeat(ROUNDS) { round ->
                coroutineScope {
                    val statuses = (0 until PER_ROUND).map { i -> async { g.httpClient.get("https://host.test/$round/$i").status } }.awaitAll()
                    assertEquals(List(PER_ROUND) { HttpStatusCode.OK }, statuses)
                }
            }
        }
        assertEquals(total, g.requests.size)
        assertEquals(total, g.requests.map { it.url.encodedPath }.toSet().size)
    }

    private companion object {
        const val ROUNDS = 50
        const val PER_ROUND = 64
    }
}
