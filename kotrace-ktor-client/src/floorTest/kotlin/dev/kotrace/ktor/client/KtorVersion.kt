package dev.kotrace.ktor.client

/**
 * Whether `get()` reads the body inside Ktor's send pipeline, and so inside the span. Ktor does since 3.2; before, it
 * reads the body after the pipeline returned. This is the floor's answer; `:ktor3-test` has its own.
 */
internal const val GET_READS_THE_BODY_IN_THE_PIPELINE = false
