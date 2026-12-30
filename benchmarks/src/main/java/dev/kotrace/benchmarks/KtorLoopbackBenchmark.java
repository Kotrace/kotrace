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

/** The same request over 127.0.0.1, for scale: the shortest network an application could have. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class KtorLoopbackBenchmark {
    @Param({"false", "true"}) public boolean plugin;
    private KtorSession session;

    @Setup(Level.Trial)
    public void open() {
        session = new KtorSession(plugin, "SPAN", "LOOPBACK");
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
