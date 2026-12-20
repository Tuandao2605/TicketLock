package com.ticketlock.benchmarks;

import java.util.concurrent.CompletableFuture;

/** Immutable producer-to-writer command. Seat arrays are copied and never exposed directly. */
final class DisruptorCommand {
    enum Kind { HOLD, RELEASE, SNAPSHOT, FAIL_FOR_HARNESS }

    private final Kind kind;
    private final int[] seats;
    private final DisruptorSeatEngine.GroupToken token;
    private final CompletableFuture<DisruptorSeatEngine.CommandResult> response;

    private DisruptorCommand(Kind kind, int[] seats, DisruptorSeatEngine.GroupToken token,
                             CompletableFuture<DisruptorSeatEngine.CommandResult> response) {
        this.kind = kind;
        this.seats = seats.clone();
        this.token = token;
        this.response = response;
    }

    static DisruptorCommand hold(int[] seats, CompletableFuture<DisruptorSeatEngine.CommandResult> response) {
        return new DisruptorCommand(Kind.HOLD, seats, null, response);
    }

    static DisruptorCommand release(DisruptorSeatEngine.GroupToken token,
                                    CompletableFuture<DisruptorSeatEngine.CommandResult> response) {
        return new DisruptorCommand(Kind.RELEASE, token.seats(), token, response);
    }

    static DisruptorCommand snapshot(CompletableFuture<DisruptorSeatEngine.CommandResult> response) {
        return new DisruptorCommand(Kind.SNAPSHOT, new int[0], null, response);
    }

    static DisruptorCommand failForHarness(CompletableFuture<DisruptorSeatEngine.CommandResult> response) {
        return new DisruptorCommand(Kind.FAIL_FOR_HARNESS, new int[0], null, response);
    }

    Kind kind() { return kind; }
    int seatCount() { return seats.length; }
    int seatAt(int index) { return seats[index]; }
    int[] seats() { return seats.clone(); }
    DisruptorSeatEngine.GroupToken token() { return token; }
    CompletableFuture<DisruptorSeatEngine.CommandResult> response() { return response; }
}
