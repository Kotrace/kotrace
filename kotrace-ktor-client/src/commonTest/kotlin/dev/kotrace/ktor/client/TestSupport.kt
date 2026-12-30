package dev.kotrace.ktor.client

import dev.kotrace.Span
import dev.kotrace.TraceStatus
import dev.kotrace.adapter.LiveAdapter
import dev.kotrace.adapter.ReportAdapter
import dev.kotrace.adapter.TracePolicy
import dev.kotrace.currentCollector
import dev.kotrace.event.ExceptionRecord
import dev.kotrace.event.LogRecord
import dev.kotrace.event.TraceRecord
import dev.kotrace.span
import io.ktor.client.engine.HttpClientEngineFactory

/** The engine an app on this platform uses: OkHttp on the JVM, Darwin on iOS. */
internal expect val platformEngine: HttpClientEngineFactory<*>

/**
 * Whether coroutines copy a thrown exception to add a stack trace, as they do on a JVM with assertions on. A copy of
 * Ktor's `HttpRequestTimeoutException` has no link to its original, so the two are reported apart.
 */
internal expect val copiesExceptions: Boolean

/** Takes everything, sensitive logs and every attribute included. */
internal class Sink : LiveAdapter, ReportAdapter {
    val live = ArrayList<TraceRecord>()
    val reports = ArrayList<Pair<TraceStatus, List<TraceRecord>>>()

    override val policy = object : TracePolicy {
        override val acceptsSensitive = true
        override fun acceptsAttribute(key: String, value: String) = true
    }

    override fun onLive(record: TraceRecord) { live += record }
    override fun onReport(status: TraceStatus, records: Sequence<TraceRecord>) { reports += status to records.toList() }

    val logs get() = reports.flatMap { it.second }.filterIsInstance<LogRecord>()
    val exceptions get() = reports.flatMap { it.second }.filterIsInstance<ExceptionRecord>()
}

/** What a caller got from a block run in `span("flow")`, and every span of that trace. */
internal class Flow<T>(val result: Result<T>, val spans: List<Span>) {
    val root get() = spans.first()
    val http get() = spans.filter { it.name.startsWith("http ") }
    val failure get() = result.exceptionOrNull()
}

internal suspend fun <T> flow(block: suspend () -> T): Flow<T> {
    var spans: () -> List<Span> = { emptyList() }
    val result = runCatching {
        span("flow") {
            val collector = currentCollector()!!
            spans = { collector.spans }
            block()
        }
    }
    return Flow(result, spans())
}

/** The span id a `traceparent` names. */
internal fun String.spanId(): String = split("-")[2]
