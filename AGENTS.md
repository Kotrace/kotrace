# Agent Instructions

This repository is a Kotlin Multiplatform tracing library for the JVM, Android and iOS. Use this file as the repository-local setup for Codex and other coding agents.

## Language

- Match the user's language. Reply in Vietnamese when the user writes in Vietnamese; reply in English when the user writes in English.

## Project Map

- Root project `dev.kotrace:kotrace`: the core tracer, Kotlin Multiplatform for the JVM and iOS (ADR-048). Source sets:
  `src/commonMain` (almost everything), `src/jvmMain` (the `currentThread*` readers, `startSpan`/`end`, `TraceHandoff`,
  `isJvmFatal`), `src/appleMain`; what the core needs from a platform is `internal/Platform.kt`, one file of `expect`s.
  A public top-level function added to `jvmMain` beside a common file of the same name keeps that file's class through
  `@file:JvmName`, and the common file then holds no other top-level function with a body (ADR-047).
- Core packages, one per concern (ADR-031); the directory is the package, under each source set's `kotlin/dev/kotrace/`:
  - root `dev.kotrace`: `Trace.kt` (public `span {}` entry point), `Span.kt` with its `EventTimeline.kt` (the
    bounded copy-on-write event timeline), the context elements
    (`SpanContext.kt`, `SpanCollector.kt`, and `ScopeContext.kt` with `withScope`), `ThreadMirror.kt` (the
    thread mirror all four context elements share, `TraceConfig` included), `MirroredContext.kt` (`withMirroredContext`), `Kotrace.kt` and `TraceConfig.kt` (configuration
    install and resolution), statuses and outcomes;
  - `event/`: events, records, the event verbs, span-less emits, `toJson`;
  - `adapter/`: `TraceAdapter.kt`, `TracePolicy.kt`, `FaultHook.kt` (the sink contract);
  - `report/`: `Report.kt` (`reportTrace`), `TraceTreeIndex.kt`, `TraceFormat.kt` (`renderTree`);
  - `bridge/`: what an integration builds on: the opt-in non-suspend bridge (`startSpan`/`end`, `TraceHandoff`) and
    `runIsolated`, the one fault-isolation rule the core and every integration use (`@KotraceIntegrationApi`, ADR-035);
  - `internal/`: `internal` helpers shared across packages (fault routing and the reentrancy guards, span creation,
    `threadFlag`).
  - Core tests in `src/jvmTest` mirror these packages; `src/commonTest` holds the contract every target keeps. A feature-local `internal` helper stays in its feature's package.
- `kotrace-okhttp`: OkHttp integration. Keep HTTP dependencies out of core.
- `kotrace-ktor-client`: Ktor client integration, Kotlin Multiplatform for the core's targets, all in `commonMain` (ADR-049).
- `ktor3-test`: unpublished; compiles `kotrace-ktor-client`'s tests with the newest Ktor 3, on the JVM and iOS. Edit those tests in `kotrace-ktor-client`.
- `kotrace-room`: Android Room integration. Keep Android dependencies out of core and OkHttp.
- `kotrace-bom`: Maven BOM.
- `build-logic`: build-only Gradle plugins, never published: the release guard (`kotrace.release-guard`) and its TestKit tests, which the root `check` runs, the Android ABI gate (`kotrace.android-abi`), and `kotrace.conventions`, the settings every published module shares (Java 11 bytecode and API, the consumer baseline, the ABI gate, the opt-ins, Dokka, the POM).
- `demo`: runnable showcase only; do not treat it as a published artifact.
- `room28-test`: unpublished; compiles `kotrace-room`'s real-database tests (`kotrace-room/src/testDatabase`) with Room 2.8 and its compiler, since a Room 2.8 app runs code its own compiler generated. Edit those tests in `kotrace-room`.
- `decisions/` and `ARCHITECTURE.md`: source of truth for design rationale. Read the relevant ADR before changing behavior it covers.
- `docs/`: the adapter author's guide, the generated outcome matrix and troubleshooting by symptom. A behavior change updates the troubleshooting row and ARCHITECTURE §11 it moves.

## Build And Test

- Building needs JDK 17+ to launch Gradle 9.3 (the daemon runs on JetBrains JDK 21, auto-provisioned); published artifacts target Java 11.
- Run focused tests with Gradle where possible, for example `./gradlew jvmTest` for the core and `./gradlew iosSimulatorArm64Test` for its iOS side (macOS with Xcode).
- Run `./gradlew build` before finishing broad or cross-module changes.
- CI (`.github/workflows/build.yml`) runs `./gradlew build dokkaGenerate` on a GitHub-hosted macOS runner for every pull request and every push to `main`. The repository is public: never give it a self-hosted runner, since a pull request from anyone would run code there. CI never publishes.
- Run `./gradlew dokkaGenerate` when touching public KDoc or samples, because Dokka warnings are configured to fail (core and every integration).
- KDoc `@sample` targets live in `src/samples/kotlin`, or `src/samplesJvm/kotlin` for a JVM-only declaration, and compile with `jvmMain` (ADR-007/048). A KDoc link in `commonMain` cannot name a JVM-only declaration: write it in backticks. Keep every sample `internal`; the package is excluded from the jars and the API documentation.
- Kotlin snippets in the README and `docs/writing-adapters.md` are compiled: edit the `// README snippet:` region in the module's `ReadmeSnippets.kt` together with the document's block; `ReadmeSnippetsTest` fails on drift.
- `docs/outcome-matrix.md` is generated by `OutcomeMatrixTest`. A behavior change that moves a cell fails it: regenerate with `KOTRACE_UPDATE_DOCS=1 ./gradlew :jvmTest --tests '*OutcomeMatrixTest' --rerun` and keep the table's diff in the commit. Add a row for a new exception or outcome path.
- `check` runs `checkKotlinAbi` for every published module against the committed `api/*.api` dumps. A deliberate public API change needs `./gradlew updateKotlinAbi` plus the dump in the same commit; a binary break needs a version bump in `gradle.properties` (publishing refuses a version already tagged or published from another commit) and an entry in `CHANGELOG.md`. A multiplatform module (the core, `kotrace-ktor-client`) has two dumps, for the core `api/kotrace.api` for the JVM and `api/kotrace.klib.api` for iOS. Every module but one uses KGP's `abiValidation()`; `kotrace-room` uses `kotrace.android-abi`, because `abiValidation()` dumps nothing on AGP 9's built-in Kotlin.
- `check` also runs `:kotrace-okhttp:testOkHttp5` (the same tests on an OkHttp 5 runtime, ADR-027), `:room28-test`'s tests (the real-database tests on Room 2.8), `:ktor3-test`'s tests (the Ktor client tests on the newest Ktor 3, ADR-049), `checkAndroidApi` on the JVM modules (no Java API newer than Android's `androidMinSdk`, read from the compile SDK's `api-versions.xml`, ADR-027), and the `build-logic` tests. Those start throwaway Gradle builds and need `git` on the PATH.
- An Android SDK with the compile SDK platform is needed: `kotrace-room` builds against it, and `checkAndroidApi` reads its `api-versions.xml`. Both find it through `sdk.dir` in `local.properties` or `ANDROID_HOME`. No secrets are needed.

## Coding Constraints

- Preserve the module split: core must stay pure Kotlin plus coroutines, with no `java.*` in `commonMain`; OkHttp, Ktor and Android/Room dependencies belong only in their modules.
- The catalog versions of published dependencies (`kotlinxCoroutines`, `okhttp`, `ktor`), `room` (compile-only), `androidMinSdk` and `kotlinBaseline`/`kotlinStdlibBaseline` are consumer floors (ADR-027), not "latest". Do not bump them as routine maintenance; raising one is a compatibility decision. Raising the Kotlin compiler (`kotlin`) raises the floor of an iOS consumer (ADR-048).
- Instrumentation observes and rethrows; it must not swallow user exceptions.
- `renderTree()` is an unredacted human debug read. Keep `@UnredactedTraceRead` opt-in boundaries intact and never route unredacted output to sinks.
- Trace wire fields use snake_case JSON and W3C `traceparent`; keep wire-format changes deliberate and documented.
- Prefer tests that double as usage examples. Public behavior changes should update tests and, when needed, README/ADR documentation.

## Git And Auth

- Do not append `Co-Authored-By`, `Generated with Codex`, or similar AI attribution trailers to commit messages or PR bodies unless the user explicitly asks.
- The existing Claude setup only allowed `gh auth *`. In Codex, treat GitHub auth as task-specific: check `gh auth status` first, and run `gh auth ...` only when the user request genuinely requires it.
- Do not revert or discard user changes unless the user explicitly asks.

## Tooling Habits

- Use `rg`/`rg --files` for searches.
- Keep edits scoped to the requested behavior and the repository's existing Gradle/Kotlin style.
- Do not edit generated build outputs under `build/`, `.gradle/`, `.kotlin/`, `.idea/`, or `local.properties`.
