package dev.kotrace.benchmarks;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.TimeUnit;

/** What {@code HttpClientTracing} adds to one request answered in memory: the pairs differ only in {@code plugin}. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class KtorClientBenchmark {
    @Param({"false", "true"}) public boolean plugin;
    @Param({"NO_TRACE", "SPAN", "SPAN_LOG"}) public String context;
    private KtorSession session;

    @Setup(Level.Trial)
    public void open() {
        session = new KtorSession(plugin, context, "MEMORY");
    }

    @Benchmark
    public int request() {
        return session.call();
    }

    @TearDown(Level.Trial)
    public void close() {
        session.close();
    }
}
