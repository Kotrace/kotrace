package dev.kotrace

import dev.kotrace.event.ExceptionEvent
import dev.kotrace.event.NamedEvent
import dev.kotrace.event.SpanEvent
import dev.kotrace.internal.Lock
import dev.kotrace.internal.withLock
import kotlin.concurrent.Volatile

/**
 * A span's events, copy-on-write and bounded (ADR-029). A read takes the current array without a lock, so an
 * iterator and a [snapshot] are stable however many appends follow. Appends are serialized, so the cap is exact.
 *
 * Unlike a `CopyOnWriteArrayList`, an append past the cap discards one older event and appends in the same copy,
 * where a remove then an add would copy the whole timeline twice. The discarded event is the oldest
 * [NamedEvent] (already fanned out live, never reported), else the oldest log, else the oldest exception; the new
 * event is appended after the choice, so the newest one, the escaping exception, is always kept.
 *
 * As a [List] it is read-only: its mutators throw, so the [Span.events] view cannot be cast back into a writer.
 */
internal class EventTimeline : AbstractList<SpanEvent>(), RandomAccess {
    /** Serializes appends, and what an append's caller does about a discarded event. */
    private val lock = Lock()

    @Volatile private var events: Array<SpanEvent> = NO_EVENTS

    /** How many [NamedEvent]s [events] holds, so a log-only timeline never scans for one. Guarded by [lock]. */
    private var namedCount = 0

    override val size: Int get() = events.size

    override fun get(index: Int): SpanEvent = events[index]

    /** Iterates the timeline as it stood when called. */
    override fun iterator(): Iterator<SpanEvent> = events.iterator()

    /** The timeline as it stands now, read-only and never changed by a later append. O(1): it shares the array. */
    fun snapshot(): List<SpanEvent> {
        val current = events
        return if (current.isEmpty()) emptyList() else Snapshot(current)
    }

    /**
     * Appends [event], discarding one older event first when the timeline holds [maxEvents]. [onDiscard] then runs
     * under the same lock, so a caller's count of discards needs no second one; it must not append.
     */
    inline fun append(event: SpanEvent, maxEvents: Int, onDiscard: () -> Unit) {
        lock.withLock { if (appendLocked(event, maxEvents)) onDiscard() }
    }

    /** The append itself, called holding [lock]. Whether it discarded an event. */
    private fun appendLocked(event: SpanEvent, maxEvents: Int): Boolean {
        val current = events
        val evicting = current.size >= maxEvents
        val next: Array<SpanEvent?>
        if (evicting) {
            val victim = victimIndex(current)
            if (current[victim] is NamedEvent) namedCount--
            next = arrayOfNulls(current.size)
            current.copyInto(next, 0, 0, victim)
            current.copyInto(next, victim, victim + 1, current.size)
        } else {
            next = current.copyOf(current.size + 1)
        }
        next[next.size - 1] = event
        if (event is NamedEvent) namedCount++
        @Suppress("UNCHECKED_CAST")
        events = next as Array<SpanEvent>
        return evicting
    }

    /** The oldest [NamedEvent], else the oldest log, else the oldest exception, in one pass. */
    private fun victimIndex(current: Array<SpanEvent>): Int {
        val lookForNamed = namedCount > 0
        var oldestLog = -1
        for (index in current.indices) {
            val candidate = current[index]
            if (candidate is NamedEvent) return index
            if (oldestLog < 0 && candidate !is ExceptionEvent) {
                if (!lookForNamed) return index
                oldestLog = index
            }
        }
        return if (oldestLog >= 0) oldestLog else 0
    }

    /** A read-only view of one array the timeline no longer writes to. */
    private class Snapshot(private val events: Array<SpanEvent>) : AbstractList<SpanEvent>(), RandomAccess {
        override val size: Int get() = events.size
        override fun get(index: Int): SpanEvent = events[index]
    }

    private companion object {
        val NO_EVENTS = emptyArray<SpanEvent>()
    }
}
