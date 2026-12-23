package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.api.createClientPlugin

internal actual fun pushHttpClient(): HttpClient = HttpClient(Darwin)

/**
 * Refuses every request: an iPhone never forwards for others (`wiring/runtimeDefaultsFor`), and Darwin's client offers
 * no check of the address it connects to.
 */
internal actual fun webPushHttpClient(): HttpClient = HttpClient(Darwin) {
    install(createClientPlugin("NoForwarding") { onRequest { _, _ -> throw NonPublicAddressException() } })
}
