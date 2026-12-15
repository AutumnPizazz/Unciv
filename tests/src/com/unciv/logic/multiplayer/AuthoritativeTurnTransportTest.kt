package com.unciv.logic.multiplayer

import com.sun.net.httpserver.HttpServer
import com.unciv.json.json
import com.unciv.logic.multiplayer.storage.MultiplayerServer
import com.unciv.testing.BaseTestRunner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress

@RunWith(BaseTestRunner::class)
class AuthoritativeTurnTransportTest {
    @Test
    fun receivedIntentsAndPublishedOutcomesUseTheAuthorityProtocolNotTheLegacyLog() = runBlocking {
        val requests = ArrayList<String>()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val intent = TurnIntent(requestId = "request-a", civId = "Rome", type = "unit.rename", unitId = 7, name = "Vanguard")
        http.createContext("/simultaneous-turn-authority/room") { exchange ->
            assertEquals("3", exchange.requestHeaders.getFirst("X-Unciv-Turn-Protocol"))
            assertEquals("test-auth", exchange.requestHeaders.getFirst("Authorization"))
            requests.add(exchange.requestMethod + " " + exchange.requestURI)
            val response = if (exchange.requestMethod == "POST") {
                assertEquals(intent, json().fromJson(TurnIntent::class.java, exchange.requestBody.bufferedReader().readText()))
                json().toJson(TurnIntentEntry(1, "player-a", intent))
            } else json().toJson(AuthoritativeTurnState(revision = 1, processedSequence = 1,
                outcomes = arrayListOf(TurnIntentOutcome(1, "request-a", "player-a", false, "Rejected"))))
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        http.start()
        try {
            val server = MultiplayerServer.forTesting("http://127.0.0.1:${http.address.port}", mapOf("Authorization" to "test-auth"))
            assertEquals(1L, server.submitTurnIntent("room", intent).sequence)
            val published = server.downloadAuthorityState("room", 0)
            assertEquals(false, published.outcomes.single().accepted)
            server.downloadAuthorityState("room", 0, knownRevision = 1)
            assertEquals(listOf(
                "POST /simultaneous-turn-authority/room/intents",
                "GET /simultaneous-turn-authority/room?after=0&revision=-1",
                "GET /simultaneous-turn-authority/room?after=0&revision=1"
            ), requests)
        } finally {
            http.stop(0)
        }
    }
}
