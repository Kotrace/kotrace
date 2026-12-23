package dev.kotrace

import dev.kotrace.internal.Lock
import dev.kotrace.internal.concurrentList
import dev.kotrace.internal.readOnlyList
import dev.kotrace.internal.withLock
import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The [SpanCollector] in the current coroutine, or null. Non-suspend code reads `currentThreadCollector` instead.
 */
expect suspend fun currentCollector(): SpanCollector?

/**
 * Holds every [Span] of a trace until it is reported, so the whole tree can be walked. Seeded at the root; each
 * span registers itself as it opens, concurrently for parallel children. As a [ThreadMirrorElement] it mirrors
 * itself onto the thread for `currentThreadCollector`.
 *
 * [spans] is a snapshot safe to iterate during concurrent registration. Attached failures are held separately,
 * unique by identity and bounded at [MAX_ATTACHED_FAILURES] for this collector (ADR-045). Their registry is created
 * on the first registration, so a collector that never attaches holds none and a report reads one null.
 */
class SpanCollector :
    ThreadMirrorElement<SpanCollector?>, AbstractCoroutineContextElement(Key) {

    companion object Key : CoroutineContext.Key<SpanCollector>

    private val entries = concurrentList<Span>()
    private val attachmentLock = Lock()
    @Volatile private var attachedRegistry: AttachedRegistry? = null

    val spans: List<Span> get() = entries.toList()

    internal fun add(span: Span) {
        entries.add(span)
    }

    internal fun attach(owner: Span, cause: Throwable, atNanos: Long) {
        attachmentLock.withLock {
            if (entries.none { it === owner }) return
            val registry = attachedRegistry ?: AttachedRegistry().also { attachedRegistry = it }
            if (cause in registry.identities) return
            if (registry.failures.size == MAX_ATTACHED_FAILURES) {
                val dropped = owner.attributes[Span.ATTACHED_DROPPED_ATTRIBUTE]?.toLongOrNull() ?: 0L
                owner.putAttribute(Span.ATTACHED_DROPPED_ATTRIBUTE, (dropped + 1L).toString())
                return
            }
            registry.failures += AttachedFailure(owner, cause, atNanos)
            registry.identities += cause
        }
    }

    internal fun attachedSnapshot(): List<AttachedFailure> {
        val registry = attachedRegistry ?: return emptyList()
        return attachmentLock.withLock { readOnlyList(registry.failures.toList()) }
    }

    override fun updateThreadContext(context: CoroutineContext): SpanCollector? = collectorMirror.swap(this)

    override fun restoreThreadContext(context: CoroutineContext, oldState: SpanCollector?) = collectorMirror.restore(oldState)
}
