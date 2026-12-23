package dev.kotrace

import dev.kotrace.adapter.FaultPhase
import dev.kotrace.bridge.runIsolated
import dev.kotrace.internal.threadFlag

/** Whether this thread is running the fallback scope provider, so a record it emits does not re-enter it. */
private val resolvingFallbackScope = threadFlag()

/**
 * The scope a record opened or emitted here carries (ADR-010/038): the [ambient] [withScope] id, else the installed
 * fallback's value, else null. Every site that stamps a scope resolves through this. The provider runs only when
 * [ambient] is null; a throw from it yields null and goes to the [dev.kotrace.adapter.FaultHook] as [phase],
 * `scope.fallback`, so the record is still delivered (ADR-034). A record the provider itself emits on this thread
 * takes no fallback rather than re-entering it (ADR-025).
 */
internal fun resolveScopeId(ambient: String?, phase: FaultPhase): String? {
    if (ambient != null) return ambient
    val fallback = Kotrace.fallbackScopeId() ?: return null
    if (resolvingFallbackScope.get()) return null
    resolvingFallbackScope.set(true)
    return try {
        runIsolated(phase, "scope.fallback", recover = { null }) { fallback() }
    } finally {
        resolvingFallbackScope.set(false)
    }
}
