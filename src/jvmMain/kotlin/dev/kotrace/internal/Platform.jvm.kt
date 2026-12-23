package dev.kotrace.internal

import java.security.SecureRandom
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

internal actual fun nanoTime(): Long = System.nanoTime()

private val random = SecureRandom()

internal actual fun fillRandom(target: ByteArray) = random.nextBytes(target)

/**
 * Not `ThreadLocal.withInitial`, which Android has only from API 26: the core runs on Android apps below it (README,
 * Minimum versions).
 */
internal actual class ThreadSlot<T> actual constructor(private val initial: T) {
    private val local = object : ThreadLocal<T>() {
        override fun initialValue(): T = initial
    }

    actual fun get(): T = local.get()

    actual fun set(value: T) = local.set(value)
}

internal actual class Lock

internal actual inline fun <R> Lock.withLock(block: () -> R): R = synchronized(this, block)

internal actual fun <K : Any, V : Any> concurrentMap(): MutableMap<K, V> = ConcurrentHashMap()

internal actual fun <T : Any> concurrentList(): MutableList<T> = CopyOnWriteArrayList()

internal actual fun <K, V> readOnlyMap(map: Map<K, V>): Map<K, V> = Collections.unmodifiableMap(map)

internal actual fun <T> readOnlyList(list: List<T>): List<T> = Collections.unmodifiableList(list)

internal actual fun <T : Any> identitySet(): MutableSet<T> = Collections.newSetFromMap(IdentityHashMap())

internal actual fun <K : Any, V : Any> identityMap(expectedSize: Int): MutableMap<K, V> = IdentityHashMap(expectedSize)

internal actual fun classNameOf(throwable: Throwable): String = throwable.javaClass.name

internal actual fun Throwable.isFatal(): Boolean =
    this is VirtualMachineError || this is ThreadDeath || this is LinkageError

/**
 * The artificial frame kotlinx.coroutines splices into a stacktrace-recovery copy at a `withContext` boundary
 * (checked against 1.11.0). Only this frame evidences a copy; `_COROUTINE._CREATION` also appears on ordinary
 * exceptions built inside a coroutine.
 */
private const val COROUTINE_BOUNDARY_FRAME = "_COROUTINE._BOUNDARY"

/** The legacy boundary marker, from before the `_COROUTINE` frames. */
private const val COROUTINE_BOUNDARY_LEGACY = "Coroutine boundary"

/**
 * Whether this is a coroutine stacktrace-recovery copy of [cause]: the same class and message, and a boundary
 * frame in its own stack trace. Biased to false negatives, which cost a duplicate record; a false positive would
 * drop an escaping failure. The message check keeps a same-class semantic wrap (`throw Foo(msg, cause = A)`) from
 * collapsing into `A`. A forged boundary frame could fool it; that residual is accepted (ADR-015).
 */
internal actual fun Throwable.isRecoveryWrapperOf(cause: Throwable): Boolean =
    javaClass == cause.javaClass &&
        message == cause.message &&
        stackTrace.any { it.className == COROUTINE_BOUNDARY_FRAME || it.className.contains(COROUTINE_BOUNDARY_LEGACY) }
