package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java

internal actual fun pushHttpClient(): HttpClient = HttpClient(Java)
