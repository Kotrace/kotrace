@file:JvmName("TraceConfigKt")

package dev.kotrace

import kotlinx.coroutines.currentCoroutineContext

actual suspend fun currentConfig(): TraceConfig? = currentCoroutineContext()[TraceConfig]

/**
 * The per-flow [TraceConfig] mirrored onto this thread, or null: for **non-suspend** code running on a
 * coroutine's thread (the OkHttp `Call.Factory`, a Room callback). A suspend caller should prefer
 * [currentConfig].
 */
fun currentThreadConfig(): TraceConfig? = configMirror.get()
