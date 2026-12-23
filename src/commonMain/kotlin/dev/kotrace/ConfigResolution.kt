package dev.kotrace

/**
 * Runs [block] with [config] mirrored onto this thread, then restores the previous value: the mirror for a thread
 * no coroutine resumed on (`TraceHandoff.withCapturedConfig`). A null [config] means "no override". When the
 * thread already mirrors [config] (no override on either side, or the flow's own thread), it touches nothing.
 */
internal fun <T> withMirroredConfig(config: TraceConfig?, block: () -> T): T {
    if (configMirror.get() === config) return block()
    val previous = configMirror.swap(config)
    try {
        return block()
    } finally {
        configMirror.restore(previous)
    }
}

/**
 * The configuration every fan-out uses: the per-flow [override], else the process-wide [Kotrace] configuration
 * (ADR-010). An emit on a span passes the span's own ([Span.configOverride], ADR-047). Null when neither exists, which
 * throws instead once [Kotrace.strictWhenNotInstalled] is armed (ADR-011).
 */
internal fun resolvedConfig(override: TraceConfig?): TraceConfig? =
    (override ?: Kotrace.defaultConfig())
        ?: if (Kotrace.isStrictWhenNotInstalled()) {
            throw StrictNotInstalledException(
                "kotrace: an emit resolved no fan-out configuration while strict-not-installed is armed (ADR-011). " +
                    "Call Kotrace.install(...) once at startup before the first emit, or install(emptyList()) " +
                    "to disable telemetry deliberately.",
            )
        } else {
            null
        }

/** [resolvedConfig] with this thread's override, for a fan-out that belongs to no span. */
internal fun resolvedThreadConfig(): TraceConfig? = resolvedConfig(configMirror.get())

/**
 * The strict-not-installed failure (ADR-011): the one fault of kotrace's own that is meant to reach the traced code,
 * so a debug build sees a missing install. Its own type lets [span] tell it apart from any other fault, which it
 * contains (ADR-034). An [IllegalStateException], as before, so a caller catching that still catches it.
 */
internal class StrictNotInstalledException(message: String) : IllegalStateException(message)

/**
 * The [TraceConfig.maxEventsPerSpan] a span opening under [override] takes: the override's, else the installed one's,
 * else [Span.MAX_EVENTS]. Unlike [resolvedConfig] it never forces the [Kotrace.install] provider and never
 * trips the strict latch: opening a span is not a fan-out.
 */
internal fun resolvedMaxEventsPerSpan(override: TraceConfig?): Int =
    override?.maxEventsPerSpan ?: Kotrace.maxEventsPerSpan() ?: Span.MAX_EVENTS
