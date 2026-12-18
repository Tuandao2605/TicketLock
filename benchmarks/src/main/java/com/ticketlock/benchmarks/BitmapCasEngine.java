package com.ticketlock.benchmarks;

import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** Single-seat bitmap prototype for benchmark use only; it is not a group reservation transaction. */
final class BitmapCasEngine {
    private final int seatsPerShow;
    private final int wordsPerShow;
    private final AtomicLongArray[] wordsByShow;
    private final AtomicReferenceArray<Claim>[] ownersByShow;
    private final AtomicLongArray[] versionsByShow;

    @SuppressWarnings("unchecked")
    BitmapCasEngine(int showCount, int seatsPerShow) {
        if (showCount < 1 || seatsPerShow < 1) {
            throw new IllegalArgumentException("showCount and seatsPerShow must be positive");
        }
        this.seatsPerShow = seatsPerShow;
        this.wordsPerShow = Math.toIntExact(((long) seatsPerShow + Long.SIZE - 1) / Long.SIZE);
        this.wordsByShow = new AtomicLongArray[showCount];
        this.ownersByShow = (AtomicReferenceArray<Claim>[]) new AtomicReferenceArray<?>[showCount];
        this.versionsByShow = new AtomicLongArray[showCount];
        for (int show = 0; show < showCount; show++) {
            wordsByShow[show] = new AtomicLongArray(wordsPerShow);
            ownersByShow[show] = new AtomicReferenceArray<>(seatsPerShow);
            versionsByShow[show] = new AtomicLongArray(seatsPerShow);
        }
    }

    void tryHold(int show, int seat, Attempt result) {
        checkSeat(show, seat);
        result.claim = null;
        result.retries = 0;
        long version = nextMonotonic(versionsByShow[show], seat);
        int wordIndex = seat >>> 6;
        long bit = 1L << (seat & 63);
        AtomicLongArray words = wordsByShow[show];
        while (true) {
            long current = words.get(wordIndex);
            if ((current & bit) != 0) {
                return;
            }
            if (words.compareAndSet(wordIndex, current, current | bit)) {
                Claim claim = new Claim(show, seat, version);
                if (!ownersByShow[show].compareAndSet(seat, null, claim)) {
                    clearBit(show, wordIndex, bit, result);
                    throw new IllegalStateException("owner metadata was not empty after acquiring available seat");
                }
                result.claim = claim;
                return;
            }
            result.retries++;
        }
    }

    boolean release(Claim claim, Attempt result) {
        result.retries = 0;
        if (claim == null || claim.show < 0 || claim.show >= ownersByShow.length
                || claim.seat < 0 || claim.seat >= seatsPerShow) {
            return false;
        }
        if (!ownersByShow[claim.show].compareAndSet(claim.seat, claim, null)) {
            return false;
        }
        int wordIndex = claim.seat >>> 6;
        long bit = 1L << (claim.seat & 63);
        clearBit(claim.show, wordIndex, bit, result);
        return true;
    }

    boolean isHeld(int show, int seat) {
        checkSeat(show, seat);
        return (wordsByShow[show].get(seat >>> 6) & (1L << (seat & 63))) != 0;
    }

    long version(int show, int seat) {
        checkSeat(show, seat);
        return versionsByShow[show].get(seat);
    }

    private void clearBit(int show, int wordIndex, long bit, Attempt result) {
        AtomicLongArray words = wordsByShow[show];
        while (true) {
            long current = words.get(wordIndex);
            if ((current & bit) == 0) {
                throw new IllegalStateException("owner existed while its bitmap bit was already clear");
            }
            if (words.compareAndSet(wordIndex, current, current & ~bit)) {
                return;
            }
            result.retries++;
        }
    }

    private void checkSeat(int show, int seat) {
        if (show < 0 || show >= wordsByShow.length || seat < 0 || seat >= seatsPerShow) {
            throw new IndexOutOfBoundsException("show/seat outside bitmap dimensions");
        }
    }

    private static long nextMonotonic(AtomicLongArray sequence, int index) {
        return sequence.getAndUpdate(index, value -> Math.incrementExact(value)) + 1;
    }

    static final class Attempt {
        private Claim claim;
        private long retries;

        Claim claim() { return claim; }
        long retries() { return retries; }
    }

    static final class Claim {
        private final int show;
        private final int seat;
        private final long version;

        private Claim(int show, int seat, long version) {
            this.show = show;
            this.seat = seat;
            this.version = version;
        }

        int show() { return show; }
        int seat() { return seat; }
        long version() { return version; }
    }
}
