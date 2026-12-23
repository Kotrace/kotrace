package dev.kotrace.internal

/** A per-thread flag, false until set. */
internal fun threadFlag(): ThreadSlot<Boolean> = ThreadSlot(false)
