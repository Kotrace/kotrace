# Decisions (ADR index)

Architecture Decision Records for kotrace. One file per ADR in `decisions/`. Read this index first;
open only the ADR you need.

## By concept

Many ADRs amend earlier ones, so the current rule for a concept is the **last** ADR of its chain, read together
with the section of [ARCHITECTURE.md](ARCHITECTURE.md) that states it. Read the earlier ADRs for context, not for the
rule. Behavior is tabulated in [docs/outcome-matrix.md](docs/outcome-matrix.md), which the tests generate.

| Concept | Chain, oldest → current | Current rule |
|---|---|---|
| The `span` verb and the trace boundary | 003 → 013 → 017 (016's shape superseded) → 026 | ARCHITECTURE §10 |
| Returned failures and the trace verdict | 016 → 018 → 020, with 022 for cancellation | ARCHITECTURE §10 |
| Birthplace, dedup and exception origin | 005 → 015 → 019 → 040 → 045 (041 rejected), with 012 → 045 for attached failures | ARCHITECTURE § Birthplace, §4 |
| Cancellation versus failure | 013 → 022 → 044 | ARCHITECTURE §10 |
| A span's two maps (`traits`, `attributes`) and their JSON | 001 → 004 → 032 | ARCHITECTURE §2 |
| Fan-out and the policy gates | 002 → 019 → 039 → 040 → 044, with 008 for unredacted reads | ARCHITECTURE §4, [writing-adapters.md](docs/writing-adapters.md) |
| Fault isolation and the `FaultHook` | 014 → 034 → 035 → 036 → 037 | ARCHITECTURE §10 |
| Reentrancy from a sink | 025 | ARCHITECTURE §11, `LiveAdapter.onLive` KDoc |
| Event cap and hot-path cost | 029 → 033 | ARCHITECTURE §2 |
| Cross-trace links | 009 (042 rejected) | ARCHITECTURE § Vocabulary, `TraceLink` KDoc |
| Span-less emits and scopes | 010 → 038 → 047 | README § Span-less emits & scopes |
| Install and configuration | 011, 033, 037, 038, 047 | README § Where to start, ARCHITECTURE §4 |
| OkHttp and Room integrations | 021 → 023 → 024 → 035 → 043 | ARCHITECTURE §7 |
| API, packaging and documentation | 007 → 030, 027, 028, 031, 048 (amends 007 and 027) | AGENTS.md, README § Coordinates |

## Index

| # | Title | Status | Date |
|---|---|---|---|
| [001](decisions/adr-001-span-filter-attrs-vs-emitted-info.md) | A span's fixed filter dimensions (`traits`) versus the payload it emits (`attributes`) | Accepted | 2026-08-18 |
| [002](decisions/adr-002-remove-capture-gate.md) | No capture gate: every event is stored, and fan-out is the single filtering authority | Accepted | 2026-08-21 |
| [003](decisions/adr-003-span-verb-rename-and-startspan-optin.md) | The suspend verb is `span` (it opens a span, not a trace); `startSpan` is gated behind `@NonSuspendTracingBridge` | Accepted | 2026-08-22 |
| [004](decisions/adr-004-tojson-nested-attributes-info.md) | `toJson` nests `attributes` / `span_attributes` instead of spreading them as sibling keys | Accepted | 2026-08-22 |
| [005](decisions/adr-005-birthplace-requires-throwable-drop-helper.md) | The report is the sole birthplace authority, with no public birthplace helper; a birthplace needs a throwable (the rule itself is ADR-015's lineage key) | Accepted | 2026-08-22 |
| [006](decisions/adr-006-span-terminal-state-safe-publication.md) | `Span` terminal state (`status`/`endNanos`) via safe publication of an immutable pair | Accepted | 2026-08-22 |
| [007](decisions/adr-007-dokka-and-compiled-kdoc-samples.md) | Adopt Dokka; KDoc examples are compiled `@sample`s, not prose snippets | Accepted | 2026-08-22 |
| [008](decisions/adr-008-unredacted-trace-read-optin.md) | Gate `renderTree` behind an `@UnredactedTraceRead` opt-in marker | Accepted | 2026-08-22 |
| [009](decisions/adr-009-trace-link-cross-trace-correlation.md) | `TraceLink`: cross-trace correlation on `trace_id` only (no `span_id`) | Accepted | 2026-08-26 |
| [010](decisions/adr-010-spanless-fanout-and-ambient-scope.md) | Span-less live fan-out + `scope_id`, a correlation level above `trace_id` (`scope ⊇ trace ⊇ span`) | Accepted | 2026-09-06 |
| [011](decisions/adr-011-strict-uninstalled-optin.md) | `strictWhenNotInstalled`: an opt-in fail-fast for emit-before-install | Accepted | 2026-09-07 |
| [012](decisions/adr-012-reporttrace-attached-orphan-failures.md) | `reportTrace(attached)`: trace-level orphan failures (for example, saga rollback throwables) on the report path, keyed to root, past the birthplace dedup | Accepted | 2026-09-07 |
| [013](decisions/adr-013-auto-root-span.md) | A top-level `span` self-owns its trace and reports at the outcome (auto-root, iff no span/collector in context), with no new verb | Accepted | 2026-09-12 |
| [014](decisions/adr-014-adapter-fault-isolation.md) | Per-adapter fault isolation across every fan-out phase (live / span-less / report), observed through the `FaultHook` | Accepted | 2026-09-12 |
| [015](decisions/adr-015-exception-origin-token.md) | Birthplace dedup by a stable, fail-open exception lineage key, not "deepest throwable-bearing span", so a recovered failure and a different escaping one both report | Accepted | 2026-09-13 |
| [016](decisions/adr-016-auto-root-returned-outcome.md) | `span(returnedOutcome = …)`: at an auto-root, the *returned value* maps to the trace outcome (failure-as-value); amends ADR-013 | Accepted (two-overload shape superseded by ADR-017) | 2026-09-14 |
| [017](decisions/adr-017-merge-span-overloads-default-returned-outcome.md) | One `span` (`returnedOutcome` defaulted to always-OK) and one `autoRootSpan` boundary; supersedes ADR-016's two-overload shape | Accepted | 2026-09-18 |
| [018](decisions/adr-018-ambient-failure-detector.md) | A *returned* failure value counts like a thrown one (span `ERROR` + birthplace): a process-wide classifier on `Kotrace` with a per-call override, and the root's classification supplies the default trace verdict; ADR-020 gives it its `returnVerdictClassifier` shape | Accepted | 2026-09-19 |
| [019](decisions/adr-019-exception-origin-marking.md) | Mark each report `ExceptionRecord` `BIRTHPLACE` versus `PROPAGATED`; move birthplace dedup from the walk to a per-adapter opt-in gate (`acceptsPropagatedException`, default false); amends ADR-005 | Accepted | 2026-09-19 |
| [020](decisions/adr-020-value-only-failure-classifier.md) | `ReturnVerdictClassifier` returns a `ReturnVerdict`: `Failure(null)` marks status with no synthetic record, `Failure(throwable)` keeps exception lineage, `Success` otherwise; amends ADR-018/019 | Accepted | 2026-09-23 |
| [021](decisions/adr-021-http-span-name-no-url-path.md) | OkHttp span name is a static symbol (`http <METHOD>`), never the raw URL path; optional caller-supplied `spanName` for sanitized route templates; breaking wire change (`operation`) | Accepted | 2026-09-25 |
| [022](decisions/adr-022-cancellation-vs-failure.md) | Cancellation versus failure: `CANCELLED` iff the running coroutine is itself cancelled (`!isActive`); a timeout escaping an inner `withTimeout` is `ERROR`; genuinely cancelled spans record no exception; amends ADR-013/018 | Accepted | 2026-09-25 |
| [023](decisions/adr-023-okhttp-trace-handoff.md) | OkHttp bridge carries the whole trace context (`TraceHandoff`), opens one HTTP span per execution, emits under the flow's configuration, never alters the call; `Span.end` exactly-once and exception-preserving | Accepted | 2026-09-25 |
| [024](decisions/adr-024-bounded-body-capture.md) | OkHttp `Level.BODY` is bounded and transport-neutral: request bodies over `bodyLimit` not written, others capped; response captured tee-on-read (never read ahead); one-shot/duplex/event-stream omitted; `bodyLimit >= 0` | Accepted | 2026-09-25 |
| [025](decisions/adr-025-same-thread-reentrancy.md) | Same-thread reentrancy: an emit from inside a live fan-out is stored but not fanned out again; an emit while the `install` provider resolves sees an installed, empty configuration: no recursion, no strict-mode trip | Accepted | 2026-09-25 |
| [026](decisions/adr-026-report-every-root.md) | `reportTrace` / `renderTree` walk every root of a collector (parentless spans and subtrees whose parent lies outside it) instead of only the first parentless span | Accepted | 2026-09-25 |
| [027](decisions/adr-027-consumer-dependency-baseline.md) | Published artifacts compile against and declare a consumer baseline (Kotlin language/API 2.2 + stdlib 2.2.0, coroutines 1.10.2, OkHttp 4.12.0, Java 11 API, Room 2.6.1, Android API 21), not this build's latest; POMs carry name/license/scm; one `kotrace.conventions` plugin | Accepted | 2026-09-25 |
| [028](decisions/adr-028-api-hygiene-0-5-0.md) | 0.5.0 API hygiene: `resetForTest` behind `@KotraceTestApi`; `toTraceparent` validates W3C ids; `Span.events`/`Span.exception` behind `@UnredactedTraceRead`; event/link attribute maps snapshotted at construction; Room `tracing(delegate)` | Accepted | 2026-09-25 |
| [029](decisions/adr-029-bounded-hot-paths.md) | Bounded hot paths: table-lookup id encoding; report tree walk lazy and shared across adapters (a status self-gate pays no walk); span timeline capped at `Span.MAX_EVENTS`, oldest dropped first (named events, then logs, an exception only when nothing else is left), `droppedEvents` counted; the span's own copy-on-write `EventTimeline` evicts in one copy, holds the cap exactly, and gives a report an O(1) snapshot | Accepted | 2026-09-25 |
| [030](decisions/adr-030-compiled-readme-snippets.md) | README Kotlin snippets are compiled twins checked by `ReadmeSnippetsTest`; Dokka (warnings as errors) covers `kotrace-okhttp` and `kotrace-room`; `span` in `flow { }` guidance; extends ADR-007 | Accepted | 2026-09-25 |
| [031](decisions/adr-031-feature-packages.md) | Split the core into feature packages: `adapter` (sink contract), `report` (`reportTrace`, `renderTree`), `bridge` (non-suspend opt-in), `internal` (shared guards); `span {}`, configuration and the model stay in `dev.kotrace`; breaking (0.5.0) | Accepted | 2026-10-08 |
| [032](decisions/adr-032-span-traits-and-attributes.md) | A span's two maps by role: `traits` (filter dimensions) and `attributes` (payload: `spanAttributes` on a record, `"span_attributes"` on the wire) | Accepted | 2026-10-10 |
| [033](decisions/adr-033-configurable-span-event-cap.md) | The span event cap is `TraceConfig.maxEventsPerSpan` (also on `Kotrace.install`), default 1,000; read once when a span opens and kept as `Span.maxEvents`, per span, never per trace | Accepted | 2026-10-11 |
| [034](decisions/adr-034-own-faults-never-change-the-outcome.md) | A fault of kotrace's own never changes the traced outcome: a span that fails to open runs its block untraced (`FaultPhase.SPAN_OPEN`), a report fault is contained (`FaultPhase.REPORT`); only the strict-not-installed failure still reaches the traced code | Accepted | 2026-10-14 |
| [035](decisions/adr-035-integration-faults-reach-the-hook.md) | One public fault-isolation rule, `runIsolated` (`@KotraceIntegrationApi`), for the core and every integration: integrations report their faults to the `FaultHook` as `FaultPhase.HTTP` / `DATABASE`; the strict-not-installed failure reaches the traced code from integrations too, never replacing the call's own exception | Accepted | 2026-10-16 |
| [036](decisions/adr-036-fault-hook-names-the-step.md) | `FaultHook.onFault(phase, faultMessage, cause)`: a stable symbol naming the failing step (`live.deliver`, `http.response.body`) replaces the faulting adapter | Accepted | 2026-10-16 |
| [037](decisions/adr-037-process-wide-fault-hook.md) | One process-wide `FaultHook`, `Kotrace.installFaultHook`, install-once, apart from `TraceConfig` and `install`, so a provider fault (`FaultPhase.INSTALL`) and faults with no configuration reach it | Accepted | 2026-10-17 |
| [038](decisions/adr-038-process-fallback-scope.md) | A process-wide fallback scope (`install(fallbackScopeId = …)`): a record outside any `withScope` takes the installed provider's id, so no record is unjoinable; an ambient `withScope` always wins | Accepted | 2026-10-24 |
| [039](decisions/adr-039-adapter-accepts-attribute.md) | An adapter receives no attribute it has not accepted: `TracePolicy.acceptsAttribute(key, value)` defaults to `false`, applied per adapter view on live and report records; the consumer writes the predicate (a debug adapter may accept all); kotrace's own keys are published and admitted like any other | Accepted | 2026-10-26 |
| [040](decisions/adr-040-explicit-exception-origin.md) | A report stamps an `addException` record `ExceptionOrigin.EXPLICIT`, never `BIRTHPLACE`; `TracePolicy.acceptsExplicitException` (default `true`) lets a sink that ships explicit exceptions live drop it from the report; setting it `false` is the adapter's own claim of live delivery | Accepted | 2026-10-29 |
| [041](decisions/adr-041-birthplace-already-explicit.md) | `addException` also records its throwable's canonical lineage; the report marks a birthplace/propagated record sharing it under the same root, and `TracePolicy.acceptsExplicitlyRecordedBirthplace` (default `true`) lets a sink keep one. **Rejected:** capture is not delivery, the evidence can be evicted, attached orphans and other roots stay unmatched | Rejected | 2026-10-29 |
| [042](decisions/adr-042-spanless-emit-links.md) | `emitException` / `emitLog` / `emitNamed` take `links`, so a standalone record about another trace carries the edge without a throwaway root span. **Rejected:** recording inside the linked root already carries the link; the change breaks positional or trailing-lambda calls | Rejected | 2026-10-29 |
| [043](decisions/adr-043-room-query-executor-carries-trace.md) | Room's query executor carries the submitting thread's trace context: `tracing(queryExecutor)` wraps it (else Room's default IO executor), so a Room 2.6 suspend read, launched outside the caller's coroutine, logs onto its span; the core mirrors through `TraceHandoff.withCapturedContext` | Accepted | 2026-11-01 |
| [044](decisions/adr-044-span-records-in-the-report.md) | A report carries one `SpanRecord` per span (identity, start, end, `SpanStatus`; no traits, events or throwable), before its events, behind `TracePolicy.acceptsSpanRecords` (default `false`), report-only, status and end frozen at report entry; `SpanStatus.CANCELLED` for a genuine cancellation (amends 022); `toJson` span line with `duration_nanos`, no timestamp | Accepted | 2026-11-01 |
| [045](decisions/adr-045-attach-exception-from-any-span.md) | `attachException(cause)` attaches a trace-level failure from any span: held on the collector, unique by identity (the first registered owner wins), owner within the current collector, bounded at 100 with `kotrace.attached_dropped`, report-only, a no-op without a collector; `ExceptionOrigin.ATTACHED` stamps it and `TraceOutcome.attached`, so a sink routes it apart from the verdict; amends 012, 019, 040 | Accepted | 2026-11-07 |
| [046](decisions/adr-046-handoff-resumes-as-coroutine-context.md) | `TraceHandoff.asCoroutineContext()` resumes a captured handoff as coroutine context elements (span, collector, configuration override, ambient scope), so a coroutine on any dispatcher joins the flow's trace; `Request.traceHandoff()` exposes the handoff `TracingCallFactory` tagged, read-only, with the capture rules unchanged (none inside a live fan-out); for an OkHttp `Authenticator` (extends 023) | Accepted | 2026-12-10 |
| [047](decisions/adr-047-trace-context-without-a-thread-mirror.md) | For targets with no `ThreadContextElement`: a span keeps the `TraceConfig` override it opened under, and its emits use it on every target, the JVM included; the `currentThread*` readers and the non-suspend bridge are JVM-only; `withMirroredContext { }` gives a span-less emit its scope and override; amends 010 | Accepted | 2026-12-23 |
| [048](decisions/adr-048-multiplatform-core-targets-and-artifacts.md) | The core is a Kotlin Multiplatform library for the JVM and iOS: `dev.kotrace:kotrace` keeps its coordinates and Gradle picks `kotrace-jvm` or an iOS artifact (Maven names `kotrace-jvm`); platform needs are one internal `expect` file; an iOS consumer needs Kotlin 2.4; amends 007 and 027 | Accepted | 2026-12-23 |
