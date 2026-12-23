package dev.kotrace.internal

// What the core needs from its platform and the common standard library does not offer (ADR-047).

/** A monotonic clock, in nanoseconds from an arbitrary origin: only differences within one process mean anything. */
internal expect fun nanoTime(): Long

/** Fills [target] from the platform's cryptographic random source. */
internal expect fun fillRandom(target: ByteArray)

/** A value per thread, [initial] until set. */
internal expect class ThreadSlot<T>(initial: T) {
    fun get(): T
    fun set(value: T)
}

/** A mutual-exclusion lock. Not reentrant on every platform: a [withLock] block takes no lock it already holds. */
internal expect class Lock()

internal expect inline fun <R> Lock.withLock(block: () -> R): R

/** A map safe to write and iterate concurrently. */
internal expect fun <K : Any, V : Any> concurrentMap(): MutableMap<K, V>

/** An append-only list safe to append and iterate concurrently, an iteration seeing the list as it stood. */
internal expect fun <T : Any> concurrentList(): MutableList<T>

/** A read-only view of [map], even cast back to [MutableMap]. */
internal expect fun <K, V> readOnlyMap(map: Map<K, V>): Map<K, V>

/** A read-only view of [list], even cast back to [MutableList]. */
internal expect fun <T> readOnlyList(list: List<T>): List<T>

/** A set comparing by identity, immune to an element's `equals`. */
internal expect fun <T : Any> identitySet(): MutableSet<T>

/** A map comparing its keys by identity, sized for [expectedSize] entries. */
internal expect fun <K : Any, V : Any> identityMap(expectedSize: Int = 8): MutableMap<K, V>

/** The class name an exception is written to the wire under ([dev.kotrace.event.toJson]). */
internal expect fun classNameOf(throwable: Throwable): String

/** Whether this is an error after which the process is compromised, so kotrace never contains it (ADR-014). */
internal expect fun Throwable.isFatal(): Boolean

/** Whether this is a copy of [cause] that coroutines made to recover its stack trace (ADR-015). */
internal expect fun Throwable.isRecoveryWrapperOf(cause: Throwable): Boolean
