package com.ticketlock.benchmarks;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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
            System.out.printf("{\"status\":\"PASS\",\"bitmapChecks\":\"PASS\",\"seed\":%d,\"workers\":%d,\"operations\":%d,\"successful\":%d,\"heldAfterRun\":%d}%n",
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
