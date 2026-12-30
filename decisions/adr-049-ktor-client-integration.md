# ADR-049: `kotrace-ktor-client` opens one span per attempt, in Ktor's send pipeline

- **Date:** 2026-12-27
- **Status:** Accepted (implemented in 0.11.0; the Ktor floor moved from 3.0.0 to 3.2.1 on 2026-12-30)
- **Affects:**
  - a new published module, `kotrace-ktor-client`, for the JVM, Android and iOS, in the BOM;
  - its public API in `dev.kotrace.ktor.client`: `HttpClientTracing`, `HttpClientTracingConfig` and `HttpClientSpan`.

  The core and `kotrace-okhttp` do not change. The module is additive and joins 0.11.0.
- **Builds on:** [ADR-021](adr-021-http-span-name-no-url-path.md) (the span name),
  [ADR-022](adr-022-cancellation-vs-failure.md) and [ADR-044](adr-044-span-records-in-the-report.md) (cancellation
  versus failure), [ADR-023](adr-023-okhttp-trace-handoff.md) (one span per execution, instrumentation only observes),
  [ADR-027](adr-027-consumer-dependency-baseline.md) (consumer floors),
  [ADR-035](adr-035-integration-faults-reach-the-hook.md) (`runIsolated`, `FaultPhase.HTTP`),
  [ADR-048](adr-048-multiplatform-core-targets-and-artifacts.md) (the multiplatform core).

## Context

The core runs on iOS, but nothing traces HTTP there: `kotrace-okhttp` is for the JVM and Android. A shared module that
calls a backend through Ktor has to wrap each call in a `span` and write `traceparent` by hand.

Ktor needs less machinery than OkHttp. OkHttp runs an interceptor on its own thread, so ADR-023 captures the context in
a `TraceHandoff` and carries it across. A Ktor client plugin is suspend code that runs in the caller's coroutine, so it
can call `span { }` directly. That matters on iOS, where `TraceHandoff` and `startSpan` do not exist.

What Ktor makes harder is **where** the span goes. One `client.get()` can send several requests: a retry, a redirect, or
a 401 followed by a token refresh. The documented hook, `on(Send)`, wraps the plugins installed after it, so its place
depends on the install order. In a trial with two failures and then a success:

| `on(Send)` plugin installed | Spans | `traceparent` on the wire |
|---|---:|---|
| after `HttpRequestRetry` | 3 | one span id for each request |
| before `HttpRequestRetry` | 1 | the same span id on all three |

Nothing tells the application which one it got.

## Decision

### One span per attempt, whatever the install order

- **The plugin intercepts `sendPipeline` at `HttpSendPipeline.Monitoring`,** which Ktor runs once for each request it
  sends. A retry, a redirect hop, a token refresh and the request repeated after it each get their own span, all
  children of the caller's span.
- **A response served by `HttpCache` without a request opens no span.** The cache answers before that phase.
- **Each request carries its own `traceparent`,** set on the request builder. A header the caller set is replaced, or
  removed when the trace id is not a W3C one, as in `kotrace-okhttp`, which leaves a non-sensitive log saying so.

### Only inside a trace

**A call with neither a current span nor a `SpanCollector` in its coroutine context passes through untouched:** no span
and no header. `kotrace-okhttp` differs here: it opens a root span when a live adapter would see it.

Opening a root would be wrong for Ktor in two ways:

- **It could feed itself.** `span` outside a trace is an auto-root (ADR-013), which reports. A `ReportAdapter` whose
  worker uploads through the traced client would report its own upload, then upload that report, even when every upload
  succeeds. Backlog D04 describes the milder OkHttp form, which needs a live adapter and failing uploads.
- **It would split one call into several traces,** one for each retry or redirect hop.

**Two of Ktor's own calls are outside a trace for this rule:** `sse { }` and `webSocketSession()` launch their request
in the client's scope, so the caller's context never reaches the plugin. The plugin has no hook that runs in the
caller's coroutine for them. The request passes untouched, and keeps a `traceparent` the caller set by hand.
`webSocket { }` sends from the caller's coroutine and is traced.

An application that wants a lone call traced wraps it in `span`, as it does for any other work.

### What the span records

- **Name:** `http <METHOD>` by default, never the URL (ADR-021). `spanName` can return a sanitized route template.
- **Status:** `ERROR` for a response code of 400 or more. A redirect hop is not a failure, so a 3xx is `OK`. This
  follows from one span per attempt: in `kotrace-okhttp`, OkHttp follows redirects inside the span.
- **`http.status`** is stamped when the response headers arrive, so a body that fails halfway still leaves the code.
- **One sensitive breadcrumb** when the request is over, with the method, path, code and time, and the message of a
  failure. It holds the path, so it is `sensitive`, like the `BASIC` level of `kotrace-okhttp`.
- **Duration is what the send pipeline waits for.** `client.get()` reads the whole body inside the pipeline, so its
  span includes the download and a failure there is recorded on it. With `prepareGet().execute { }` the span ends at the
  headers, and the caller's span records a failed read.

### A failure is recorded as its cause, and rethrown as it was

- **A timeout reaches the send pipeline disguised.** `HttpTimeout` cancels the request with the
  `HttpRequestTimeoutException` as the cause, so the plugin sees a `CancellationException`; Ktor unwraps it later.
  Recorded as it is, one timeout becomes two failures: a `CancellationException` on the HTTP span and the timeout above
  it.
- **The span therefore records `unwrapCancellationException()`,** Ktor's own function, and the original exception is
  rethrown. The block returns the failure as a value, which a `returnVerdictClassifier` turns into the span's failure
  (ADR-020), and the plugin rethrows after the span closes. No plugin and no caller sees a different exception.
- **A caller's cancellation is never unwrapped.** When the coroutine is no longer active, the exception is passed as it
  is, so the span ends `CANCELLED` and records nothing (ADR-022), even if the caller cancelled with a cause.

### Isolation and configuration

- Every telemetry step runs under `runIsolated` with `FaultPhase.HTTP` and a stable name (`http.span_name`,
  `http.response.log`). A throwing `spanName` falls back to the default name. As in ADR-035, only an armed strict check
  can fail the call, and the response is then closed. A call that already failed keeps its own exception, held outside
  the span.
- The span keeps the `TraceConfig` override it opened under (ADR-047), so the plugin mirrors nothing.

### The public surface

```kotlin
val client = HttpClient {
    install(HttpClientTracing) {
        spanName = { request -> "http ${request.method.value}" }
        traits = mapOf("layer" to "network")
    }
}
```

- `HttpClientTracing` is the plugin. `HttpClientTracingConfig` holds `spanName` and `traits`, both copied at install.
- `HttpClientSpan.STATUS` is the key `http.status`, for a policy that admits it by name (ADR-039). Its value equals
  `HttpSpan.STATUS` in `kotrace-okhttp`, so one policy serves both, and a test pins that.

### Module, targets and floors

- **The artifact is `kotrace-ktor-client`, not `kotrace-ktor`,** which leaves room for a server integration (backlog
  D06).
- **Targets are the core's:** `jvm`, `iosArm64` and `iosSimulatorArm64`, all code in `commonMain`. It goes through
  `kotrace.conventions`, with ABI dumps for both sides. The BOM lists `kotrace-ktor-client` and
  `kotrace-ktor-client-jvm`, as it does for the core.
- **The floor is Ktor 3.2.1,** at `api` scope, since `HttpRequestBuilder` is on the surface. Before 3.2, Ktor reads the
  body of a `get()` after the send pipeline returned, so the same call would end its span at the headers. 3.2.0 itself
  ships a class that an Android app with a `minSdk` below 30 cannot dex (`io.ktor.client.plugins.Messages`), and
  kotrace's own floor is 21. What 3.2.1 requires is within the floors kotrace already has. `check` also runs the tests
  on the newest Ktor 3: `:ktor3-test`, unpublished, compiles them with it and links the library as built for the floor,
  on the JVM and iOS.

### Left out of the first version

- **Header and body logging.** Ktor's `Logging` plugin does it, and capturing a body on a `ByteReadChannel` without
  touching the transport needs a decision of its own, as ADR-024 was for OkHttp.
- **A span over the whole call.** The caller's span is that span.

## Evidence

A throwaway plugin of this design, on the published kotrace 0.10.0, ran 24 scenarios. They cover the rules above except
the breadcrumb, the strict check, the shared constant, a collector without a span, and a trace id that is not a W3C one.

- **All 24 behave the same on the JVM and on the iOS simulator,** apart from the timeout copy described under
  Consequences.
- **They pass on Ktor 3.0.0 and 3.2.0, and with the plugin compiled on 3.0.0 or 3.2.0 and run on 3.6.3,** on both
  targets.
- **One scenario uses a real socket** (Ktor's CIO client and server): the server received the HTTP span's id.
- **The caller gets the same exception type and cause with and without the plugin** when a request times out.
- **The library compiles for `iosArm64`.**
- **The trial did not try** the Darwin, OkHttp and Android engines, WebSockets and server-sent events, a physical
  iPhone, and the cost per call.

The implementation then found what the trial had missed:

- **`get()` ends its span at the headers before Ktor 3.2.** The trial printed the durations and nobody compared them.
  The floor is above that change, so one rule holds, and a test pins it.
- **An armed strict check replaced the exception of a failed call,** since a failure the span classifies from a returned
  value gives it no exception to ride. The plugin keeps the original outside the span.
- **`sse { }` and `webSocketSession()` are never traced,** as described under "Only inside a trace".

The Darwin engine and Ktor's OkHttp engine carried `traceparent` over a real socket, and a WebSocket session and
server-sent events gave the same messages and close code with and without a span, on both and on CIO.

## Options considered

- **`on(Send)`, the documented hook: rejected.** Its place depends on the install order, as the table shows, and a wrong
  order gives a backend several requests with one parent span and no error.
- **One span per call, with a child per attempt: rejected.** It doubles the spans of every ordinary call. The caller's
  own span already groups the attempts.
- **Open a root span outside a trace, as `kotrace-okhttp` does: rejected** for the two reasons above. It can be added
  later without breaking anyone; removing it could not.
- **Reuse `kotrace-okhttp` through Ktor's OkHttp engine: rejected.** It does nothing on iOS, and nothing on Android
  either: the interceptor acts only on a call from `TracingCallFactory`, and the engine takes an `OkHttpClient`, not a
  call factory.
- **Rethrow the unwrapped exception inside the span: rejected.** It is simpler, but another plugin would see a different
  exception with tracing on.
- **Move `HttpSpan` to the core and share it: rejected for now.** It breaks `kotrace-okhttp` consumers for one constant.
  A third HTTP integration would reopen the question.
- **Floor at Ktor 3.0.0: rejected.** It would admit 3.0 and 3.1, at the price of two rules for what the span of a
  `get()` measures and where a failed download is recorded. No application uses the module yet, so nobody is shut out.
- **Floor at Ktor 3.3 or later: rejected.** It gains nothing, and raises a consumer's `kotlin-stdlib` above kotrace's
  own floor of 2.2.0.

## Consequences

- iOS and shared code get HTTP spans and `traceparent` from one `install`. A Ktor client on the JVM or Android gets the
  same.
- **A call outside any span is silent.** This is the first thing to check when a trace is missing, so it needs a row in
  [troubleshooting.md](../docs/troubleshooting.md).
- **A retried call that succeeds in the end leaves `ERROR` spans under an `OK` trace.** That is accurate, but a sink
  counting `ERROR` spans counts attempts, not calls.
- **An exception from an attempt that a retry then recovers is still in the report,** as its own birthplace. A crash
  sink that reports only `ERROR` traces ignores it.
- **On a JVM with coroutines' stacktrace recovery on, a timeout is reported twice.** Recovery is on when assertions are,
  so in tests and some debug builds. `HttpRequestTimeoutException` copies itself with no link to the original, so the
  lineage key of ADR-015 cannot match the two. With recovery off, and on iOS, there is one record.
- **A caller that cancels with a cause may see that cause.** Ktor unwraps the cancellation on its way out, so the span
  around the call can record the cause as a failure. The HTTP span is `CANCELLED` either way.
- **Ktor puts the full URL in some exception messages,** its timeout and `ResponseException` among them. kotrace
  delivers the live `Throwable` to an adapter, so a crash sink can receive a query string. That is already true of any
  span around a Ktor call; the module's documentation must say it.

## Checked after the release

- **Ktor's Android engine behaves as the others do.** The socket tests pass on it on the JVM, and on Android 9 and
  API 37 emulators over the platform's own `HttpURLConnection`, with Ktor 3.2.1 and 3.6.3. It has no WebSockets.
- **The plugin adds about 3 µs and 3.6 KiB to a request inside a span,** and nothing measurable outside a trace
  ([run](../benchmarks/results/20261230-ktor-client/analysis.md), on HotSpot).

## Not covered

A physical iPhone, and the cost per call on Android and iOS.

---

[← All decisions](../DECISIONS.md)
