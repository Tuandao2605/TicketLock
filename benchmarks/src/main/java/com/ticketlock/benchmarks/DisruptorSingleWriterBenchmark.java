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
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.infra.ThreadParams;

import java.util.concurrent.TimeUnit;

/** Round-trip benchmark with multiple JMH producer threads and one Disruptor writer. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public class DisruptorSingleWriterBenchmark {
    @Param({"1", "4"}) public int groupSize;
    @Param({"1024"}) public int ringCapacity;
    @Param({"32768"}) public int seatsPerShow;

    private DisruptorSeatEngine engine;

    @Setup(Level.Trial)
    public void startEngine() {
        engine = new DisruptorSeatEngine(1, seatsPerShow, ringCapacity, null);
    }

    @TearDown(Level.Trial)
    public void stopEngine() {
        engine.close();
    }

    @Benchmark
    public boolean holdAndRelease(ThreadWorkload worker) throws Exception {
        DisruptorSeatEngine.Submission holdSubmission = engine.hold(0, worker.seats);
        worker.queueFull += holdSubmission.status() == DisruptorSeatEngine.SubmissionStatus.QUEUE_FULL ? 1 : 0;
        if (!holdSubmission.accepted()) return false;

        DisruptorSeatEngine.CommandResult held = holdSubmission.response().get(5, TimeUnit.SECONDS);
        if (held.status() == DisruptorSeatEngine.ResultStatus.CONFLICT) {
            worker.groupConflicts++;
            return false;
        }
        if (held.status() != DisruptorSeatEngine.ResultStatus.HELD) {
            throw new IllegalStateException("unexpected hold result: " + held.status());
        }

        DisruptorSeatEngine.Submission releaseSubmission = engine.release(0, held.token());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (!releaseSubmission.accepted() && System.nanoTime() < deadline) {
            worker.queueFull++;
            Thread.yield();
            releaseSubmission = engine.release(0, held.token());
        }
        if (!releaseSubmission.accepted()) {
            throw new IllegalStateException("could not enqueue cleanup release before deadline");
        }
        DisruptorSeatEngine.CommandResult released = releaseSubmission.response().get(5, TimeUnit.SECONDS);
        if (released.status() != DisruptorSeatEngine.ResultStatus.RELEASED) {
            throw new IllegalStateException("unexpected release result: " + released.status());
        }
        worker.completedGroups++;
        return true;
    }

    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class ThreadWorkload {
        public long queueFull;
        public long groupConflicts;
        public long completedGroups;
        private int[] seats;

        @Setup(Level.Trial)
        public void selectSeats(DisruptorSingleWriterBenchmark config, ThreadParams threadParams) {
            int first = Math.multiplyExact(threadParams.getThreadIndex(), config.groupSize);
            if (first + config.groupSize > config.seatsPerShow) {
                throw new IllegalArgumentException("seatsPerShow must cover groupSize * JMH thread count");
            }
            seats = new int[config.groupSize];
            for (int i = 0; i < seats.length; i++) seats[i] = first + i;
        }

        @Setup(Level.Iteration)
        public void resetCounters() {
            queueFull = 0;
            groupConflicts = 0;
            completedGroups = 0;
        }
    }
}
