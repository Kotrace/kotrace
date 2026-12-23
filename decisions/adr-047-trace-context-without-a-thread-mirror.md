# ADR-047: A span keeps the configuration it opened under; the thread mirror and its readers are JVM-only

- **Date:** 2026-12-23
- **Status:** Accepted (implemented; the split into common and JVM source sets is
  [ADR-048](adr-048-multiplatform-core-targets-and-artifacts.md))
- **Affects:**
  - every emit on a `Span`, and `reportTrace`, resolve their configuration from the span rather than from the
    thread alone;
  - `currentThreadSpan`, `currentThreadCollector`, `currentThreadConfig`, `currentThreadScopeId`, `startSpan`,
    `Span.end` and `TraceHandoff` live in the JVM source set only;
  - a new public `suspend fun <T> withMirroredContext(block: () -> T): T` in `dev.kotrace`, on every target;
  - a new public `expect interface ThreadMirrorElement<S>`, the supertype of the four context elements.

  On the JVM the change is binary-compatible and additive, with two behavior changes (see
  [Consequences](#consequences)).
- **Amends:** [ADR-010](adr-010-spanless-fanout-and-ambient-scope.md) (how a span's emit resolves the per-flow
  override).
- **Builds on:** [ADR-023](adr-023-okhttp-trace-handoff.md) (an emit off the coroutine's thread loses the override),
  [ADR-033](adr-033-configurable-span-event-cap.md) (a span fixes its cap when it opens),
  [ADR-038](adr-038-process-fallback-scope.md) (the fallback scope).

## Context

Four context elements carry a trace: `SpanContext`, `SpanCollector`, `TraceConfig` and `ScopeContext`. Each is a
`ThreadContextElement`, which mirrors it onto the thread at every resume, so non-suspend code can read it.

**`ThreadContextElement` exists only on the JVM.** That holds for coroutines 1.10.2 (kotrace's floor), 1.11.0 and the
development branch as of this date. The request to make it common
([kotlinx.coroutines 3326](https://github.com/Kotlin/kotlinx.coroutines/issues/3326)) is open with no release named.

`span` itself does not need the mirror: it is suspend and reads the `CoroutineContext`. The code that does need it is
non-suspend: `Span.log`, `addNamed`, `addException`, `reportTrace`, the span-less `emit*` verbs, `startSpan` and
`TraceHandoff.captureOrNull`.

A trial native build with no mirror compiled and ran, and was **wrong without any error**:

- an emit on a span ignored its flow's `TraceConfig` override and went to the installed adapters, which is a leak when
  the override exists to restrict them;
- `emitLog` inside `withScope` lost its `scope_id`;
- `currentThreadSpan()` returned null inside a span.

The JVM already has the first fault in a smaller form. ADR-023 found it on OkHttp's thread and fixed it for that
bridge only, with `withCapturedConfig`. Any other emit on a held `Span`, from a thread no coroutine mirrors onto,
still reaches the installed adapters instead of the flow's.

## Decision

### A span keeps its configuration override

- **A span captures the per-flow `TraceConfig` override once, when it opens,** as it does its event cap (ADR-033).
  `span` reads it from the `CoroutineContext`, else from the thread; `startSpan` from the thread, else from its parent.
  The thread matters to `span` in one case: a `runBlocking` nested in a flow starts with an empty context on a thread
  that still mirrors the flow, and without it that span's events would leave the flow's adapters for the installed ones.
  A span built with the public constructor takes the thread's.
- **An emit on a span uses that span's override, else the installed configuration.** It does not consult the thread.
  The installed configuration is still resolved at the emit, so a lazy `install` provider runs no earlier than today
  and the strict-not-installed check (ADR-011) is unchanged.
- **One rule on every target, the JVM included.** A configuration overlaid inside an open span applies to the spans
  opened under it, never to the span already open.
- **`reportTrace` uses the calling thread's override, else that of the first span its collector registered, else the
  installed configuration.** An auto-root therefore reports to its flow's adapters on every target.

### The thread mirror and its readers are JVM-only

- `ThreadMirrorElement<S>` is an `expect` interface with the two functions of `ThreadContextElement`. On the JVM it
  is an `actual typealias` of `ThreadContextElement`, so the four elements keep their supertype and their ABI. On other
  targets it is a plain interface nothing calls. It is public only because the elements that extend it are.
- **The four `currentThread*` readers are not declared in common code.** A reader that always returned null would
  compile and mislead. Common code uses the suspend readers `currentSpan`, `currentCollector`, `currentConfig` and
  `currentScopeId`.
- **The non-suspend bridge, `startSpan`, `Span.end` and `TraceHandoff`, stays on the JVM.** It exists for libraries
  that call back on their own threads, and its defaults read the mirror. `runIsolated` is common: every integration
  needs it. A native bridge gets its own decision when an integration needs one.

### `withMirroredContext` serves the span-less verbs

- `emitLog`, `emitNamed` and `emitException` stay common and non-suspend, since their main callers are entry points
  outside any coroutine. Off the JVM they take the installed configuration and the fallback scope (ADR-038).
- **`withMirroredContext { … }`** mirrors the current coroutine's span, collector, override and scope onto the thread
  while `block` runs, then restores what was there. The block is not suspend, so it cannot leave the thread. An `emit*`
  or a manual `reportTrace` inside it sees the whole context on every target:

  ```kotlin
  withScope(sessionId) {
      withMirroredContext { emitLog { "session resumed" } }
  }
  ```

- On the JVM it changes nothing for code already on the coroutine's thread, so common code can use it unconditionally.
  What the coroutine lacks is mirrored as absent, so in a nested `runBlocking` the block does not see the outer flow.

## Evidence

Tried on a copy of the sources, the core split into common and JVM code, on coroutines 1.10.2:

| Variant | Core and OkHttp tests | ABI dump |
|---|---|---|
| This decision, with an added test for the overlay rule | 378 passed | unchanged |
| The thread first, then the span's override (rejected below) | 377 passed | not checked |
| This rule for spans, with the mirror switched off to imitate a native target | 57 of 377 failed | not checked |

In the last variant 31 failures are in `kotrace-okhttp`, which stays on the JVM. The 26 in the core all use a span-less
emit, `startSpan`, `TraceHandoff`, a `currentThread*` reader, or a manual `reportTrace` under its own overlay. No test
that only opens spans and emits on them failed. In that variant `withMirroredContext` restored an `emitLog`'s override
and scope.

The common code also compiled for the iOS simulator and ran on macOS, against a stand-in for the few coroutine
functions the core calls. **Not yet tried:** the real coroutines library on a native target, a run on iOS, and
concurrent spans there.

## Options considered

- **The thread's override first, then the span's: rejected.** It changes nothing on the JVM where a mirror is live, but
  the same common code would then deliver to different adapters on the JVM and on iOS when a configuration is overlaid
  inside an open span.
- **Wrap the coroutine dispatcher on native to maintain the mirror: rejected.** A `CoroutineContext` holds one
  `ContinuationInterceptor`, so a `withContext(Dispatchers.IO)` in the traced code replaces the wrapper, and the mirror
  is lost from there on without an error.
- **Wait for a common `ThreadContextElement`: rejected.** It has no date. If it arrives, `ThreadMirrorElement` can alias
  it on every target and the readers can move to common code; the rule for spans stands either way.
- **Declare the `currentThread*` readers everywhere, returning null off the JVM: rejected.** It is the silent fault this
  decision removes.
- **Suspend twins of the three `emit*` verbs: rejected.** A suspend overload with the same parameters conflicts with
  the existing verb, so each needs a second name, against one public verb per concern. One block serves all three, and
  `reportTrace` too.

## Consequences

- **Two behavior changes on the JVM,** each needing a `CHANGELOG.md` entry and a README upgrade note:
  1. An emit on a span already open when a `TraceConfig` was overlaid goes to the span's own adapters, not the
     overlay's. This also makes live and report agree for that span: the auto-root already reports under the
     configuration it opened in.
  2. An emit on a span from a thread with no mirror reaches the flow's override instead of the installed adapters. So
     does a `startSpan` there under a parent that has one, and a manual `reportTrace` there.
- **A configuration overlaid inside a trace does not keep data from the outer adapters,** before this decision or after
  it. A span opened inside the overlay sends its live records to the overlay's adapters, but the auto-root's report
  walks the whole tree, that span included, and goes to the report adapters of the root's configuration. The overlay's
  report adapters receive no report for it. What an adapter must not see is the business of its `TracePolicy`, which
  filters live and report alike and refuses sensitive logs by default. The upgrade note must say so.
- **One trap remains off the JVM:** a bare `emit*` inside `withScope` or a `TraceConfig` overlay, without
  `withMirroredContext`, takes the fallback scope and the installed adapters. The library cannot detect it. The KDoc of
  the three verbs and the troubleshooting guide must say so.
- **A non-suspend function that logs onto the current span cannot move to common code as it is.** The shape
  `currentThreadSpan()?.log { … } ?: emitLog { … }` does not compile there, and `withMirroredContext` does not help,
  since the reader itself is JVM-only. Such a function becomes suspend and reads `currentSpan()`, or takes the span as a
  parameter. The compile error is deliberate: it names the call to change, where a null would lose the record's span
  silently. JVM and Android code keeps the shape. A common non-suspend reader is left until a consumer moves such code
  to a native target and shows it needs one.
- **File layout is part of the JVM ABI.** `currentThreadSpan` must stay in the class `SpanContextKt`, beside
  `currentSpan`. The JVM file therefore holds both, under `@file:JvmName("SpanContextKt")`, and the common
  `SpanContext.kt` declares `currentSpan` as `expect` with no other top-level member, or the compiler reports a
  duplicate class. The files of the other three elements follow the same rule.
- A span holds one more reference, to a configuration its flow already holds.
- **What waits for the port:** `ThreadMirrorElement`, the JVM-only readers and bridge, the file layout above, and the
  warning about a bare `emit*` in the KDoc and the troubleshooting guide, which describes no target kotrace has yet.

**Left to their own decisions** (all but a wall clock are settled in
[ADR-048](adr-048-multiplatform-core-targets-and-artifacts.md)): the portable clock (D08), an exception's class name on the wire, the name and rule of
`isJvmFatal` off the JVM, and the consumer baseline for native artifacts (ADR-027).

---

[← All decisions](../DECISIONS.md)
