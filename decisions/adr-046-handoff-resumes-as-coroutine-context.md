# ADR-046: A captured handoff resumes as a coroutine context; an OkHttp request exposes its handoff

- **Date:** 2026-12-10
- **Status:** Accepted (implemented in 0.9.0)
- **Affects:** a public `TraceHandoff.asCoroutineContext()` in `dev.kotrace.bridge` and a public
  `Request.traceHandoff()` in `dev.kotrace.okhttp`, both opt-in `@NonSuspendTracingBridge`. Additive: no signature
  changes.
- **Builds on:** [ADR-023](adr-023-okhttp-trace-handoff.md) (the handoff and its request tag),
  [ADR-025](adr-025-same-thread-reentrancy.md) (no capture inside a live fan-out), [ADR-038](adr-038-process-fallback-scope.md)
  (the fallback scope).

## Context

OkHttp runs some work for a call on its own thread, outside the caller's coroutine. An `Authenticator` refreshing
an expired token is the common case. It typically does suspend work in `runBlocking(dispatcher)`, a coroutine with
no span, collector or scope, so the refresh and its own HTTP call open a new trace instead of joining the request's.

`TracingCallFactory` already captures the caller's context at `newCall` as a `TraceHandoff`, but it tags it under
an internal key, and a handoff serves only non-suspend code: `startSpan(parent, collector, scopeId)`, or
`withCapturedContext`, which mirrors onto the current thread. `runBlocking(dispatcher)` runs its block on another
thread, where that mirror does not apply. The reference consumer, Camailux, therefore captured a second copy from the
public thread mirrors and rebuilt the context elements itself. That copy captured twice per call, skipped the live
fan-out guard and the strict-not-installed check, and duplicated how kotrace builds its context.

## Decision

- **`TraceHandoff.asCoroutineContext()`** returns the captured context as coroutine context elements:
  `SpanContext(parent)`, `collector`, the captured `TraceConfig` override and the ambient `ScopeContext`, each only
  when captured. A coroutine started in it, on any dispatcher, opens its spans as children of `parent`, registered
  on `collector`, so they reach the flow's report.
- **The scope is the ambient one**, as `withCapturedContext` mirrors it: the installed fallback resolves when a span
  opens, not at capture. Carrying the resolved `scopeId` instead would pin the fallback's value from capture time
  into every later span of that coroutine.
- **`Request.traceHandoff()`** returns the handoff `TracingCallFactory` tagged, or null. It only reads: the tag key
  stays internal, so a caller still cannot forge one. The capture rules hold unchanged: no handoff when nothing would
  consume a span, and none inside a live fan-out (ADR-025), so a sink's own upload never joins the trace it sends.

## Consequences

- An `Authenticator` joins the caller's trace in one line:
  `runBlocking(Dispatchers.IO + (response.request.traceHandoff()?.asCoroutineContext() ?: EmptyCoroutineContext))`.
  Its span sits under the caller's span, beside the HTTP span, which is open on the same thread but never installed
  as a parent.
- Work that runs after the caller's trace reported is seen only by live adapters, as a late HTTP span already is.
- `TraceHandoffTest`, `TracingCallFactoryTest` and an `OkHttpDispatcherBridgeTest` case covering a 401 refreshed in
  an `Authenticator` pin this behavior. The README's `okhttp-authenticator` snippet compiles.

## Options considered

- **Expose the `HttpTrace` tag: rejected.** It also carries the span name and traits, which are the interceptor's
  business. A reader needs the handoff only.
- **Parent the refresh on the HTTP span: rejected.** The interceptor opens the HTTP span per execution and never
  installs it on the thread, so an `Authenticator` cannot reach it. Installing it would make every OkHttp callback a
  child of the HTTP span, which is a larger change with its own design.
- **Leave it to consumers: rejected.** A consumer can rebuild the context from the public mirrors, as Camailux did,
  but it loses the fan-out guard and must track how kotrace builds its context.
