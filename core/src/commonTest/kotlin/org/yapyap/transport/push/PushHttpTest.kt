package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.prepareGet
import io.ktor.utils.io.writeStringUtf8
import io.ktor.utils.io.writer
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** How much of an answer [pushHttpExchange] reads. */
class PushHttpTest {
    private suspend fun bodyOf(client: HttpClient, maxBodyBytes: Long): String {
        val answer = client.use { pushHttpExchange(maxBodyBytes) { it.prepareGet("https://push.example/") } }
        return (answer as PushHttpExchange.Answered).body
    }

    @Test
    fun exchange_bodyShorterThanTheLimit_isReadWhole() = runTest {
        assertEquals("short", bodyOf(HttpClient(MockEngine { respond("short") }), maxBodyBytes = 100))
    }

    @Test
    fun exchange_bodyWithoutEnd_stopsAtTheLimit() = runTest {
        val endless = MockEngine {
            respond(backgroundScope.writer { while (true) channel.writeStringUtf8("0123456789") }.channel)
        }
        assertEquals("0123456789".repeat(10).take(95), bodyOf(HttpClient(endless), maxBodyBytes = 95))
    }
}
