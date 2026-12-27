package dev.pocketdock

import dev.pocketdock.data.remote.AgentApiClient
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AgentApiClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: AgentApiClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = AgentApiClient(
            baseUrl = server.url("").toString().trimEnd('/'),
            tokenProvider = { "test-uuid-token" }
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun healthIsUnauthenticatedAndParsesStatus() = runTest {
        server.enqueue(
            MockResponse().setBody("""{"status":"ok","dockerReady":true,"version":"1.0.0","uptimeSec":42}""")
        )
        val res = client.health().getOrThrow()
        assertEquals("ok", res.status)
        assertTrue(res.dockerReady)
        assertEquals(42L, res.uptimeSec)
        val req = server.takeRequest()
        assertNull(req.getHeader("Authorization"))
    }

    @Test
    fun listContainersSendsBearerToken() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """[{"Id":"abc123def456","Names":["/pocketbase"],"Image":"ghcr.io/muchobien/pocketbase:latest","State":"running","Status":"Up 5 minutes"}]"""
            )
        )
        val list = client.listContainers(true).getOrThrow()
        assertEquals(1, list.size)
        assertEquals("pocketbase", list.first().displayName)
        assertTrue(list.first().isRunning)
        val req = server.takeRequest()
        assertEquals("Bearer test-uuid-token", req.getHeader("Authorization"))
    }

    @Test
    fun streamsSseContainerLogs() = runTest {
        val sse = """
            event: log
            data: {"stream":"stdout","line":"PocketBase started on :8090"}

            event: log
            data: {"stream":"stderr","line":"minor warning"}

            event: done
            data: {"ok":true}

        """.trimIndent() + "\n"
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse)
        )
        val entries = client.streamContainerLogs("abc123def456").toList()
        assertEquals(2, entries.size)
        assertEquals("stdout", entries[0].stream)
        assertEquals("PocketBase started on :8090", entries[0].line)
        assertEquals("stderr", entries[1].stream)
    }
}
