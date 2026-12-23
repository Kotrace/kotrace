@file:JvmName("SpanCollectorKt")

package dev.kotrace

import kotlinx.coroutines.currentCoroutineContext

actual suspend fun currentCollector(): SpanCollector? = currentCoroutineContext()[SpanCollector]

/**
 * The [SpanCollector] mirrored onto this thread, or null: for **non-suspend** code running on a coroutine's thread
 * (the OkHttp `Call.Factory`). A suspend caller should prefer [currentCollector].
 */
fun currentThreadCollector(): SpanCollector? = collectorMirror.get()
