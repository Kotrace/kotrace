package dev.kotrace.ktor.client

/**
 * Whether `get()` reads the body inside Ktor's send pipeline, and so inside the span. Ktor does since 3.2; before, it
 * reads the body after the pipeline returned. This is the newest Ktor 3's answer; the floor has its own.
 */
internal const val GET_READS_THE_BODY_IN_THE_PIPELINE = true
