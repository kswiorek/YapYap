package org.yapyap.testnet

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyStore
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Google's push service and a UnifiedPush server in one (docs/modules/testnet.md). Inside the sandbox Google's host names lead
 * here, with a certificate the images trust, so the push providers send what they would send to Google. Nothing is pushed
 * on: a test reads what came (`/pushes`) and starts the phone itself.
 */
internal object PushServer {
    private const val ACCESS_TOKEN = "testnet-access-token"
    private val pushes = CopyOnWriteArrayList<String>()
    private val token = Regex(""""token"\s*:\s*"([^"]+)"""")

    @JvmStatic
    fun main(args: Array<String>) {
        val password = "testnet".toCharArray()
        val keys = KeyStore.getInstance(File(args.single()), password)
        val keyManagers =
            KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
        val tls = SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, null, null) }
        val server = HttpsServer.create(InetSocketAddress(443), 0)
        server.httpsConfigurator = HttpsConfigurator(tls)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { exchange -> exchange.use { answer(it) } }
        server.start()
        println("listening")
    }

    private fun answer(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val body = exchange.requestBody.readBytes()
        val (status, reply) = when {
            path == "/pushes" -> 200 to pushes.joinToString("\n")
            // The assertion's signature is not checked: FcmClientTest covers how it is made.
            path == "/token" -> 200 to """{"access_token":"$ACCESS_TOKEN","expires_in":3599,"token_type":"Bearer"}"""
            path.endsWith("/messages:send") -> sendByFcm(exchange, body.decodeToString())
            path.startsWith("/up/") -> sendByUnifiedPush(exchange, path.removePrefix("/up/"), body)
            else -> 404 to ""
        }
        val bytes = reply.encodeToByteArray()
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
    }

    private fun sendByFcm(exchange: HttpExchange, message: String): Pair<Int, String> {
        if (exchange.requestHeaders.getFirst("Authorization") != "Bearer $ACCESS_TOKEN") {
            return 401 to """{"error":{"code":401,"status":"UNAUTHENTICATED"}}"""
        }
        val accepted = 200 to """{"name":"projects/testnet/messages/1"}"""
        // A check of the key's rights names a topic instead.
        val target = token.find(message)?.groupValues?.get(1) ?: return accepted
        record(target)
        return accepted
    }

    private fun sendByUnifiedPush(exchange: HttpExchange, target: String, body: ByteArray): Pair<Int, String> {
        if (exchange.requestHeaders.getFirst("Content-Encoding") != "aes128gcm" || body.isEmpty()) return 400 to ""
        record(target)
        return 201 to ""
    }

    private fun record(target: String) {
        pushes += target
        println("${Instant.now()} push for $target")
    }
}
