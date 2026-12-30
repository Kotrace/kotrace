# kotrace benchmark run: Ktor client plugin

- Run identifier: `20261230-ktor-client`.
- Purpose: the cost `HttpClientTracing` adds to one request (ADR-049).
- Commit: `debb19512767ddd0f6ae13bfd02a32ca7c2de072` (tag `v0.11.0`), plus the uncommitted benchmark and test changes that this run is
  committed with. The plugin and the core are those of 0.11.0.
- Started 2026-12-30T15:23:41Z, finished 2026-12-30T15:29:24Z, exit 0.
- Machine: Apple M1 Pro, on AC power, macOS 27.0.1 (26A434). Other applications were open; load average 6.1 at the
  start and 5.9 at the end.
- JVM: Oracle JDK 21.0.3, HotSpot `21.0.3+7-LTS-152`, G1, `-Xms1g -Xmx1g`.
- Kotlin compiler 2.4.10, kotlinx.coroutines 1.10.2, Ktor 3.2.1, JMH 1.37.
- Profile: AverageTime, one thread, 3 forks, 5 warm-up and 5 measurement iterations of 1 s, `-prof gc`.
- Integrity: 8 cases of 8, all scores finite, no failure in the log, sources unchanged from start to end.

An earlier run the same day (`first-run.json`, 15:19:58Z to 15:23:17Z) measured the six in-memory cases on the same
plugin. Its loopback cases failed: the client then ran on Ktor's CIO engine, which opens a connection for each request
and ran out of local ports. The loopback client now runs on OkHttp; the in-memory workload did not change.

## Source fingerprints (SHA-1)

| File | SHA-1 |
|---|---|
| `kotrace-ktor-client/src/commonMain/kotlin/dev/kotrace/ktor/client/HttpClientTracing.kt` | `3dea3bfebe827be333d9a5600162e8e689eb391a` |
| `src/commonMain/kotlin/dev/kotrace/Trace.kt` | `a1eafbe8d4cacd651c4be6d3ace42c0a93e7290e` |
| `src/commonMain/kotlin/dev/kotrace/Span.kt` | `cb2de6b103da95ed03c7faa80afd7bdc1a86b0a6` |
| `benchmarks/src/main/kotlin/dev/kotrace/benchmarks/KtorSupport.kt` | `61eb3d051bf53b7e10ddc5905b9880059c0c021c` |
| `benchmarks/src/main/java/dev/kotrace/benchmarks/KtorClientBenchmark.java` | `d8f8d7eb97a843e58f146ee49120356518418880` |
| `benchmarks/src/main/java/dev/kotrace/benchmarks/KtorLoopbackBenchmark.java` | `03d105d5f518770082f329b2bfac4e6870d3669e` |
| `gradle/libs.versions.toml` | `941b485848e2cdaa9ccd8b35ead80a986cde6837` |

## Commands

```sh
./gradlew :benchmarks:test
./gradlew :benchmarks:jmh "-PjmhArgs=.*Ktor.* -f 3 -wi 5 -i 5 -w 1s -r 1s -prof gc -rf json -rff <dir>/ktor.json -o <dir>/ktor.log"
```

Raw JSON and logs stay local: the repository ignores them.
