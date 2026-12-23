@file:OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package dev.kotrace.internal

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSLock
import platform.posix.arc4random_buf
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.concurrent.ThreadLocal
import kotlin.native.identityHashCode
import kotlin.time.TimeSource

private val clockOrigin = TimeSource.Monotonic.markNow()

internal actual fun nanoTime(): Long = clockOrigin.elapsedNow().inWholeNanoseconds

internal actual fun fillRandom(target: ByteArray) {
    if (target.isEmpty()) return
    target.usePinned { arc4random_buf(it.addressOf(0), target.size.convert()) }
}

/** This thread's [ThreadSlot] values. A slot back at its initial value holds no entry, so an idle thread keeps none. */
@ThreadLocal
private object ThreadSlots {
    val values = HashMap<Any, Any?>()
}

internal actual class ThreadSlot<T> actual constructor(private val initial: T) {
    @Suppress("UNCHECKED_CAST")
    actual fun get(): T = if (this in ThreadSlots.values) ThreadSlots.values[this] as T else initial

    actual fun set(value: T) {
        if (value == initial) ThreadSlots.values.remove(this) else ThreadSlots.values[this] = value
    }
}

/** An `NSLock`, never a spin lock: spinning at a higher priority than the holder can hang an iOS app. */
internal actual class Lock {
    val native = NSLock()
}

internal actual inline fun <R> Lock.withLock(block: () -> R): R {
    native.lock()
    try {
        return block()
    } finally {
        native.unlock()
    }
}

/** Swaps in `transform` of the current value, retried until no other thread wrote in between. */
private inline fun <T> AtomicReference<T>.update(transform: (T) -> T) {
    while (true) {
        val current = load()
        if (compareAndSet(current, transform(current))) return
    }
}

/** Copy-on-write: a span holds a handful of attributes, read far more often than written. */
private class CopyOnWriteMap<K : Any, V : Any> : AbstractMutableMap<K, V>() {
    private val current = AtomicReference<Map<K, V>>(emptyMap())

    override fun put(key: K, value: V): V? {
        var previous: V? = null
        current.update { map ->
            previous = map[key]
            map + (key to value)
        }
        return previous
    }

    /** The map as it stands now: a copy, so writing through it changes nothing here. */
    override val entries: MutableSet<MutableMap.MutableEntry<K, V>> get() = LinkedHashMap(current.load()).entries

    override val size: Int get() = current.load().size
    override fun get(key: K): V? = current.load()[key]
    override fun containsKey(key: K): Boolean = key in current.load()
}

internal actual fun <K : Any, V : Any> concurrentMap(): MutableMap<K, V> = CopyOnWriteMap()

/** Copy-on-write, like the JVM's `CopyOnWriteArrayList`; kotrace only appends to it. */
private class CopyOnWriteList<T : Any> : AbstractMutableList<T>() {
    private val current = AtomicReference<List<T>>(emptyList())

    override val size: Int get() = current.load().size
    override fun get(index: Int): T = current.load()[index]
    override fun iterator(): MutableIterator<T> = current.load().toMutableList().iterator()

    override fun add(element: T): Boolean {
        current.update { it + element }
        return true
    }

    override fun add(index: Int, element: T) = throw UnsupportedOperationException()
    override fun removeAt(index: Int): T = throw UnsupportedOperationException()
    override fun set(index: Int, element: T): T = throw UnsupportedOperationException()
}

internal actual fun <T : Any> concurrentList(): MutableList<T> = CopyOnWriteList()

// Kotlin's own abstract read-only collections: neither is a mutable one, so a cast back fails.
private class ReadOnlyMap<K, V>(private val map: Map<K, V>) : AbstractMap<K, V>() {
    override val entries: Set<Map.Entry<K, V>> get() = map.entries.mapTo(LinkedHashSet()) { Entry(it.key, it.value) }
    override val size: Int get() = map.size
    override fun get(key: K): V? = map[key]
    override fun containsKey(key: K): Boolean = map.containsKey(key)

    private data class Entry<K, V>(override val key: K, override val value: V) : Map.Entry<K, V>
}

internal actual fun <K, V> readOnlyMap(map: Map<K, V>): Map<K, V> = ReadOnlyMap(map)

private class ReadOnlyList<T>(private val list: List<T>) : AbstractList<T>() {
    override val size: Int get() = list.size
    override fun get(index: Int): T = list[index]
    override fun iterator(): Iterator<T> = list.iterator()
}

internal actual fun <T> readOnlyList(list: List<T>): List<T> = ReadOnlyList(list)

/** A key equal only to itself, whatever its value's `equals`. */
private class Identity<T : Any>(val value: T) {
    override fun equals(other: Any?): Boolean = other is Identity<*> && other.value === value
    override fun hashCode(): Int = value.identityHashCode()
}

private class IdentitySet<T : Any> : AbstractMutableSet<T>() {
    private val items = LinkedHashSet<Identity<T>>()

    override val size: Int get() = items.size
    override fun add(element: T): Boolean = items.add(Identity(element))
    override fun contains(element: T): Boolean = Identity(element) in items
    override fun iterator(): MutableIterator<T> {
        val each = items.iterator()
        return object : MutableIterator<T> {
            override fun hasNext() = each.hasNext()
            override fun next() = each.next().value
            override fun remove() = each.remove()
        }
    }
}

internal actual fun <T : Any> identitySet(): MutableSet<T> = IdentitySet()

/** kotrace keys these by [dev.kotrace.Span] only, whose `equals` is identity already, so a hash map serves. */
internal actual fun <K : Any, V : Any> identityMap(expectedSize: Int): MutableMap<K, V> = HashMap(expectedSize)

/** The qualified name, which a local or anonymous class lacks. */
internal actual fun classNameOf(throwable: Throwable): String =
    throwable::class.let { it.qualifiedName ?: it.simpleName } ?: "Throwable"

/** Running out of memory: Kotlin/Native has no linkage error, and a stack overflow ends the process. */
internal actual fun Throwable.isFatal(): Boolean = this is OutOfMemoryError

/** Coroutines recovers stack traces on the JVM only. */
internal actual fun Throwable.isRecoveryWrapperOf(cause: Throwable): Boolean = false
