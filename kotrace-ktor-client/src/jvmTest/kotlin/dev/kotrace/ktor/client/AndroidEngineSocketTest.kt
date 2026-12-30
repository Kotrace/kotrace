package dev.kotrace.ktor.client

import io.ktor.client.engine.android.Android

/**
 * Ktor's Android engine, which blocks a thread on an `HttpURLConnection`: the JDK's here, Android's own on a device. It
 * has no WebSockets.
 */
class AndroidEngineSocketTest : HttpClientTracingSocketTest(Android)
