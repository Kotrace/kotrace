package dev.kotrace.ktor.client

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.okhttp.OkHttp

internal actual val platformEngine: HttpClientEngineFactory<*> = OkHttp

internal actual val copiesExceptions: Boolean = Sink::class.java.desiredAssertionStatus()
