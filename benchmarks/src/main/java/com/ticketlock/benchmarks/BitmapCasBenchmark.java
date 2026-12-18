package com.ticketlock.benchmarks;

import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.ThreadParams;

import java.util.concurrent.TimeUnit;

/** Compares contention on one bitmap word with independent words; each operation pairs hold and release. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public class BitmapCasBenchmark {
    public enum Sharing { SAME_WORD, DIFFERENT_WORD }

    @Param({"SAME_WORD", "DIFFERENT_WORD"}) public Sharing sharing;
    @Param({"1"}) public int showCount;
    @Param({"32768"}) public int seatsPerShow;

    private BitmapCasEngine engine;

    @Setup(Level.Trial)
    public void resetWorkload() {
        engine = new BitmapCasEngine(showCount, seatsPerShow);
    }

    @Benchmark
    public boolean holdAndRelease(ThreadWorkload worker) {
        BitmapCasEngine.Attempt attempt = worker.attempt;
        engine.tryHold(worker.showIndex, worker.seatIndex, attempt);
        worker.casRetries += attempt.retries();
        BitmapCasEngine.Claim claim = attempt.claim();
        if (claim == null) {
            worker.rejectedHolds++;
            return false;
        }
        worker.successfulHolds++;
        if (!engine.release(claim, attempt)) {
            throw new IllegalStateException("fresh claim could not release its seat");
        }
        worker.casRetries += attempt.retries();
        return true;
    }

    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class ThreadWorkload {
        public long casRetries;
        public long successfulHolds;
        public long rejectedHolds;
        private final BitmapCasEngine.Attempt attempt = new BitmapCasEngine.Attempt();
        private int showIndex;
        private int seatIndex;

        @Setup(Level.Trial)
        public void chooseTarget(BitmapCasBenchmark config, ThreadParams threadParams) {
            int worker = threadParams.getThreadIndex();
            showIndex = 0;
            seatIndex = switch (config.sharing) {
                case SAME_WORD -> worker & (Long.SIZE - 1);
                case DIFFERENT_WORD -> Math.multiplyExact(worker, Long.SIZE);
            };
            if (showIndex >= config.showCount || seatIndex >= config.seatsPerShow) {
                throw new IllegalArgumentException("increase showCount/seatsPerShow for the requested JMH thread count");
            }
        }

        @Setup(Level.Iteration)
        public void resetCounters() {
            casRetries = 0;
            successfulHolds = 0;
            rejectedHolds = 0;
        }
    }
}
