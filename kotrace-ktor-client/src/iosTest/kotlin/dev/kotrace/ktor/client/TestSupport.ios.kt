package dev.kotrace.ktor.client

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.darwin.Darwin

internal actual val platformEngine: HttpClientEngineFactory<*> = Darwin

internal actual val copiesExceptions: Boolean = false
