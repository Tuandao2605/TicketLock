package com.ticketlock.benchmarks;

/** Mutable ring slot; only the publisher fills it and the writer clears it after processing. */
final class DisruptorCommandEvent {
    private DisruptorCommand command;

    DisruptorCommand command() { return command; }
    void command(DisruptorCommand command) { this.command = command; }
    void clear() { command = null; }
}
