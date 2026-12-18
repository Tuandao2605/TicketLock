package com.ticketlock.benchmarks;

import java.util.concurrent.locks.ReentrantLock;

/** In-memory, per-show lock baseline. A successful operation holds and releases one seat. */
final class LockBaseline {
    private final ShowPartition[] shows;
    private final int seatsPerShow;

    LockBaseline(int showCount, int seatsPerShow) {
        if (showCount < 1 || seatsPerShow < 1) {
            throw new IllegalArgumentException("showCount and seatsPerShow must be positive");
        }
        this.seatsPerShow = seatsPerShow;
        this.shows = new ShowPartition[showCount];
        for (int i = 0; i < showCount; i++) {
            shows[i] = new ShowPartition(seatsPerShow);
        }
    }

    boolean holdAndRelease(int showIndex, int seatIndex) {
        ShowPartition show = shows[showIndex];
        show.lock.lock();
        try {
            if (show.held[seatIndex]) {
                return false;
            }
            show.held[seatIndex] = true;
            show.held[seatIndex] = false;
            return true;
        } finally {
            show.lock.unlock();
        }
    }

    int showCount() {
        return shows.length;
    }

    int seatsPerShow() {
        return seatsPerShow;
    }

    int heldSeatCount() {
        int count = 0;
        for (ShowPartition show : shows) {
            show.lock.lock();
            try {
                for (boolean held : show.held) {
                    if (held) count++;
                }
            } finally {
                show.lock.unlock();
            }
        }
        return count;
    }

    private static final class ShowPartition {
        private final ReentrantLock lock = new ReentrantLock();
        private final boolean[] held;

        private ShowPartition(int seatsPerShow) {
            this.held = new boolean[seatsPerShow];
        }
    }
}
