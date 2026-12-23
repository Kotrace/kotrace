@file:JvmName("FaultHookKt")

package dev.kotrace.adapter

import dev.kotrace.internal.isFatal

/**
 * Whether this is a JVM-fatal throwable, which kotrace never swallows (ADR-014): an [OutOfMemoryError] or
 * [StackOverflowError] ([VirtualMachineError]), a [ThreadDeath], or a [LinkageError] means the process is
 * compromised, and containing it would hide a fatal state. kotrace rethrows these past fault isolation (no hook,
 * no sibling continuation), and its OkHttp and Room integrations do the same.
 *
 * Public so code that contains its own telemetry faults (an adapter, a bridge, an integration) applies the same
 * rule: catch `Throwable`, rethrow when this is `true`, contain otherwise.
 */
fun Throwable.isJvmFatal(): Boolean = isFatal()
