package com.ticketlock.benchmarks;

import java.util.SplittableRandom;

/** Deterministic, per-worker request selection; target generation is outside the lock. */
public final class SeatWorkload {
    public enum Distribution { HOT_SEAT, HOT_100, UNIFORM }

    private final SplittableRandom random;
    private final int showCount;
    private final int seatsPerShow;
    private final int hotPoolSeats;

    SeatWorkload(long seed, int workerIndex, int showCount, int seatsPerShow, int hotPoolSeats) {
        this.random = new SplittableRandom(mixSeed(seed, workerIndex));
        this.showCount = showCount;
        this.seatsPerShow = seatsPerShow;
        this.hotPoolSeats = hotPoolSeats;
    }

    Target next(Distribution distribution) {
        int show = random.nextInt(showCount);
        int seat = switch (distribution) {
            case HOT_SEAT -> 0;
            case HOT_100 -> random.nextInt(Math.min(100, hotPoolSeats));
            case UNIFORM -> random.nextInt(seatsPerShow);
        };
        return new Target(show, seat);
    }

    private static long mixSeed(long seed, int workerIndex) {
        long z = seed + 0x9E3779B97F4A7C15L * (workerIndex + 1L);
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    record Target(int show, int seat) {}
}
