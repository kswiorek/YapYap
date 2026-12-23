package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin

internal actual fun pushHttpClient(): HttpClient = HttpClient(Darwin)

/** An iPhone never forwards for others (`wiring/runtimeDefaultsFor`), and Darwin's client offers no address check. */
internal actual fun webPushHttpClient(): HttpClient = error("this platform forwards no UnifiedPush wakes")
