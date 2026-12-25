package org.yapyap.transport.push

import io.ktor.client.request.post
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** Nothing listens at the ports named here, so a request that got past the check would fail in another way. */
class WebPushHttpIosTest {

    @Test
    fun post_hostWithoutPublicAddress_isRefused() = runBlocking {
        webPushHttpClient().use { client ->
            for (host in listOf("localhost", "127.0.0.1", "192.168.1.20", "[::1]", "[::ffff:127.0.0.1]")) {
                assertFailsWith<NonPublicAddressException>(host) { client.post("https://$host:9/up") }
            }
        }
    }
}
