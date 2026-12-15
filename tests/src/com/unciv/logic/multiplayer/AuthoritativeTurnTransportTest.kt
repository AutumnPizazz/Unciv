package com.unciv.logic.multiplayer

import com.sun.net.httpserver.HttpServer
import com.unciv.json.json
import com.unciv.logic.multiplayer.storage.AuthorityIntentRejectedException
import com.unciv.logic.multiplayer.storage.MultiplayerServer
import com.unciv.testing.BaseTestRunner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress

@RunWith(BaseTestRunner::class)
class AuthoritativeTurnTransportTest {
    @Test
    fun orderedIntentsUseV4AuthorityProtocolAndCarryOnlySmallPayloads() = runBlocking {
        val requests = ArrayList<String>()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val intent = TurnIntent(requestId = "request-a", civId = "Rome", type = "unit.rename", unitId = 7, name = "Vanguard")
        http.createContext("/simultaneous-turn-authority/room") { exchange ->
            assertEquals("4", exchange.requestHeaders.getFirst("X-Unciv-Turn-Protocol"))
            assertEquals("test-auth", exchange.requestHeaders.getFirst("Authorization"))
            requests.add(exchange.requestMethod + " " + exchange.requestURI)
            val response = if (exchange.requestMethod == "POST") {
                assertEquals(intent, json().fromJson(TurnIntent::class.java, exchange.requestBody.bufferedReader().readText()))
                json().toJson(TurnIntentEntry(1, "player-a", intent))
            } else json().toJson(AuthoritativeTurnState(
                revision = 1,
                turn = 2,
                checkpointSequence = 0,
                latestSequence = 1,
                intents = arrayListOf(TurnIntentEntry(1, "player-a", intent)),
                readyPlayers = arrayListOf("player-a"),
                canSettle = false
            ))
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        http.start()
        try {
            val server = MultiplayerServer.forTesting("http://127.0.0.1:${http.address.port}", mapOf("Authorization" to "test-auth"))
            assertEquals(1L, server.submitTurnIntent("room", intent).sequence)
            val feed = server.downloadAuthorityState("room", 0)
            assertEquals(2, feed.turn)
            assertEquals(1, feed.intents.single().sequence)
            assertEquals(listOf("player-a"), feed.readyPlayers)
            server.downloadAuthorityState("room", 1, knownRevision = 1)
            assertEquals(listOf(
                "POST /simultaneous-turn-authority/room/intents",
                "GET /simultaneous-turn-authority/room?after=0&revision=-1",
                "GET /simultaneous-turn-authority/room?after=1&revision=1"
            ), requests)
        } finally {
            http.stop(0)
        }
    }

    @Test
    fun rejectedIntentMessageIsSurfacedToTheClient() = runBlocking {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/simultaneous-turn-authority/room/intents") { exchange ->
            val body = """{"message":"你已完成本回合 / This player has completed the turn"}""".toByteArray()
            exchange.sendResponseHeaders(409, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        http.start()
        try {
            val server = MultiplayerServer.forTesting("http://127.0.0.1:${http.address.port}", mapOf("Authorization" to "test-auth"))
            val error = assertThrows(AuthorityIntentRejectedException::class.java) {
                runBlocking { server.submitTurnIntent("room", TurnIntent(type = "turn.ready")) }
            }
            assertEquals("你已完成本回合 / This player has completed the turn", error.serverMessage)
        } finally {
            http.stop(0)
        }
    }
}
