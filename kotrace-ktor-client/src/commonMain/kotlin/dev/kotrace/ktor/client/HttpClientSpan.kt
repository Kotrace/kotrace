package dev.kotrace.ktor.client

/**
 * The span attribute key [HttpClientTracing] writes on the HTTP span: an emitted attribute, never a trait (ADR-001).
 * Public so an adapter's [dev.kotrace.adapter.TracePolicy.acceptsAttribute] can admit it by name, since an adapter
 * receives no attribute it has not accepted (ADR-039).
 *
 * [STATUS] is the response code (`"200"`), stamped when the response headers arrive. Its value is the one
 * `kotrace-okhttp`'s `HttpSpan.STATUS` has, so one policy serves both.
 */
object HttpClientSpan {
    const val STATUS: String = "http.status"
}
