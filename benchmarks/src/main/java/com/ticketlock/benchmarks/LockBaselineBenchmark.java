package com.ticketlock.benchmarks;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.ThreadParams;

import java.util.concurrent.TimeUnit;

import static com.ticketlock.benchmarks.SeatWorkload.Distribution;

/** A measured operation includes target lookup plus one in-memory hold/release transition. */
@State(Scope.Benchmark)
public class LockBaselineBenchmark {
    @Param({"8"}) public int showCount;
    @Param({"5000"}) public int seatsPerShow;
    @Param({"100"}) public int hotPoolSeats;
    @Param({"17017"}) public long seed;
    @Param({"UNIFORM"}) public Distribution distribution;

    private LockBaseline engine;

    @Setup(Level.Trial)
    public void resetWorkload() {
        engine = new LockBaseline(showCount, seatsPerShow);
    }

    @Benchmark
    @org.openjdk.jmh.annotations.BenchmarkMode(org.openjdk.jmh.annotations.Mode.Throughput)
    @org.openjdk.jmh.annotations.OutputTimeUnit(TimeUnit.SECONDS)
    public boolean holdAndRelease(ThreadWorkload worker) {
        SeatWorkload.Target target = worker.next(distribution);
        return engine.holdAndRelease(target.show(), target.seat());
    }

    @State(Scope.Thread)
    public static class ThreadWorkload {
        private SeatWorkload workload;
        private LockBaselineBenchmark config;

        @Setup(Level.Trial)
        public void initialize(LockBaselineBenchmark config, ThreadParams threadParams) {
            this.config = config;
            this.workload = new SeatWorkload(config.seed, threadParams.getThreadIndex(),
                    config.showCount, config.seatsPerShow, config.hotPoolSeats);
        }

        SeatWorkload.Target next(Distribution distribution) {
            return workload.next(distribution);
        }
    }
}
