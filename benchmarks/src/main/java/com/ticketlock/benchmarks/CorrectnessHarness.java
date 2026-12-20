package com.ticketlock.benchmarks;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.ticketlock.benchmarks.SeatWorkload.Distribution;

/** Standalone invariant check; this is deliberately not invoked from a JMH benchmark method. */
public final class CorrectnessHarness {
    private CorrectnessHarness() {}

    public static void main(String[] args) throws Exception {
        int workers = intArg(args, "--workers", Math.max(2, Runtime.getRuntime().availableProcessors()));
        int operationsPerWorker = intArg(args, "--operations-per-worker", 100_000);
        int shows = intArg(args, "--shows", 8);
        int seats = intArg(args, "--seats", 5_000);
        long seed = longArg(args, "--seed", 17_017L);
        if (workers < 1 || operationsPerWorker < 1 || shows < 1 || seats < 100) {
            throw new IllegalArgumentException("workers/operations/shows must be positive and seats >= 100");
        }

        checkDeterministicWorkload(seed, shows, seats);
        checkBitmapCas();
        checkDisruptor();
        LockBaseline baseline = new LockBaseline(shows, seats);
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Long>> runs = new ArrayList<>();
        try {
            for (int worker = 0; worker < workers; worker++) {
                final int workerIndex = worker;
                runs.add(pool.submit(() -> {
                    SeatWorkload workload = new SeatWorkload(seed, workerIndex, shows, seats, seats);
                    long successes = 0;
                    start.await();
                    for (int i = 0; i < operationsPerWorker; i++) {
                        SeatWorkload.Target target = workload.next(Distribution.UNIFORM);
                        if (baseline.holdAndRelease(target.show(), target.seat())) successes++;
                    }
                    return successes;
                }));
            }
            start.countDown();
            long successes = 0;
            for (Future<Long> run : runs) successes += run.get();
            long expected = (long) workers * operationsPerWorker;
            int heldAfterRun = baseline.heldSeatCount();
            if (successes != expected || heldAfterRun != 0) {
                throw new IllegalStateException("invariant failed: successes=" + successes
                        + ", expected=" + expected + ", heldAfterRun=" + heldAfterRun);
            }
            System.out.printf("{\"status\":\"PASS\",\"bitmapChecks\":\"PASS\",\"disruptorChecks\":\"PASS\",\"seed\":%d,\"workers\":%d,\"operations\":%d,\"successful\":%d,\"heldAfterRun\":%d}%n",
                    seed, workers, expected, successes, heldAfterRun);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void checkBitmapCas() throws Exception {
        BitmapCasEngine adjacent = new BitmapCasEngine(1, 128);
        BitmapCasEngine.Attempt first = new BitmapCasEngine.Attempt();
        BitmapCasEngine.Attempt second = new BitmapCasEngine.Attempt();
        adjacent.tryHold(0, 1, first);
        adjacent.tryHold(0, 2, second);
        require(first.claim() != null && second.claim() != null, "distinct seats in one word must both be claimable");
        require(adjacent.isHeld(0, 1) && adjacent.isHeld(0, 2), "neighboring seat bits were lost");
        require(adjacent.release(first.claim(), first), "first neighboring seat release failed");
        require(!adjacent.isHeld(0, 1) && adjacent.isHeld(0, 2), "release changed another seat bit");
        require(adjacent.release(second.claim(), second), "second neighboring seat release failed");

        BitmapCasEngine reuse = new BitmapCasEngine(1, 128);
        BitmapCasEngine.Attempt attempt = new BitmapCasEngine.Attempt();
        reuse.tryHold(0, 63, attempt);
        BitmapCasEngine.Claim oldClaim = attempt.claim();
        require(oldClaim != null, "initial claim failed");
        require(reuse.release(oldClaim, attempt), "initial release failed");
        reuse.tryHold(0, 63, attempt);
        BitmapCasEngine.Claim newClaim = attempt.claim();
        require(newClaim != null, "reused slot claim failed");
        require(newClaim != oldClaim && newClaim.version() > oldClaim.version(),
                "reused slot did not receive a new token identity and version");
        require(!reuse.release(oldClaim, attempt), "stale release was accepted");
        require(reuse.isHeld(0, 63), "stale release cleared the reused slot");
        require(reuse.release(newClaim, attempt), "current claim release failed");
        require(!reuse.isHeld(0, 63), "slot remained held after current release");

        checkSingleWinner();
    }

    private static void checkDisruptor() throws Exception {
        checkFailFastWhenRingIsFull();
        try (DisruptorSeatEngine engine = new DisruptorSeatEngine(1, 128, 64, null)) {
            int[] callerSeats = {1, 2};
            DisruptorSeatEngine.CommandResult held = await(engine.hold(0, callerSeats));
            callerSeats[0] = 99;
            require(held.status() == DisruptorSeatEngine.ResultStatus.HELD, "group hold failed");
            require(held.token().seats()[0] == 1 && held.token().seats()[1] == 2,
                    "producer mutation changed the published command/token");

            DisruptorSeatEngine.CommandResult conflict = await(engine.hold(0, 2, 3));
            require(conflict.status() == DisruptorSeatEngine.ResultStatus.CONFLICT,
                    "overlapping group should conflict");
            List<Integer> heldAfterConflict = await(engine.snapshot(0)).heldSeats();
            require(heldAfterConflict.equals(List.of(1, 2)),
                    "group conflict partially held a seat or changed writer state");
            try {
                heldAfterConflict.add(7);
                throw new IllegalStateException("snapshot was mutable");
            } catch (UnsupportedOperationException expected) {
                // Immutable snapshot contract.
            }

            require(await(engine.release(0, held.token())).status() == DisruptorSeatEngine.ResultStatus.RELEASED,
                    "valid group release failed");
            DisruptorSeatEngine.GroupToken replacement = await(engine.hold(0, 1)).token();
            require(await(engine.release(0, held.token())).status() == DisruptorSeatEngine.ResultStatus.STALE_RELEASE,
                    "stale group token released a reused seat");
            require(await(engine.snapshot(0)).heldSeats().equals(List.of(1)),
                    "stale release changed the replacement group's state");
            require(await(engine.release(0, replacement)).status() == DisruptorSeatEngine.ResultStatus.RELEASED,
                    "replacement release failed");

            try {
                engine.failForHarness(0).response().get(5, TimeUnit.SECONDS);
                throw new IllegalStateException("injected handler exception was not returned to producer");
            } catch (java.util.concurrent.ExecutionException expected) {
                require(expected.getCause().getMessage().contains("injected ADV-019"),
                        "handler exception was not surfaced to the producer");
            }
            require(engine.failureCount(0) == 1 && engine.lastFailure(0) != null,
                    "handler failure was not recorded");
            DisruptorSeatEngine.GroupToken afterFailure = await(engine.hold(0, 4)).token();
            require(await(engine.release(0, afterFailure)).status() == DisruptorSeatEngine.ResultStatus.RELEASED,
                    "writer did not continue after a command exception");

            checkMultipleProducersAndSlotReuse(engine);
            require(await(engine.snapshot(0)).heldSeats().isEmpty(), "slot reuse left seats held");
        }
    }

    private static void checkFailFastWhenRingIsFull() throws Exception {
        CountDownLatch writerEntered = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        AtomicBoolean firstCommand = new AtomicBoolean(true);
        DisruptorSeatEngine.WriterGate gate = () -> {
            if (firstCommand.compareAndSet(true, false)) {
                writerEntered.countDown();
                if (!releaseWriter.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("writer gate timed out");
            }
        };
        try (DisruptorSeatEngine engine = new DisruptorSeatEngine(1, 8, 2,
                new DisruptorSeatEngine.WriterGate[]{gate})) {
            DisruptorSeatEngine.Submission first = engine.hold(0, 1);
            require(first.accepted(), "first command was not accepted");
            require(writerEntered.await(5, TimeUnit.SECONDS), "writer did not enter test gate");
            DisruptorSeatEngine.Submission second = engine.hold(0, 2);
            require(second.accepted(), "ring capacity should accept second command");
            DisruptorSeatEngine.Submission full = engine.hold(0, 3);
            require(full.status() == DisruptorSeatEngine.SubmissionStatus.QUEUE_FULL
                            && full.response().join().status() == DisruptorSeatEngine.ResultStatus.QUEUE_FULL,
                    "full ring did not fail fast with QUEUE_FULL");
            releaseWriter.countDown();
            require(await(first).status() == DisruptorSeatEngine.ResultStatus.HELD, "first queued command failed");
            require(await(second).status() == DisruptorSeatEngine.ResultStatus.HELD, "second queued command failed");
        } finally {
            releaseWriter.countDown();
        }
    }

    private static void checkMultipleProducersAndSlotReuse(DisruptorSeatEngine engine) throws Exception {
        int producers = 8;
        int iterations = 100;
        ExecutorService pool = Executors.newFixedThreadPool(producers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Long>> runs = new ArrayList<>();
        try {
            for (int producer = 0; producer < producers; producer++) {
                final int producerId = producer;
                runs.add(pool.submit(() -> {
                    start.await();
                    long completed = 0;
                    for (int i = 0; i < iterations; i++) {
                        int seat = producerId * 2;
                        DisruptorSeatEngine.CommandResult hold = await(engine.hold(0, seat, seat + 1));
                        if (hold.status() != DisruptorSeatEngine.ResultStatus.HELD) {
                            throw new IllegalStateException("producer group hold conflicted unexpectedly");
                        }
                        if (await(engine.release(0, hold.token())).status() != DisruptorSeatEngine.ResultStatus.RELEASED) {
                            throw new IllegalStateException("producer group release failed");
                        }
                        completed += 2;
                    }
                    return completed;
                }));
            }
            start.countDown();
            long operations = 0;
            for (Future<Long> run : runs) operations += run.get();
            require(operations == (long) producers * iterations * 2,
                    "multiple producers lost commands while ring slots wrapped");
        } finally {
            pool.shutdownNow();
        }
    }

    private static DisruptorSeatEngine.CommandResult await(DisruptorSeatEngine.Submission submission)
            throws Exception {
        if (!submission.accepted()) throw new IllegalStateException("unexpected queue result: " + submission.status());
        return submission.response().get(5, TimeUnit.SECONDS);
    }

    private static void checkSingleWinner() throws Exception {
        BitmapCasEngine engine = new BitmapCasEngine(1, 128);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch attempted = new CountDownLatch(2);
        List<Future<BitmapCasEngine.Claim>> claims = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                claims.add(pool.submit(() -> {
                    BitmapCasEngine.Attempt attempt = new BitmapCasEngine.Attempt();
                    start.await();
                    engine.tryHold(0, 64, attempt);
                    attempted.countDown();
                    attempted.await();
                    return attempt.claim();
                }));
            }
            start.countDown();
            int winners = 0;
            for (Future<BitmapCasEngine.Claim> future : claims) {
                BitmapCasEngine.Claim claim = future.get();
                if (claim != null) {
                    winners++;
                    require(engine.release(claim, new BitmapCasEngine.Attempt()), "winning claim release failed");
                }
            }
            require(winners == 1, "one seat had " + winners + " concurrent claimants");
            require(!engine.isHeld(0, 64), "contended seat remained held after winner release");
        } finally {
            pool.shutdownNow();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static void checkDeterministicWorkload(long seed, int shows, int seats) {
        for (Distribution distribution : Distribution.values()) {
            SeatWorkload first = new SeatWorkload(seed, 0, shows, seats, seats);
            SeatWorkload second = new SeatWorkload(seed, 0, shows, seats, seats);
            for (int i = 0; i < 10_000; i++) {
                SeatWorkload.Target a = first.next(distribution);
                SeatWorkload.Target b = second.next(distribution);
                if (!a.equals(b) || a.show() < 0 || a.show() >= shows
                        || a.seat() < 0 || a.seat() >= seats) {
                    throw new IllegalStateException("seeded workload is not repeatable or produced an invalid target");
                }
                if (distribution == Distribution.HOT_SEAT && a.seat() != 0) {
                    throw new IllegalStateException("hot-seat distribution escaped seat zero");
                }
                if (distribution == Distribution.HOT_100 && a.seat() >= Math.min(100, seats)) {
                    throw new IllegalStateException("hot-100 distribution escaped its pool");
                }
            }
        }
    }

    private static int intArg(String[] args, String name, int fallback) {
        return Math.toIntExact(longArg(args, name, fallback));
    }

    private static long longArg(String[] args, String name, long fallback) {
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals(name)) {
                if (i + 1 >= args.length) throw new IllegalArgumentException("missing value for " + name);
                return Long.parseLong(args[i + 1]);
            }
        }
        return fallback;
    }
}
