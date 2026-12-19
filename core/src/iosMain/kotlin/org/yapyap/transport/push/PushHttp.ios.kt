package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin

internal actual fun pushHttpClient(): HttpClient = HttpClient(Darwin)
