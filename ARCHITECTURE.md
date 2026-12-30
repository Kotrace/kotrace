# kotrace architecture

How the pieces fit and **why** they are shaped the way they are. [README.md](README.md) is the
what-and-how-to-use; this is the reference for the design decisions behind it. Read it before changing the
data model, the fan-out, or the boundary rules.

---

## 1. Scope, and what kotrace deliberately is not

kotrace is a **tiny, in-process, coroutine-native span tracer** for Kotlin on the JVM, Android and iOS. It builds a per-flow tree
of spans over `CoroutineContext`, marks the failing path, and fans the finished tree out to consumer
**adapters**, while emitting a **W3C `traceparent`** header so a client trace stitches to a backend one
with **no OpenTelemetry SDK** on either side.

It is scoped **narrowly on purpose**. The narrowness is what lets it stay small and make choices a
general-purpose observability SDK cannot:

| kotrace does | kotrace does **not** |
|---|---|
| one process, one call tree per flow | distributed tracing across services |
| buffer the tree, decide reporting at the end (**tail**) | head sampling / per-span streaming |
| span events bound to an operation | a standalone log store (a span-less emit goes live only) |
| keep the live `Throwable` for a crash reporter | serialize everything for a wire exporter |
| a `traceparent` on the wire as the upgrade seam | its own backend / collector protocol |

The **wire format is the contract**: an OpenTelemetry upgrade later is additive (§9).

### At a glance

```mermaid
flowchart TD
  logSpan["Span.log"] --> LE["LogEvent"]
  addEvent["Span.addNamed"] --> NE["NamedEvent"]
  catch["span{} catch (on failure)"] --> ERR["Span.addException → ExceptionEvent"]

  LE --> SP[("Span in SpanCollector<br/>(one trace, buffered)")]
  NE --> SP
  ERR --> SP

  LE -.->|immediate| LIVE
  NE -.->|immediate| LIVE

  SP ==>|"reportTrace(status), at trace end"| WALK{{"one DFS walk"}}
  WALK --> LR["LogRecord"]
  WALK --> XR["ExceptionRecord (birthplace)"]
  WALK --> SR["SpanRecord (acceptsSpanRecords)"]

  LIVE["LiveAdapter.onLive<br/>LogRecord + NamedRecord + ExceptionRecord"]
  LR --> REPORT
  XR --> REPORT
  SR --> REPORT
  REPORT["ReportAdapter.onReport(status)<br/>breadcrumbs + crash + spans on request"]
```

Capture is **normalized** (events on the span, id stored once); egress is **denormalized** (flat,
id-stamped records). Live fans out per-event as it happens; report fans the whole tree out once at the end.

Which events reach the **report** is one declared predicate, `SpanEvent.reportable()` (`report/Report.kt`),
exhaustive over the sealed `SpanEvent`: `LogEvent` and `ExceptionEvent` yes, `NamedEvent` no (live-only). It
gates *whether*, not *how*: `reportTrace` still collects a log per span and the exception at the birthplace. It
is not an implicit `filterIsInstance`: a future event kind fails to compile until it classifies itself
there, so it can never be silently dropped from a failure report.

### Vocabulary

The canonical words. kotrace **owns** these. A consumer (for example, the Camailux `:core:common` facade)
references them and adds its own binding terms on top; it does not redefine them. The four verbs never
interchange.

| Term | Precisely |
|---|---|
| **tracing** | the concern / this library, never a runtime object. |
| **trace** | **one call tree** = one `trace_id`, per flow. The verb that opens a **span** within it is `span(name){}`, named for the node it opens, not the tree (ADR-003). |
| **scope** | a **live-only correlation umbrella above a trace** (`scope ⊇ trace ⊇ span`, ADR-010): a nullable `scope_id`, set by `withScope(scopeId){}`. **Not a span**: it opens no reportable tree and has no duration, outcome, `status`, or report path; it is a plain correlation key, never a filter dimension. Groups many traces **and** their orphan emits under one session/journey key. Outside any `withScope`, a record takes the process-wide **fallback scope** installed with `Kotrace.install(fallbackScopeId = …)`, if any (ADR-038); an ambient scope always wins. |
| **span** | **one node** (`Span`): a name, a status, `traits`, `attributes`, `events` (the birthplace `ExceptionEvent`, if any, lives among them; there is no `error` field), a parent. Entity, not value (§2). |
| **link** | a **cross-trace causal edge** (`TraceLink` on `Span.links`): a reference to another *trace* by `trace_id` only (no `span_id`; ADR-009), the OpenTelemetry *span link* shape. Distinct from `parentId` (the **in-tree** edge). Birth-set like `attributes`; surfaces on the wire as a `links` array on every record off the span. Never interchange with **parent**. |
| **operation** | the owning **`Span.name`** at egress: its label as the flat **join key** on every `TraceRecord` and `toJson` column. `name` = the in-memory field; `operation` = that value as the wire/backend-join key (OpenTelemetry-aligned). A **wire contract** (§2), and distinct from `NamedRecord.name` (the *event*'s name). |
| **record** | a flat **egress line** (`TraceRecord`), lifted off a span at fan-out. Three kinds per event ↓, including report-only attached failures, plus a `SpanRecord` for the span itself, in a report only and only to an adapter that asks (`acceptsSpanRecords`, ADR-044). |
| **log** | a **breadcrumb** event (`Span.log` → `LogEvent` → `LogRecord`): a line bound to a span. |
| **event** (named) | a **named / analytics** occurrence (`Span.addNamed` → `NamedEvent` → `NamedRecord`, OpenTelemetry `addEvent` shape). |
| **exception** | a throwable on `Span.events` (read via `Span.exception`, §8), or a trace-level failure registered by `attachException` or passed as `attached`. Each surfaces as `ExceptionRecord`; attached failures have no timeline entry. It is subject only to `TracePolicy.acceptsEvent` (which defaults to keeping it), so a breadcrumb filter never drops the crash unless a policy explicitly covers exceptions; it does **not** bypass every gate. |
| **span-less emit** | `emitLog` / `emitNamed` / `emitException` (ADR-010): the **orphan** counterparts of the span-scoped `log` / `addNamed` / `addException`, for an occurrence outside any span (an app-lifecycle or push callback, a non-coroutine entry). Fanned **live-only** through the resolved configuration (context override, else the process-wide `Kotrace` configuration ↓), gated by policy; a record with null identity, carrying the active `withScope`'s `scope_id`, else the installed fallback's (ADR-038). `emitException(cause, attributes)` (and `addException(cause, attributes)`) populate record-level `ExceptionRecord.spanAttributes` while the event stays object-only (ADR-005). |
| **report** | the **tail** fan-out at trace end (`ReportAdapter.onReport(status)`): buffered tree, breadcrumbs, exceptions and report-only attached failures, plus spans for an adapter that asks. Each sink selects by status and origin. |
| **live** | the **per-event** fan-out as it happens (`LiveAdapter.onLive`): immediate, ungated by trace status; attached failures are report-only. |
| **status** | `SpanStatus` = one node's outcome (`OK`/`ERROR`/`CANCELLED`, the last for a span whose own coroutine was cancelled, ADR-044); `TraceStatus` = the whole trace's verdict (`OK`/`ERROR`/`CANCELLED`). Separate on purpose (§2). |
| **adapter** | a consumer sink (`TraceAdapter`): `ReportAdapter` (tail) or `LiveAdapter` (per-event). |

---

## 2. The data model

Two levels, deliberately distinct: **capture** (rich, span-local, cheap to buffer) and **egress** (flat,
identity-stamped, adapter-ready). The tracer normalizes at capture and denormalizes only at the boundary.

### `Span`: the node (an entity, not a value)

A `Span` is one unit of work; a tree of them linked by `parentId` is the call path. It is a **plain
`class`, not a `data class`**:

- It has **identity** (`spanId`, a 64-bit random hex) and **mutates over its life**: `status` and `endNanos`
  change after it opens (a safely-published atomic pair, ADR-006), and it gains events and `attributes`. Value
  semantics are wrong for it: a generated `hashCode` over that mutable state
  would shift while the span sits in a collection; `copy()` would mint a second span sharing one `spanId`.
  Two spans are the same span iff they are the same instance.
- There is **no exception field**: a throwable is an `ExceptionEvent` on the span's timeline, read via the
  `Span.exception` extension (see §8).
- Its timeline is **copy-on-write and bounded** (`EventTimeline`, ADR-029/033): appends from parallel children
  and off-coroutine bridges are serialized, a read or a report snapshot takes the current array without a lock,
  and past `maxEvents` an append discards the oldest named event, else the oldest log, else the oldest
  exception, in the same copy. `droppedEvents` counts the discards.

`spanId`/`traceId` uniqueness is **probabilistic, not enforced** (random, no registry): within one trace
(a handful of spans) a 64-bit collision is ~0, matching the W3C guarantee.

A span carries **two** string→string channels, split by role (ADR-001, names from ADR-032):

- **`traits`**: **fixed filter dimensions**, an immutable `Map` set at birth (`layer=http`). The *only*
  per-span input a `TracePolicy.acceptsSpan` gate reads. Immutable, so a gate decides identically at live
  emit and report, with no dependence on when it runs. Traits never reach a record.
- **`attributes`**: the payload a sink sees, a mutable channel seeded when the span opens
  (`span(…, attributes = …)`) and written later via `putAttribute`, often with a late value (`http.status`, known
  only once the response returns). It rides onto every `TraceRecord` as
  `spanAttributes`, each attribute only to an adapter whose `acceptsAttribute` admits it (§4), but is **never** a
  filter key: it decides what a record shows, never whether it is delivered.

The split is a correctness invariant, not tidiness: a value known only late (a result) cannot be a filter
input, because at live emit time its presence varies with event order, and a policy filtering on it would race. So
late values are attributes (payload), fixed birth values are traits (filter). See §4, ADR-001 and ADR-032.

### `SpanEvent`: a capture-time occurrence (sealed)

```
sealed interface SpanEvent { atNanos }
  ├─ LogEvent(attributes, message, sensitive)   // a log line: Span.log
  ├─ NamedEvent(name, attributes)               // an OTel event.name occurrence: Span.addNamed
  └─ ExceptionEvent(throwable, lineageKey)      // a recorded throwable: Span.addException, a span's catch (§8)
```

An **event is the umbrella**; a log line is one *kind* of it, a named/analytics occurrence another, a recorded
throwable the third. The
name is `SpanEvent`, not `SpanLog`, precisely to leave room for the non-log kind. Events are the
**normalized** form: the span's identity lives once on the `Span`, so buffering N events costs no repeated
id. Most traces succeed and their events are discarded, so buffering the lean form, not id-stamped records,
is the tail-efficiency win.

`sensitive` is a **capture-site classification** (this message carries user data, such as a captured body), **not**
a routing decision. Where it goes is a policy decision (§4); the flag only says *what it is*.

### `TraceRecord`: an egress line (sealed)

```
sealed interface TraceRecord { traceId?, spanId?, parentId?, operation?, atNanos, scopeId?, spanAttributes, links }
  ├─ LogRecord(attributes, message, sensitive)  // from a LogEvent
  ├─ NamedRecord(name, attributes)              // from a NamedEvent
  └─ ExceptionRecord(throwable, origin)         // from an ExceptionEvent; origin BIRTHPLACE / PROPAGATED / EXPLICIT / ATTACHED
```

The **denormalized** form: flat, with the identity/join fields stamped on (a raw `SpanEvent` carries
none). This is the **contract an adapter sees**: the rich `Span` never crosses to a consumer, so a
consumer never depends on kotrace's internal node shape.

**`scope_id`, above `trace_id`** (ADR-010). A nullable correlation key, one level up (`scope ⊇ trace ⊇
span`): a span opened inside a `withScope` stamps it alongside `trace_id`; a span-less emit inside one
carries it alone. Outside any `withScope`, both take the process-wide fallback installed with
`Kotrace.install(fallbackScopeId = …)` (ADR-038): one internal resolver gives every site (a span opening, a
span-less emit, `startSpan`, `TraceHandoff`) the ambient id, else the fallback's value, else null. The provider is
read at each resolution and only when no ambient scope exists; a throw from it yields null and reaches the
`FaultHook` (`scope.fallback`), so the record is still delivered. `toJson` emits `"scope_id"` **only when
non-null**, so a record with no scope has no such key (parallel to ADR-004 nesting). It is **never** read by a
`TracePolicy`, the report path, or any status/duration/outcome logic: a plain key, kept a distinct field
so that distinction is structural, not conventional.

**Nullable identity** (ADR-010). `traceId` / `spanId` / `operation` are nullable because a **span-less
emit** (`emitLog` / `emitNamed` / `emitException`) has no span and thus no trace, so its record carries null
identity and (if a scope or the fallback applies) a `scope_id`. A record lifted off a real `Span` always has them set.

**`operation` versus `name` : the egress rename** (defined in §1 Vocabulary). `operation` is the owning
`Span.name`, carried on every record as the flat join key; it is a `toJson` column, so it is a **wire
contract** a backend joins on. It collides deliberately with `NamedRecord.name`, which is the *event*'s
name (`NamedEvent.name`): on a `NamedRecord`, `operation` = the span, `name` = the event. Renaming
`operation`→`name` would both alias the event name and break the join wire, so both stay.

Capture and egress are both **three** kinds, one-to-one. The sealed `SpanEvent` has `LogEvent`,
`NamedEvent`, and `ExceptionEvent`: the exception is an **event on the span**, not a `Span.error` field
(its single source of truth is `Span.events`, read via the `Span.exception` extension). `ExceptionRecord` is
lifted from a timeline `ExceptionEvent`, or built at report time from an attached failure on its owner.
`ExceptionRecord.origin` is `BIRTHPLACE`, `PROPAGATED`, `EXPLICIT` or `ATTACHED` at report time, and null live.
`ATTACHED` marks both registry entries and the `attached` argument (ADR-045).
Mapping:

```mermaid
flowchart LR
  subgraph cap["capture (3 kinds, on Span.events)"]
    LE["LogEvent"]
    NE["NamedEvent"]
    XE["ExceptionEvent"]
  end
  subgraph eg["egress (3 kinds, id-stamped)"]
    LR["LogRecord"]
    NR["NamedRecord"]
    XR["ExceptionRecord"]
  end
  LE --> LR
  NE --> NR
  XE -->|at birthplace| XR
```

---

## 3. Propagation and boundaries: four context elements

kotrace hangs four things on the `CoroutineContext`, each a `ThreadContextElement` with a `ThreadLocal`
mirror on the JVM. The mirror is what lets **non-suspend code on a coroutine's thread** (an OkHttp factory, a Room
callback) read them without a `coroutineContext` handle.

| Element | Carries | Read via | Decides |
|---|---|---|---|
| `SpanContext` | the active span | `currentThreadSpan()` (suspend: `currentSpan()`) | who is a new span's **parent** |
| `SpanCollector` | every span and the registered trace-level failures | `currentThreadCollector()` | which tree is **collected** |
| `TraceConfig` | the consumer's adapters + policies | `currentThreadConfig()` (suspend: `currentConfig()`) | how the trace **fans out** |
| `ScopeContext` | the ambient `scope_id` (ADR-010) | `currentThreadScopeId()` (suspend: `currentScopeId()`), ambient only | the correlation umbrella above `trace_id`; without one, a record takes the installed fallback (ADR-038) |

These are **four separate boundaries**, decoupled on purpose: a span can have a `traceId` (identity) but no
collector (untraced-but-identified); the configuration is orthogonal to both. Why a `ThreadContextElement` and not
a bare `ThreadLocal`: a coroutine resumes on different threads, so the mirror must be re-established on every
resume and restored on the way out; that is exactly the `updateThreadContext`/`restoreThreadContext`
contract, which all four delegate to one internal `ThreadMirror`. That contract exists in coroutines for the JVM only.
Common code extends `ThreadMirrorElement`, an alias of it on the JVM and an interface nothing calls on iOS, so what must
work there does not depend on it: `span` reads the coroutine context, a span holds its own configuration override, and
`withMirroredContext { }` mirrors the coroutine's four elements for one non-suspend block. The `currentThread*` readers
and the non-suspend bridge exist on the JVM only (ADR-047). `AbstractCoroutineContextElement` supplies
only the `key` plumbing; it could be handwritten.

### `SpanCollector` is per-trace and ephemeral

One collector = one trace, seeded at the root and dead when the root returns (fan-out, then GC). The seeding
is normally **implicit**: a top-level `span { }` opened with no span and no collector in context **auto-roots**
(ADR-013): it installs the collector (`withContext(collector)`), opens the root, and calls `reportTrace` at
the outcome; a consumer may still seed one by hand (`withContext(collector)` + its own `reportTrace`) for
bespoke control. There is **no global registry** accumulating traces, and that is what keeps memory flat and
what makes kotrace's tail decision safe (§4): it buffers exactly one flow at a time.

A hand-seeded collector can still end up holding **more than one tree**: two top-level spans under it, or a
collector seeded inside a traced flow, whose spans are children of a span it does not hold. `reportTrace`
walks every root (a parentless span, or one whose parent is not in the collector) into the one report, each
record keeping its own `trace_id`/`parent_id`, and `renderTree` renders each root (ADR-026). Nothing is dropped
because it is not under the first root.

The collector also holds a lazily allocated registry of at most 100 attached throwable identities (ADR-045).
`attachException` reads the current span and collector without resolving configuration or checking cancellation.
An owner outside the collector is ignored. One lock serializes membership, identity uniqueness, capacity,
insertion and the owner's `kotrace.attached_dropped` increment. The first registration fixes ownership and time;
refused identities are not retained. Reporting does not drain the registry or reset its bound.

**The one process-global** (ADR-010). Per-*flow* state (the collector, the current span, the scope) is
context-scoped and pure. **Configuration is not per-flow**: which sinks and policies a consumer runs is static and
process-wide, so it lives in `Kotrace`, the install-once fan-out configuration. The global is the default, and a
per-flow `TraceConfig` on the context (`withContext(collector + TraceConfig(...))`) is an **override** for that
flow, which each span keeps from the moment it opens (§4, ADR-047).
This is what lets a **span-less emit** and a non-suspend root fan out with no coroutine to carry adapters.
`Kotrace.install(...)` publishes the configuration once at startup through an `AtomicReference` (safe publication);
it is read-only after, and a second installation is a hard error (fail-closed, no silent replace). The library's
process state is that configuration, the `FaultHook` (installed once the same way, apart from it, ADR-037) and
the opt-in strict switch (ADR-011); all are optional: with nothing installed and no override, every path is a
safe no-op. (Report needs a `SpanCollector`: a top-level suspend `span` auto-roots
one (ADR-013); a non-suspend flow or a flow that only performs span-less emission has none, so it is live-only by
construction.)

**Setup guidance.** Under dependency injection (Hilt/Koin), resolve the adapters from the graph and `install` once at app
start; the `install { … }` provider overload registers a supplier resolved lazily on first fan-out, for when
the graph is not ready at class-load. A flow needing *different* sinks overlays a per-flow `TraceConfig` on
its context (an override), so the global is not a straitjacket. Reserve the global for framework-owned,
non-suspend entrypoints (app lifecycle, a push callback) where no context can be threaded in; everything
coroutine-rooted can use a context `TraceConfig` instead, which is also what keeps tests hermetic (they set
their own configuration per `withContext` and never touch the global).

### The failing path, and why `status` propagates

`span { }` is instrumentation: it observes and **rethrows**, never swallows. On the way up, *each* enclosing
`span`'s catch marks its span `ERROR` and rethrows. So the **whole ancestor chain** the exception passed
through uncaught is marked, and it stops exactly where a `try/catch` handled it. This is runtime
control-flow information: a deep-search over the finished tree **cannot** distinguish "error handled and
recovered" (trace OK) from "error escaped" (trace failed), because both leave the same error at the
birthplace. Propagated `status` records where the exception actually stopped; that is why it must be set as
the exception travels, not derived afterward.

```mermaid
flowchart TB
  subgraph uncaught["uncaught: trace FAILS"]
    direction TB
    L1["login (ERROR)"] --> R1["repo (ERROR)"] --> D1["dataSource (ERROR) ◀ birthplace"]
  end
  subgraph handled["caught at login: trace SUCCEEDS"]
    direction TB
    L2["login (OK), try/catch recovered"] --> R2["repo (ERROR)"] --> D2["dataSource (ERROR) ◀ birthplace"]
  end
```

The throwable is born at `dataSource` and marks each span its rethrow passes through, until a `try/catch`
stops it. Same error at the birthplace in both trees; only propagated `status` (login OK versus ERROR) tells the
two apart. A read-time search over the finished tree cannot.

The same catch also records the climbing throwable on each ancestor, as an `ExceptionEvent` on that span's
timeline (§8). Every copy of one failure carries the same **lineage key** (ADR-015), even when coroutine
stack-trace recovery hands each boundary a copy, so the report can tell the copies from the origin (§ birthplace).

### Birthplace

The **birthplace** of a failure is the deepest span carrying its lineage: an `ExceptionEvent` belongs at a span
iff no descendant carries the same lineage key (`TraceTreeIndex.birthplaceExceptionsOf`, ADR-015). The report
emits every copy, stamped `BIRTHPLACE` or `PROPAGATED` (ADR-019), and a default adapter drops the propagated ones
(`TracePolicy.acceptsPropagatedException`), so a crash sink sees each failure once, not once per ancestor.
Keying on the throwable's lineage (not merely "no child errored") is what stops a throwable-less `ERROR` leaf (a
bridge span ended `end(ERROR, null)`, for example, an OkHttp 500 that returned) from shadowing an ancestor's real crash
out of the report, and keeps two unrelated failures on one branch apart. `report` is the sole birthplace
authority; there is no separate public helper. A surviving record is gated **only** by
`TracePolicy.acceptsEvent` (default: kept), so a breadcrumb filter never swallows the crash cause unless a
policy explicitly covers exceptions.

---

## 4. The one fan-out path

There is a **single** fan-out mechanism; the consumer supplies all policy through **adapters**. Many
adapters = many independent routes off one trace, with no core change.

```
sealed interface TraceAdapter { policy: TracePolicy }
  ├─ LiveAdapter   { onLive(record) }                       // per-event, as it happens
  └─ ReportAdapter { onReport(status, records: Sequence) }  // whole tree, at the end

interface TracePolicy {
  acceptsSpan(span): Boolean            // per-span breadcrumb filter: reads span.traits ONLY (fixed,
                                        //   birth-set); never span.attributes (late), the race-free invariant, ADR-001
  acceptsEvent(event): Boolean          // per-event filter over SpanEvent (e.g. a "level" attribute threshold)
  acceptsSensitive: Boolean             // receive sensitive records? default false (fail-closed)
  acceptsPropagatedException: Boolean   // receive PROPAGATED climb copies, or birthplaces only? default false
                                        //   report-only, ADR-019
  acceptsExplicitException: Boolean     // receive EXPLICIT (addException) records? default true; false claims
                                        //   the adapter shipped them live. Report-only, ADR-040
  acceptsAttribute(key, value): Boolean // receive this attribute? default false (fail-closed), live and report;
                                        //   filters a record's attribute maps, never its delivery, ADR-039
}
```

- **Role, not flag.** An adapter *is* a `LiveAdapter` and/or a `ReportAdapter`; membership (`is LiveAdapter`)
  replaces any `wantsLive` flag, so the two can never fall out of sync.
- **Self-gate, lazily.** `onReport` receives the `status`, so a failure-only adapter writes
  `if (status == TraceStatus.OK) return`; `records` is a lazy `Sequence`, so a skipped outcome forces no walk or
  allocation. There is no separate `reports(status)` predicate: it would just re-hand the status the
  callback already has.
- **One walk, N views.** `SpanCollector.reportTrace(status)` walks the tree once into `(span, event, origin)`
  entries; each adapter gets a lazy view filtered by *its* policy. A `LogRecord` passes `acceptsSpan(span)` ∧
  `acceptsEvent(event)` ∧ (`!sensitive` ∨ `acceptsSensitive`). `NamedRecord`s are **not** in the report path:
  analytics is a live concern (below).
- **An adapter receives no attribute it has not accepted** (ADR-039). Each record handed to an adapter, live or
  report, span-less included, keeps in `spanAttributes`, the event's `attributes` and each link's `attributes` only
  what `acceptsAttribute(key, value)` admits; by default nothing. kotrace never interprets a key: the predicate is
  the consumer's (an allowlist, a value shape, `true` for a debug watch), and kotrace's own keys
  (`Span.EVENTS_DROPPED_ATTRIBUTE`, `HttpSpan.STATUS` / `OUTCOME`) are public constants admitted like any other.
  The span keeps every attribute, so adapters on one flow see different views of the same event. The live record
  is built once and shared; an adapter gets a copy only when its policy rejects one of the record's attributes, so
  an adapter accepting everything, or a record with none, costs no copy. The predicate runs per attribute per
  adapter, on the logging thread for a live record: it must stay cheap. A rejection is policy, not a fault; a
  throwing predicate rejects that attribute, the record is still delivered, and the `FaultHook` hears of it
  (`live.attribute`, `spanless.attribute`, `report.attribute`). `acceptsEvent` still reads the event's own
  attributes (a `level` threshold), unfiltered: the gate decides delivery, `acceptsAttribute` only what the
  delivered record shows.
- **Birthplace versus propagated is a per-adapter view, not a global truncation** (ADR-019). The walk keeps a
  climbing exception's ancestor copies and stamps each `ExceptionRecord` `BIRTHPLACE` (deepest span carrying the
  lineage, ADR-015) or `PROPAGATED` (an ancestor copy). The view drops `PROPAGATED` unless the adapter opts in
  via `acceptsPropagatedException`, applied **before** `acceptsEvent`, so a default (crash) adapter is never
  invoked on a dropped copy and sees birthplaces only. An opt-in (log/trace-viz) adapter receives the full
  marked climb off the *same* walk. An `addException` record is stamped `EXPLICIT` instead, never a birthplace,
  and an adapter that ships those live drops them from its view with `acceptsExplicitException = false`, applied
  before `acceptsEvent` too (ADR-040). Attached failures are stamped `ATTACHED`: neither origin gate excludes them,
  and `acceptsEvent` still decides delivery. `acceptsSpan` and `acceptsSensitive` are not consulted. `toJson` writes
  `"exception_origin"` as `propagated`, `explicit` or `attached`, so a
  birthplace record carries no origin key. A live `ExceptionRecord` is unclassified
  (`origin = null`): the tree is incomplete when it is emitted.

### Live versus report: two timings, one mechanism

| | Emitted | Kinds | Trigger |
|---|---|---|---|
| **Live** (`onLive`) | per event, immediately | `LogRecord`, `NamedRecord`, `ExceptionRecord` | any registered `LiveAdapter` |
| **Report** (`onReport`) | once, at trace end | `LogRecord`, `ExceptionRecord`, and `SpanRecord` when the policy asks (ADR-044) | `reportTrace(status)` |

A **named/analytics** event fires **live** (on success too), never tail-buffered for failure; that is the
right lifecycle for product data. A **log breadcrumb** rides both: live if a live adapter is watching, and
buffered to the end report. The **exception** rides both too: live as it is thrown (a watch sees it climb
the tree, deepest first, ungated by trace status), and at report, where the default view is deduped to the birthplace,
gated on failure, an `acceptsPropagatedException` adapter seeing the whole marked climb (ADR-019). Live is
awareness; report is the crash verdict (§8). Building the live record is skipped
entirely when no live adapter is registered, so a production report-only trace pays nothing per event.

One trace, end to end. A child fails and the failure escapes the root:

```mermaid
sequenceDiagram
    participant Code as Traced code
    participant Root as span("root")
    participant Child as span("child")
    participant Live as LiveAdapter
    participant Report as ReportAdapter
    Code->>Root: span("root") { … }
    Note over Root: no span and no collector in context:<br/>auto-root, installs a SpanCollector (ADR-013)
    Root->>Child: span("child") { … }
    Child->>Live: onLive(LogRecord) for each log { }
    Child->>Live: onLive(NamedRecord) for each addNamed
    Note over Child: block throws: span ERROR, ExceptionEvent recorded
    Child->>Live: onLive(ExceptionRecord, origin = null)
    Child-->>Root: rethrows unchanged
    Root->>Live: onLive(ExceptionRecord, origin = null), the climb copy
    Note over Root: verdict: thrown → ERROR (CANCELLED if the root's own<br/>coroutine was cancelled); returned → returnedOutcome,<br/>else the classifier, else OK (ADR-016/018/022)
    Note over Root: one walk stamps each exception BIRTHPLACE,<br/>PROPAGATED or EXPLICIT (ADR-015/019/040)
    Root->>Report: onReport(ERROR, records), filtered per adapter policy
    Root-->>Code: rethrows unchanged
```

The live calls happen while the code runs, on its thread; the report happens once, when the root ends. A child is
never a report boundary: `returnedOutcome` is read only at the auto-root. A nested wrapper registers trace-level
failures inside its span block through `attachException`; they survive an outer return, failure or cancellation.
Before the lazy shared walk, `reportTrace` captures membership, freezes spans, copies the registry, then copies the
`attached` argument. Each copy has separate `runIsolated` protection (`report.attach_registry` and
`report.attached`), so one faulty copy loses only its own failures. A null registry read is the empty copy without
locking. Owners outside captured membership are skipped. Registry entries follow the walk in registration order,
with their owner's correlation and registration time; the argument follows on the earliest root at report time.
Both are stamped `ATTACHED`; the argument keeps multiplicity and is not deduplicated against the registry.
What each scenario delivers is tabulated in [docs/outcome-matrix.md](docs/outcome-matrix.md), generated from this code.

### Tail, not head

Because the whole tree is buffered in-process, kotrace decides reporting **after** seeing the outcome, a
tail decision, made for free by the buffer it already keeps. It never has to sample blind at the source the
way a streaming SDK does. The cost is holding one flow's spans in RAM until it ends; the ephemeral,
one-trace `SpanCollector` (§3) keeps that bounded.

### Configuration is immutable, var-free

`TraceConfig(adapters)` is an immutable object holding the consumer's sinks. `liveAdapters`/`reportAdapters`
are partitioned once at construction, so the hot path reads a precomputed list. **Which configuration a path uses**
is resolved once, at the fan-out site (ADR-010): a per-flow override if there is one, else the process-wide `Kotrace`
configuration (§3). What locates the override depends on what is emitted (ADR-047):

| Fan-out | Override |
|---|---|
| an event on a span | the one the span **opened under**, whatever thread emits and whatever was overlaid since |
| a span-less emit | the thread's |
| `reportTrace` | the thread's, else the one the collector's first span opened under |

A span opens under the override in its coroutine's context, else the thread's (a `runBlocking` nested in the flow has an
empty context of its own); `startSpan` takes the thread's, else its parent's. So an overlay made inside an open span
governs the spans opened under it and never that span. It is no privacy boundary: the auto-root's report carries the
whole tree to the root's adapters, whose policies decide what they see.

Configuration is static, process-wide data, so its home is the install-once global; only per-flow state (the collector,
the current span, the scope) is genuinely contextual. There is **no capture gate** (ADR-002):
the event verbs store unconditionally and filtering happens once, per adapter, at fan-out (`policy.accepts`
in `emit` live, `viewOf` at report). Registering a DEBUG-wanting adapter is still the only step needed to
surface DEBUG: it decides delivery, not storage. A rejected event never resolves its lazy message: `emit`
filters *before* building the record, and `viewOf` maps only accepted entries, so a message builds only
when some adapter accepts it. The `ExceptionEvent`, like every event, is appended unconditionally, so a
layer-filtered span still reports its birthplace crash, and a live adapter sees the crash the moment it is
thrown, not only at fan-out.

---

## 5. Capture

**Opening spans.** `span(name, traits) { }` opens a child (suspend, closes on return); `startSpan(name,
traits)` does the same for non-suspend code off the coroutine frame (closed with `Span.end()`). Both
mint the span through one private `createSpan(parent, …)`, the parent resolved from the coroutine context
(`span`), or for `startSpan` passed in, defaulting to the `currentThreadSpan()` mirror (a `TraceHandoff`'s
captured parent off the coroutine's thread, ADR-023). `startSpan`/`end` are the non-suspend bridge,
gated behind the `@NonSuspendTracingBridge` opt-in (`ERROR`) because, unlike `span`, they do not install
the span into the coroutine context, so a nested suspend `span` would misparent; the OkHttp bridge opts in
at its one legitimate site (ADR-003). The `traits` a span is opened with are its fixed filter
dimensions (§2, ADR-001); kotrace ships the mechanism and names no layers; a consumer folds its own layer
vocabulary in at the call site (or, like Camailux, behind its own thin wrappers).

**Timeline event verbs are extensions on `Span`** (`Span.log`, `Span.addNamed`, `Span.addException`): one
uniform shape; there is no ambient no-receiver form. The caller resolves the span with a getter and calls
the verb on it. Every verb stores its event unconditionally: there is no capture gate (§4, ADR-002); the
log message lambda is still not built for an event no adapter accepts, because `emit`/`viewOf` resolve it
only at fan-out, so a filtered log costs nothing to build.

| Getter | For | Reads |
|---|---|---|
| `suspend currentSpan()` | a suspend caller | `coroutineContext[SpanContext]` (source of truth) |
| `currentThreadSpan()` | non-suspend code on the coroutine's thread (OkHttp/Room bridge) | the ThreadLocal mirror |
| a span **held directly** | a bridge that carries the span across a thread boundary | nothing (already in hand) |

So a suspend caller writes `currentSpan()?.log(attributes) { }`; a non-suspend bridge writes
`currentThreadSpan()?.log { }` or `heldSpan.log { }`. `addException` is the same shape (see §8).

kotrace stays generic: `addNamed` names no "analytics": the meaning (consent, destination) lives in the
consumer's `LiveAdapter`. To surface one safe field from a sensitive body, log it as a **separate
non-sensitive** `LogEvent`/`NamedEvent` at the layer that parsed it, never by un-marking the body.

---

## 6. The wire: `traceparent`

`Span.toTraceparent()` renders the W3C `00-<trace_id>-<span_id>-<flags>` header. This is the cross-process
boundary: a client span emits it, a backend continues the **same** `traceId`, and the two stitch with no
shared SDK. `TraceRecord.toJson()` renders a one-line snake_case record for a JSON log pipeline (ELK/Loki)
to ingest `trace_id`/`span_id` as queryable fields, with the event's `attributes` and the span's
`span_attributes` nested under their own objects (ADR-004/032) and any cross-trace **`links`** as a nested
`[{"trace_id":…,"attributes":{…}}]` array (ADR-009, omitted when empty): the machine, PII-safe counterpart to
the unredacted, `@UnredactedTraceRead`-gated `renderTree` (ADR-008). A delivered record's JSON holds only the
attributes its adapter accepted (ADR-039). The keys are kotrace's own, not a vendor schema such as the Elastic Common
Schema, and a line carries no timestamp, since `atNanos` is no wall-clock time: the pipeline renames keys and stamps
the time at ingest. An adapter that needs another shape builds it from the record's public fields.

---

## 7. Integrations (separate modules)

The core is pure Kotlin (`kotlinx-coroutines` only), a multiplatform library for the JVM and iOS whose platform needs are
one internal file of `expect` declarations, `internal/Platform.kt` (ADR-048). `kotrace-ktor-client` runs on the
same targets; the other integrations are for the JVM or Android. Each ships as an opt-in module, so a consumer drags no
library it does not use:

- **`kotrace-okhttp`**: `TracingCallFactory` captures the flow's trace context at `newCall` **on the coroutine
  thread** (where `currentThreadSpan()`/`currentThreadCollector()`/`currentThreadConfig()` still resolve) as a
  `TraceHandoff` and tags it on the request; `TracingInterceptor` reads the tag **on OkHttp's thread**, opens the
  HTTP span **per execution** from it (a clone or retry gets its own span), writes `traceparent`, and reflects
  status/body back to the flow's adapters, opening the span under the captured configuration override (ADR-023/047). The split exists because
  the interceptor cannot see the coroutine context; the tag is the bridge, and it carries the whole context, not
  only the parent span. `Request.traceHandoff()` exposes that capture read-only, so work OkHttp runs for the call off
  the coroutine (an `Authenticator`) starts a coroutine in `TraceHandoff.asCoroutineContext()` and joins the caller's
  trace (ADR-046). Instrumentation never alters the call's response or exception; a fault it contains reaches
  the `FaultHook` as `FaultPhase.HTTP`, and only an armed strict check fails the call (ADR-035). Captured bodies are
  logged as **`sensitive`** events, bounded to `bodyLimit` bytes; a response body is copied as the caller reads
  it (tee-on-read, never read ahead), and streaming and one-shot bodies are omitted (ADR-024).
- **`kotrace-ktor-client`**: the `HttpClientTracing` plugin for a Ktor client (ADR-049). A Ktor plugin is suspend code
  in the caller's coroutine, so it calls `span { }` directly and needs no handoff. It intercepts the **send pipeline**,
  which runs once per request sent, so a retry, a redirect hop and a token refresh each get their own span and
  `traceparent` whatever the install order. It acts only inside a trace: an auto-root here would report a sink's own
  upload through the same client, which the sink would upload again. The block returns a failure as a value, so the span
  can record a timeout that Ktor disguised as a cancellation while the plugin rethrows the original (ADR-020).
- **`kotrace-room`**: logs each query's SQL template (never the bound arguments) onto the active span, resolved
  via the `currentThreadSpan()` ThreadLocal on Room's query thread. The span gets there through Room's query
  executor, which `tracing()` wraps so each task runs under `TraceHandoff.withCapturedContext` of the thread that
  submitted it: Room 2.6 launches a suspend read outside the caller's coroutine (ADR-043). Room keeps one query
  callback and one query executor, so an app's own are passed as `delegate` and `queryExecutor` and still run
  (ADR-028/043); a fault in logging or in the capture reaches the `FaultHook` as `FaultPhase.DATABASE` and never
  fails the query (ADR-035).
- **Writing an integration** (an HTTP client, a database driver): every telemetry step goes through `runIsolated`
  (`@KotraceIntegrationApi`, ADR-035), the rule the core itself follows: a fault is told to the hook with the
  integration's `FaultPhase` and a `faultMessage`, and the traced call's own result or exception is never
  replaced.

---

## 8. The exception as a timeline `ExceptionEvent`

The exception is a span **timeline event** (`ExceptionEvent` on `Span.events`, `TraceException.kt`), not a
`Span.error` field, recorded by `span`'s catch and reconciled at read; dedup comes from the tree's topology at
read time, not from overwriting a field:

1. **Always recorded, and live as it is thrown.** `addException` appends unconditionally: like every event
   verb, it has no capture gate (ADR-002), so a level or layer filter never drops a crash. It also emits
   to live adapters, so a debug watch sees the throwable the moment it unwinds: awareness, distinct from the
   crash verdict.
2. **Paired with `status`.** `status` *is* a field (it propagates, §3); the catch sets it alongside appending
   the `ExceptionEvent`, so the two describe the same span outcome together.
3. **One per failure at report, deduped by lineage.** The same throwable is re-recorded up the whole failing
   path; at the report every copy is stamped, `BIRTHPLACE` at the deepest span carrying its lineage key and
   `PROPAGATED` above it (ADR-015/019), and a default adapter keeps only the birthplace. Live does **not**
   dedup: it shows the full climb (deepest first), the propagation trail as it happens.

Consequence: a **handled** exception (caught at the repository, returned as a value) both surfaces **live**
as it climbs (a WARN-level awareness line in a debug watch) and rides the trace-end report as an
`ExceptionRecord`, deduped to its birthplace, which a crash sink gates on trace status itself. Live is awareness; report is the
verdict. A non-throwable structured error stays a `Span.log` breadcrumb (§ carrier exception).

---

## 9. Versus OpenTelemetry

kotrace is roughly a **subset of OpenTelemetry gauged for one purpose**, plus one thing OpenTelemetry lacks (a PII
gate in the model, per adapter). Same words, different scope.

| Concept | OpenTelemetry | kotrace |
|---|---|---|
| Span identity | separate `SpanContext` (traceId+spanId+flags+tracestate), serialized | fields on `Span`; `traceparent` on the wire |
| Span event | `Span Event` (`addEvent`, no severity) | `SpanEvent`: a span-event ⨝ log hybrid; severity is a consumer attribute (`level`), never built in (ADR-002) |
| Logs | a **separate Logs signal** (LogRecord, bridges Log4j/SLF4J, standalone) | **none**: a log *is* a span event; outside a span, `emitLog` goes live only |
| "Event" (named) | a `LogRecord` with `event.name` (event ⊂ log) | `NamedEvent` (a kind of `SpanEvent`) |
| Exception | a Span Event (`recordException`, serialized attrs) | an `ExceptionEvent` on `Span.events` (live `Throwable`, §8) |
| Sampling | **head** sampler at the root (blind to outcome) | **tail**: buffer, decide at end |
| Span export | a `SpanProcessor` per span end, then an exporter | a `SpanRecord` per span in the report, behind `acceptsSpanRecords`, tail-selected by status (ADR-044) |
| PII | scrubbed by a collector processor, outside the app | **in the model**, per adapter, fail-closed at fan-out: a `sensitive` flag on a log message, and an attribute allowlist (`acceptsAttribute`, ADR-039) |
| Cross-process | full context + resource + links | `traceparent` only |

OpenTelemetry **separates** Span Events from the Logs signal because logs pre-exist everywhere, happen with or without
a span, at different volume/sampling, from existing frameworks, consumed by different backends. kotrace
**unifies** them: a `SpanEvent` fanned out as a trace-correlated record, because it handles breadcrumbs in an
operation; the standalone case is only a live, span-less emit, never a stored log signal.

The exception choice is the sharpest contrast and follows from the goal: OpenTelemetry exports to a wire, so an
exception must serialize into event attributes; kotrace reports on-device to a crash reporter, so its
`ExceptionEvent` keeps the live `Throwable`.

---

## 10. Consumer boundary (how a host wires it)

**The surface.** The `span` verb and the event verbs (`log` / `addNamed` / `addException`, and the span-less
`emit*`), `withScope`, the `TraceAdapter` / `TracePolicy` interfaces, `Kotrace.install` / `TraceConfig`,
`Kotrace.installFaultHook`, and `reportTrace`. [docs/writing-adapters.md](docs/writing-adapters.md) is the
adapter author's guide to the second half.

**The common host writes only `span { }`.** A top-level one auto-roots and reports at its outcome (ADR-013), so the
report boundary needs no explicit `reportTrace`. `reportTrace`, and a hand-seeded `SpanCollector`, stay for
genuinely bespoke boundaries.

**A failure-as-value host** (one whose domain failures are *returned*, not thrown) installs a process-wide
`returnVerdictClassifier` (ADR-018/020). On **every** span it maps a returned value to a `ReturnVerdict`:

- `Success`;
- `Failure(throwable)`: span `ERROR` plus the canonical exception lineage;
- `Failure(null)`: span `ERROR`, no synthetic event or record. Without another event the adapter sees
  `onReport(ERROR, emptySequence())`. An adapter that accepts span records still receives the span, `ERROR`, with
  its identity and timing (ADR-044); backlog D03 covers a safe symbolic reason.

It is overridable per call (`span(returnVerdictClassifier = …) { }`), including a local opt-out
`{ ReturnVerdict.Success }`.

**The auto-root's verdict.** A **thrown** escape is decided first, and nothing else is consulted: `CANCELLED` when
it is a `CancellationException` and the root's coroutine is itself cancelled, otherwise `ERROR` (ADR-022). The
report is delivered and the throwable rethrown; `returnedOutcome` is never invoked. A **normal return** is decided
by precedence:

1. an explicit `span(returnedOutcome = …) { }` (ADR-016) wins, over the classifier too: it remaps a status, forces
   `OK`, or passes trace-level failures as `attached`. A wrapper that may nest instead calls `attachException`
   inside its block, without passing those same failures through `TraceOutcome.attached` (ADR-045);
2. else a classified failure: `CANCELLED` when its throwable is a `CancellationException` and the root's coroutine
   is itself cancelled (the same test as a thrown one, ADR-022; a returned timeout is `ERROR`), otherwise `ERROR`;
3. else `OK`.

**Cancellation versus failure (ADR-022).** A `CancellationException` means *cancellation* only while the running
coroutine is no longer active; one seen while it is still active (an inner `withTimeout` expiring, a cancelled
`Deferred` awaited) is a *failure*. A genuinely cancelled span is marked `CANCELLED` and records no exception
(ADR-044), so a failing sibling's cancelled neighbours never reach a crash sink as `JobCancellationException`
birthplaces, and a span exporter never shows them as failures.

**Faults.** An optional, process-wide `FaultHook` (`Kotrace.installFaultHook`, ADR-037) observes any fault
contained during fan-out (ADR-014), and any fault of kotrace's own while opening a span or reporting, which never
changes the traced outcome (ADR-034).

**The intended shape: kotrace is an implementation detail behind the adapter seam.** A host implements adapters
that bridge `TraceRecord` → its own sinks and never touches the `Span` tree. The reference consumer (Camailux) keeps
*all* kotrace naming inside one module: a `CrashAdapter` (records → crash reporter), an `AnalyticsAdapter`
(`NamedRecord` → analytics), a debug `LiveLogAdapter`, assembled behind a small facade; everything else in the app
names only vendor-neutral interfaces.

---

## 11. Invariants and known limitations

The rules below hold everywhere; the decisions that set them are cited. When one surprises a consumer, the
[troubleshooting](docs/troubleshooting.md) page lists it by symptom.

**Invariants.** Each is pinned by tests.

- **Tracing never changes the traced code's result.** `span { }` returns or throws exactly what its block would
  untraced, a fault of kotrace's own included; only an armed `strictWhenNotInstalled` throws on purpose
  (ADR-011/034).
- **An adapter's fault stays with that adapter.** It never reaches the traced code or another adapter; it reaches
  the process-wide `FaultHook` (ADR-014/037). A fatal error always propagates: `isJvmFatal` on the JVM,
  `OutOfMemoryError` on iOS (ADR-048).
- **One report per auto-root, covering every root of its collector** (ADR-013/026).
- **Delivery is synchronous.** `onLive` runs on the logging thread, `onReport` on the trace-ending thread; an emit
  from inside a live fan-out is stored, not fanned out again (ADR-025).
- **Fail-closed by default.** An adapter receives no sensitive log and no attribute it has not accepted
  (ADR-039).
- **`acceptsSpan` reads `traits` only**, which are fixed when the span opens, so a filter never races a late
  `putAttribute` (ADR-001/032).
- **A span's events go to one configuration for its whole life:** the per-flow override it opened under, else the
  installed one, on any thread (ADR-047).
- **Memory is bounded per span and per collector.** A span keeps at most `maxEventsPerSpan` events, dropping the
  oldest named event first, else the oldest log, an exception only when nothing else is left (ADR-029/033). A
  collector holds at most 100 attached failures and 100 identities; refused identities are not retained (ADR-045).
- **A genuine cancellation records no exception** (ADR-022). A `CancellationException` thrown through a coroutine
  that is still active (an inner `withTimeout`, an awaited `Deferred` cancelled elsewhere) is a failure and is
  recorded, and `addException` records whatever it is given.

**Known limitations.** Each is deliberate or logged as debt.

| Limitation | Consequence | Source |
|---|---|---|
| `returnedOutcome` runs only at an auto-root | a nested mapper is not read; a wrapper that may nest registers trace-level failures with `attachException` inside its block | ADR-016/017/045 |
| An attached failure is registered after the report's copy | it reaches no report already begun, only a later manual report | ADR-045, backlog D05 |
| A live record has no `origin` | a live sink cannot tell `addException` from a thrown failure without its own marker attribute | ADR-019/040 |
| `acceptsExplicitException = false` drops **every** `EXPLICIT` record from that adapter's report | an `addException` call the adapter did not ship live (one without its marker) is lost to it; only a single facade that marks every call makes the setting safe | ADR-040 |
| `addException(e)` and a thrown `e` are separate lineages | reporting and rethrowing the same throwable gives two records | ADR-041 (rejected) |
| A `TraceConfig` overlaid inside a trace moves live records only | the root's report still carries the overlaid spans to the root's adapters, and the overlay's receive no report; restrict an adapter with its policy | ADR-047 |
| On iOS a bare `emit*` sees no `withScope` and no overlay | it takes the fallback scope and the installed adapters without an error; wrap it in `withMirroredContext { }` | ADR-047 |
| An exception's class name differs by target | `java.lang.IllegalStateException` on the JVM is `kotlin.IllegalStateException` on iOS, so a backend grouping by it sees two | ADR-048 |
| Links belong to the span that declares them | children, the parent and span-less records carry none | ADR-009, ADR-042 (rejected) |
| A live record snapshots the span's attributes | a value `putAttribute` stamps later reaches the report only | ADR-001/032 |
| The report is delivered for every status | each sink gates on `status` itself | ADR-013 |
| A returned failure is classified only when bound to `T` | a result discarded in a `Unit` position is never a failure | ADR-018/020 |
| A Ktor call outside any span is not traced | no span and no header, even with a live adapter installed; wrap it in `span { }` | ADR-049 |
| Ktor sends an `sse { }` and a `webSocketSession()` request from the client's own scope | the plugin cannot see the caller's trace: no span, and a `traceparent` only if the caller sets it | ADR-049 |
| `tracing()` sets Room's query executor | a `setQueryExecutor` after it replaces kotrace's, and suspend reads on Room 2.6 log nothing; an app passes its executor as `queryExecutor` | ADR-043 |
| No persistence | an in-flight trace is lost on process death | backlog D02 |
| Span records are report-only, frozen when the report begins | a span still open then has no end, and its later end reaches no adapter; nothing ships before the root ends | ADR-044, backlog D05 |
| A span record carries no kind, and a link no span id | a span export maps every span to one kind and cannot convert links faithfully | backlog D06, D07 |
| Every time is monotonic | a span exporter converts to Unix time with an anchor of its own, an approximation | ADR-044, backlog D08 |
| A value-only failure has no reason | `Failure(null)` reports `ERROR`; a span exporter sees the span, never a symbol to group on | backlog D03 |

