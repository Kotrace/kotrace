@file:JvmName("SpanContextKt")

package dev.kotrace

import kotlinx.coroutines.currentCoroutineContext

actual suspend fun currentSpan(): Span? = currentCoroutineContext()[SpanContext]?.span

/**
 * The [Span] mirrored onto this thread, or null: for **non-suspend** code running on a coroutine's thread (a
 * synchronous factory or callback). A suspend caller should prefer [currentSpan].
 */
fun currentThreadSpan(): Span? = spanMirror.get()
