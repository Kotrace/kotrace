package dev.kotrace

import dev.kotrace.internal.identitySet

/** The most attached failures one collector holds (ADR-045); a further distinct registration is refused and counted. */
internal const val MAX_ATTACHED_FAILURES: Int = 100

/** A registered [throwable], owned by [owner], with its registration time [atNanos]. */
internal class AttachedFailure(val owner: Span, val throwable: Throwable, val atNanos: Long)

/** Ordered [failures] and their [identities], both guarded by the collector's attachment lock. */
internal class AttachedRegistry {
    val failures = ArrayList<AttachedFailure>()
    val identities: MutableSet<Throwable> = identitySet()
}
