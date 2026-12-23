# ADR-048: The core is a Kotlin Multiplatform library for the JVM and iOS

- **Date:** 2026-12-23
- **Status:** Accepted (implemented, unreleased: 0.10.0)
- **Affects:**
  - the core's build, source layout and published artifacts; `kotrace-okhttp` and `kotrace-room` stay as they are;
  - the public `expect interface ThreadMirrorElement<S>` of ADR-047;
  - `src/samples`, `kotrace.conventions`, the BOM and the ABI dumps.

  On the JVM no declaration changes: `api/kotrace.api` is identical.
- **Builds on:** [ADR-047](adr-047-trace-context-without-a-thread-mirror.md) (what is common and what is JVM-only).
- **Amends:** [ADR-007](adr-007-dokka-and-compiled-kdoc-samples.md) (where samples compile),
  [ADR-027](adr-027-consumer-dependency-baseline.md) (the baseline has a native side).

## Context

ADR-047 settled how a trace travels without a thread mirror, and left the split itself to the port, along with four
questions: the clock, an exception's class name on the wire, the fatal-error rule off the JVM, and the consumer
baseline for native artifacts. This decision makes the split and answers them as narrowly as it can.

## Decision

### Targets and artifacts

- **Targets: `jvm`, `iosArm64`, `iosSimulatorArm64`.** Another Apple target needs one line, since the platform code is
  in `appleMain`. The Intel simulator (`iosX64`) is left out until someone needs it.
- **Coordinates stay `dev.kotrace:kotrace`.** Gradle reads the module metadata there and picks the artifact: `kotrace-jvm`
  for a JVM or Android module, `kotrace-iosarm64` and `kotrace-iossimulatorarm64` for iOS. No Gradle consumer edits its
  build. **Maven reads no Gradle metadata, so a Maven consumer names `kotrace-jvm`**, which the BOM lists too.

### Source layout

- `commonMain` holds everything ADR-047 calls common. `jvmMain` holds the four `currentThread*` readers, `startSpan`,
  `Span.end`, `TraceHandoff` and `isJvmFatal`. A JVM file that shares a class with a common one names it with
  `@file:JvmName`, and an `expect` function keeps the common file from generating that class.
- **What the core needs from a platform is one internal file of `expect` declarations,** `internal/Platform.kt`: a clock,
  random bytes, a per-thread slot, a lock, concurrent and read-only collections, identity collections, and the three
  exception questions below. The JVM side uses the same `java.util` classes as before the split.
- **iOS locks with `NSLock`, never a spin lock.** A thread spinning at a higher priority than the lock's holder can
  keep it from ever running. The lock is not reentrant, so a locked block takes no lock it already holds. Attributes and
  a collector's spans are copy-on-write there.
- **Samples compile with `jvmMain`.** A package can be kept out of a jar but not out of a native library. Samples of the
  JVM-only bridge have their own root, `src/samplesJvm`, because Dokka gives each root to one source set.

### What differs on iOS

| | JVM | iOS |
|---|---|---|
| Clock | `System.nanoTime()` | `TimeSource.Monotonic`, from an origin taken at first use |
| Class name in `toJson` | `java.lang.IllegalStateException` | `kotlin.IllegalStateException`; the simple name of a local class |
| Errors never contained | `isJvmFatal`: virtual machine errors, `ThreadDeath`, linkage errors | `OutOfMemoryError`, the only one of them it has |
| Stacktrace-recovery copies (ADR-015) | recognized | never made by coroutines there |

- **`isJvmFatal` stays JVM-only and keeps its name.** Common code uses an internal `isFatal`. An adapter written in
  common code has no public equivalent yet; it does not need one to be isolated, since the core does that.
- **No wall clock is added.** Every time is still monotonic and comparable within one process only, so backlog D08
  stands.

### The native baseline is the compiler that builds kotrace

**An iOS consumer needs Kotlin 2.4 or later.** The JVM floor of ADR-027 comes from `languageVersion`, which sets the
class metadata. It does not set a native library's ABI version, and the 2.4.10 compiler has no option to lower that.
Raising the compiler in the catalog therefore raises the iOS floor: it is a compatibility decision, not maintenance.

## Evidence

- The 348 core tests that existed before the split pass with their assertions unchanged; one test reads
  its source from a new path. So do those of `kotrace-okhttp`, `kotrace-room`, Room 2.8 and the benchmarks' preflight.
- 13 new tests in `commonTest` run on the JVM and on the iOS simulator with the real coroutines library. They cover what
  ADR-047 had not tried: overrides and scopes across dispatchers, and parallel children writing to one span.
- Throwaway builds consumed the published artifacts from a Maven directory: a JVM application through the BOM, an
  Android library through `kotrace-room` and `kotrace-okhttp`, and a multiplatform module with shared code.
- The 2.4.21 native compiler reads the iOS library. The 2.2.20 one refuses it: "can consume libraries having ABI
  version <= '2.2.0'".
- **Not tried:** a physical iPhone (`iosArm64` is compiled, not run), a Swift caller, and speed or memory on iOS.

## Options considered

- **A separate `kotrace-core` artifact, with `kotrace` left as a JVM library: rejected.** It would keep Maven consumers
  unaffected, but gives common code and JVM code two names for one library, and every integration a choice between them.
- **Build the native artifacts with an older compiler to lower the iOS floor: rejected.** The build would need two Kotlin
  versions for a floor no consumer has asked for.
- **`kotlinx-atomicfu` for locks and atomics: rejected.** It adds a direct dependency. The standard library's common
  atomics compile to `java.util.concurrent` ones on the JVM. They are experimental, so a compiler upgrade may need a
  change here, never in a consumer's code.
- **Android as a target of its own: rejected.** The core calls no Android API, and the JVM artifact serves Android.

## Consequences

- The iOS tests run only on macOS with Xcode, and Gradle skips them elsewhere. Release from there, or the iOS artifacts
  ship untested.
- The iOS ABI is gated like the JVM one, in `api/kotrace.klib.api`.
- Each span holds one more small object on the JVM, the lock of its timeline.
- A common test cannot use a backquoted name with punctuation, and runs on every target.
- OkHttp and Room stay JVM and Android only. Tracing HTTP on iOS waits for a Ktor integration.

---

[← All decisions](../DECISIONS.md)
