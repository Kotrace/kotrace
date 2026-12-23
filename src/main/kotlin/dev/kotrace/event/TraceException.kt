package dev.kotrace.event

import dev.kotrace.Span
import dev.kotrace.SpanCollector
import dev.kotrace.SpanContext
import dev.kotrace.TraceLink
import dev.kotrace.UnredactedTraceRead
import dev.kotrace.adapter.FaultPhase
import dev.kotrace.bridge.runIsolated
import dev.kotrace.resolvedConfig
import kotlinx.coroutines.currentCoroutineContext
import java.util.Collections
import java.util.IdentityHashMap

/**
 * A throwable on a span's timeline, ordered among its log lines. It carries the raw [throwable], which a crash
 * reporter needs for symbolication and grouping, and no attributes, so only a policy that inspects it in
 * [dev.kotrace.adapter.TracePolicy.acceptsEvent] can drop it.
 */
class ExceptionEvent internal constructor(
    val throwable: Throwable,
    override val atNanos: Long,
    /**
     * The identity-compared key the report dedups a climb by (ADR-015): events sharing it collapse to the deepest
     * span carrying it. A fresh identity by default, so an exception a consumer records is never deduped; only
     * [recordPropagatedException] passes the canonical [lineageKeyOf]. Internal, so no consumer can choose one.
     */
    internal val lineageKey: Any = Any(),
    internal val explicit: Boolean = false,
) : SpanEvent

/**
 * The artificial frame kotlinx.coroutines splices into a stacktrace-recovery copy at a `withContext` boundary
 * (checked against 1.11.0). Only this frame evidences a copy; `_COROUTINE._CREATION` also appears on ordinary
 * exceptions built inside a coroutine.
 */
private const val COROUTINE_BOUNDARY_FRAME = "_COROUTINE._BOUNDARY"

/** The legacy boundary marker, from before the `_COROUTINE` frames. */
private const val COROUTINE_BOUNDARY_LEGACY = "Coroutine boundary"

/** Bounds the cause walk so a pathological chain can never make [lineageKeyOf] loop long. */
private const val MAX_RECOVERY_DEPTH = 100

/**
 * The object whose identity is [throwable]'s lineage key (ADR-015): walk down [Throwable.cause] while the current
 * throwable is a recognized stacktrace-recovery copy of it, and stop at the first that is not. Every boundary's
 * copy thus resolves to the same original. Anything not provably a copy, such as `throw B(cause = A)`, keeps its
 * own identity (**fail open**): a duplicate record at worst, never a dropped failure.
 *
 * **Total.** `cause`, `message` and `stackTrace` are overridable and can throw; this runs on the failure path,
 * including [dev.kotrace.bridge.end], so a non-fatal accessor throw ends the walk at the last object held.
 */
internal fun lineageKeyOf(throwable: Throwable): Any {
    var current: Throwable = throwable
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var depth = 0
    runIsolated(phase = null, recover = {}) {
        while (seen.add(current) && depth < MAX_RECOVERY_DEPTH) {
            val cause = current.cause ?: break
            if (!current.isRecoveryWrapperOf(cause)) break
            current = cause
            depth++
        }
    }
    return current
}

/**
 * Whether this is a coroutine stacktrace-recovery copy of [cause]: the same class and message, and a boundary
 * frame in its own stack trace. Biased to false negatives, which cost a duplicate record; a false positive would
 * drop an escaping failure. The message check keeps a same-class semantic wrap (`throw Foo(msg, cause = A)`) from
 * collapsing into `A`. A forged boundary frame could fool it; that residual is accepted (ADR-015).
 */
private fun Throwable.isRecoveryWrapperOf(cause: Throwable): Boolean =
    javaClass == cause.javaClass &&
        message == cause.message &&
        stackTrace.any { it.className == COROUTINE_BOUNDARY_FRAME || it.className.contains(COROUTINE_BOUNDARY_LEGACY) }

/**
 * Whether a reported [ExceptionRecord] is a climb's deepest span ([BIRTHPLACE]), an ancestor copy
 * ([PROPAGATED], ADR-019), a consumer's [addException] record ([EXPLICIT], ADR-040), or a trace-level failure
 * registered by [attachException] or passed to [dev.kotrace.report.reportTrace] ([ATTACHED]). A live record is unclassified.
 */
enum class ExceptionOrigin { BIRTHPLACE, PROPAGATED, EXPLICIT, ATTACHED }

/**
 * The crash record: identity plus the raw [throwable]. It carries no attributes, so only a policy that covers
 * exceptions ([dev.kotrace.adapter.TracePolicy.acceptsEvent]) can drop it.
 *
 * The [throwable] is the one field allowed to carry user data (see [dev.kotrace.Span]), so it goes **only** to a
 * crash reporter, never to the [toJson] log path. An adapter routing it there **must stamp [traceId] as a
 * searchable key on the crash report** (Crashlytics `setCustomKey("trace_id", traceId)`): it is the sole join key
 * between the log store and the crash reporter.
 *
 * [origin] is `null` on a live record, emitted before the tree is complete (ADR-019). On a report record it is
 * [ExceptionOrigin.BIRTHPLACE], [ExceptionOrigin.PROPAGATED], [ExceptionOrigin.EXPLICIT] or [ExceptionOrigin.ATTACHED].
 * By default an adapter receives birthplaces, explicit records and attached failures; `acceptsPropagatedException` admits ancestor copies, while
 * `acceptsExplicitException = false` drops explicit records (ADR-040).
 */
data class ExceptionRecord(
    override val traceId: String?,
    override val spanId: String?,
    override val parentId: String?,
    override val operation: String?,
    override val atNanos: Long,
    override val scopeId: String? = null,
    override val spanAttributes: Map<String, String>,
    override val links: List<TraceLink>,
    val throwable: Throwable,
    val origin: ExceptionOrigin? = null,
) : TraceRecord

/**
 * Records [cause] on this span's timeline and offers it to each live adapter as it happens, so a live watch sees a
 * crash when it is thrown. Like every event verb it appends unconditionally (ADR-002), so a layer-filtered trace
 * never loses its crash; a policy keeps it by default.
 *
 * A throwable that escapes [dev.kotrace.span] is re-recorded on every enclosing span, so a live watch sees one line
 * per ancestor, deepest first. By default the report keeps only the birthplace (ADR-019).
 *
 * [attributes] merge over the span's [dev.kotrace.Span.attributes] onto the live [ExceptionRecord.spanAttributes]
 * only, such as a marker kotrace does not interpret (ADR-010); the event itself holds none, so the report is
 * unaffected.
 *
 * Each call is its **own lineage**, never deduped against another (ADR-015). The report stamps it
 * [ExceptionOrigin.EXPLICIT]; an adapter that already records it live can set
 * [dev.kotrace.adapter.TracePolicy.acceptsExplicitException] to `false` (ADR-040).
 */
fun Span.addException(cause: Throwable, attributes: Map<String, String> = emptyMap()) {
    emit(ExceptionEvent(cause, System.nanoTime(), explicit = true), resolvedConfig(configOverride), attributes)
}

/**
 * Registers [cause] as a trace-level failure owned by the current span, delivered only at report time with
 * [ExceptionOrigin.ATTACHED], independently of the trace's verdict. Call inside the wrapper's [dev.kotrace.span]
 * block, before it returns. A throwable already on a span's timeline should not also be attached: both routes report it.
 *
 * With no current span or collector, or a span outside that collector, this does nothing. The first registration
 * of an identity wins across the collector. It holds at most 100 failures; each further distinct registration
 * increments [Span.ATTACHED_DROPPED_ATTRIBUTE] on its owner without retaining the refused throwable.
 *
 * This reads only the coroutine context: it never suspends, checks cancellation or resolves configuration.
 * A non-fatal registration fault reaches the fault hook as [FaultPhase.REPORT] with `report.attach` and is contained.
 * A JVM-fatal error propagates. Registration changes neither span status nor its timeline and never delivers live.
 *
 * @sample dev.kotrace.samples.SpanSamples.attachExceptionUsage
 */
suspend fun attachException(cause: Throwable) {
    val context = currentCoroutineContext()
    val owner = context[SpanContext]?.span ?: return
    val collector = context[SpanCollector] ?: return
    runIsolated(FaultPhase.REPORT, "report.attach", recover = {}) {
        collector.attach(owner, cause, System.nanoTime())
    }
}

/**
 * Records a **climbing** throwable with its canonical [lineageKeyOf], so every enclosing span's record of one
 * failure shares a key and the report collapses it to its birthplace (ADR-015).
 */
internal fun Span.recordPropagatedException(cause: Throwable) {
    emit(ExceptionEvent(cause, System.nanoTime(), lineageKeyOf(cause)), resolvedConfig(configOverride))
}

/**
 * The first throwable still on this span's timeline, if any: its birthplace throwable where the failure was born,
 * a propagated copy on an ancestor (ADR-019). A span past [Span.maxEvents] holding only exceptions has discarded
 * its oldest ones (ADR-029). Unredacted ([UnredactedTraceRead]): the raw throwable, message included.
 */
@UnredactedTraceRead
val Span.exception: Throwable?
    get() = eventBuffer.firstNotNullOfOrNull { (it as? ExceptionEvent)?.throwable }
