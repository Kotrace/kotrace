package dev.kotrace.samples

import dev.kotrace.bridge.NonSuspendTracingBridge
import dev.kotrace.bridge.TraceHandoff
import dev.kotrace.span
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Dokka `@sample` targets for the non-suspend bridge (ADR-023, ADR-046), compiled against the real API by `check`
 * (ADR-007), so the examples cannot drift. Not published: excluded from the jar.
 */
@Suppress("unused")
@OptIn(NonSuspendTracingBridge::class)
internal object BridgeSamples {

    /**
     * A callback a library runs off the flow's coroutine, here a token refresh in an OkHttp `Authenticator`, does
     * its suspend work in the flow's trace: the coroutine starts in the handoff captured when the call was made, so
     * `token_refresh` is a child of the caller's span and reaches the caller's report.
     */
    fun handoffAsCoroutineContextUsage(handoff: TraceHandoff, refresh: suspend () -> String): String =
        runBlocking(Dispatchers.Default + handoff.asCoroutineContext()) {
            span("token_refresh") { refresh() }
        }
}
