package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp

internal actual fun pushHttpClient(): HttpClient = HttpClient(OkHttp)
