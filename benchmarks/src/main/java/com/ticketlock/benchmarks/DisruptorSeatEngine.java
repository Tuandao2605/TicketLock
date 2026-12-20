package com.ticketlock.benchmarks;

import com.lmax.disruptor.BlockingWaitStrategy;
import com.lmax.disruptor.EventHandler;
import com.lmax.disruptor.ExceptionHandler;
import com.lmax.disruptor.RingBuffer;
import com.lmax.disruptor.TimeoutException;
import com.lmax.disruptor.dsl.Disruptor;
import com.lmax.disruptor.dsl.ProducerType;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Multi-producer, one-writer-per-show in-memory prototype. */
final class DisruptorSeatEngine implements AutoCloseable {
    enum SubmissionStatus { ACCEPTED, QUEUE_FULL }
    enum ResultStatus { HELD, CONFLICT, RELEASED, STALE_RELEASE, SNAPSHOT, QUEUE_FULL }

    private final int seatsPerShow;
    private final Partition[] partitions;
    private volatile boolean closed;

    DisruptorSeatEngine(int showCount, int seatsPerShow, int ringCapacity, WriterGate[] optionalWriterGates) {
        if (showCount < 1 || seatsPerShow < 1) throw new IllegalArgumentException("showCount and seatsPerShow must be positive");
        if (ringCapacity < 2 || Integer.bitCount(ringCapacity) != 1) {
            throw new IllegalArgumentException("ringCapacity must be a power of two >= 2");
        }
        this.seatsPerShow = seatsPerShow;
        if (optionalWriterGates != null && optionalWriterGates.length != showCount) {
            throw new IllegalArgumentException("writer gate count must match showCount");
        }
        partitions = new Partition[showCount];
        for (int show = 0; show < showCount; show++) {
            WriterGate gate = optionalWriterGates == null ? null : optionalWriterGates[show];
            partitions[show] = new Partition(show, seatsPerShow, ringCapacity, gate);
        }
    }

    Submission hold(int show, int... seats) {
        int[] copy = validateAndCopy(show, seats);
        return publish(show, DisruptorCommand.hold(copy, new CompletableFuture<>()));
    }

    Submission release(int show, GroupToken token) {
        if (token == null || token.show() != show) throw new IllegalArgumentException("token belongs to another show");
        validateShow(show);
        return publish(show, DisruptorCommand.release(token, new CompletableFuture<>()));
    }

    Submission snapshot(int show) {
        validateShow(show);
        return publish(show, DisruptorCommand.snapshot(new CompletableFuture<>()));
    }

    Submission failForHarness(int show) {
        validateShow(show);
        return publish(show, DisruptorCommand.failForHarness(new CompletableFuture<>()));
    }

    int failureCount(int show) {
        validateShow(show);
        return partitions[show].writer.failureCount.get();
    }

    Throwable lastFailure(int show) {
        validateShow(show);
        return partitions[show].writer.lastFailure.get();
    }

    long consumedSequence(int show) {
        validateShow(show);
        return partitions[show].disruptor.getSequenceValueFor(partitions[show].writer);
    }

    private Submission publish(int show, DisruptorCommand command) {
        if (closed) throw new IllegalStateException("engine is closed");
        Partition partition = partitions[show];
        RingBuffer<DisruptorCommandEvent> ring = partition.disruptor.getRingBuffer();
        long started = System.nanoTime();
        if (ring.tryPublishEvent((event, sequence, value) -> event.command(value), command)) {
            return new Submission(SubmissionStatus.ACCEPTED, command.response(), System.nanoTime() - started);
        }
        return new Submission(SubmissionStatus.QUEUE_FULL,
                CompletableFuture.completedFuture(CommandResult.queueFull()), System.nanoTime() - started);
    }

    private int[] validateAndCopy(int show, int[] seats) {
        validateShow(show);
        if (seats == null || seats.length == 0) throw new IllegalArgumentException("hold requires at least one seat");
        if (seats.length > 6) throw new IllegalArgumentException("hold supports at most 6 seats");
        int[] copy = seats.clone();
        for (int i = 0; i < copy.length; i++) {
            int seat = copy[i];
            if (seat < 0 || seat >= seatsPerShow) throw new IndexOutOfBoundsException("seat outside show layout");
            for (int j = 0; j < i; j++) {
                if (copy[j] == seat) throw new IllegalArgumentException("duplicate seat in group");
            }
        }
        return copy;
    }

    private void validateShow(int show) {
        if (show < 0 || show >= partitions.length) throw new IndexOutOfBoundsException("show outside partition set");
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        for (Partition partition : partitions) {
            try {
                partition.disruptor.shutdown(2, TimeUnit.SECONDS);
            } catch (TimeoutException timeout) {
                partition.disruptor.halt();
                partition.writer.recordFailure(timeout);
            }
        }
    }

    private static final class Partition {
        private final Writer writer;
        private final Disruptor<DisruptorCommandEvent> disruptor;

        private Partition(int show, int seats, int ringCapacity, WriterGate gate) {
            writer = new Writer(show, seats, gate);
            disruptor = new Disruptor<>(DisruptorCommandEvent::new, ringCapacity,
                    task -> {
                        Thread thread = new Thread(task, "adv019-show-writer-" + show);
                        thread.setDaemon(true);
                        return thread;
                    }, ProducerType.MULTI, new BlockingWaitStrategy());
            disruptor.handleEventsWith(writer);
            disruptor.setDefaultExceptionHandler(writer);
            disruptor.start();
        }
    }

    private static final class Writer implements EventHandler<DisruptorCommandEvent>, ExceptionHandler<DisruptorCommandEvent> {
        private final int show;
        private final GroupToken[] heldBySeat;
        private final WriterGate gate;
        private long nextIdentity;
        private long nextVersion;
        private final AtomicInteger failureCount = new AtomicInteger();
        private final AtomicReference<Throwable> lastFailure = new AtomicReference<>();

        private Writer(int show, int seats, WriterGate gate) {
            this.show = show;
            this.heldBySeat = new GroupToken[seats];
            this.gate = gate;
        }

        @Override
        public void onEvent(DisruptorCommandEvent event, long sequence, boolean endOfBatch) {
            DisruptorCommand command = event.command();
            if (command == null) {
                recordFailure(new IllegalStateException("empty event slot at sequence " + sequence));
                event.clear();
                return;
            }
            try {
                if (gate != null) gate.beforeProcess();
                CommandResult result = process(command);
                command.response().complete(result);
            } catch (Error fatal) {
                recordFailure(fatal);
                command.response().completeExceptionally(fatal);
                throw fatal;
            } catch (Throwable failure) {
                recordFailure(failure);
                command.response().completeExceptionally(failure);
            } finally {
                event.clear();
            }
        }

        private CommandResult process(DisruptorCommand command) {
            return switch (command.kind()) {
                case HOLD -> hold(command);
                case RELEASE -> release(command);
                case SNAPSHOT -> snapshot();
                case FAIL_FOR_HARNESS -> throw new IllegalStateException("injected ADV-019 handler failure");
            };
        }

        private CommandResult hold(DisruptorCommand command) {
            for (int i = 0; i < command.seatCount(); i++) {
                if (heldBySeat[command.seatAt(i)] != null) return CommandResult.conflict();
            }
            nextIdentity = Math.incrementExact(nextIdentity);
            nextVersion = Math.incrementExact(nextVersion);
            GroupToken token = new GroupToken(show, nextIdentity, nextVersion, command.seats());
            for (int i = 0; i < command.seatCount(); i++) heldBySeat[command.seatAt(i)] = token;
            return CommandResult.held(token);
        }

        private CommandResult release(DisruptorCommand command) {
            GroupToken token = command.token();
            for (int i = 0; i < command.seatCount(); i++) {
                if (heldBySeat[command.seatAt(i)] != token) return CommandResult.staleRelease();
            }
            for (int i = 0; i < command.seatCount(); i++) heldBySeat[command.seatAt(i)] = null;
            return CommandResult.released();
        }

        private CommandResult snapshot() {
            List<Integer> heldSeats = new ArrayList<>();
            for (int seat = 0; seat < heldBySeat.length; seat++) {
                if (heldBySeat[seat] != null) heldSeats.add(seat);
            }
            return CommandResult.snapshot(heldSeats);
        }

        @Override
        public void handleEventException(Throwable failure, long sequence, DisruptorCommandEvent event) {
            recordFailure(new IllegalStateException("unhandled command failure at sequence " + sequence, failure));
            DisruptorCommand command = event.command();
            if (command != null) command.response().completeExceptionally(failure);
            event.clear();
        }

        @Override
        public void handleOnStartException(Throwable failure) { recordFailure(failure); }

        @Override
        public void handleOnShutdownException(Throwable failure) { recordFailure(failure); }

        private void recordFailure(Throwable failure) {
            failureCount.incrementAndGet();
            lastFailure.set(failure);
        }
    }

    @FunctionalInterface
    interface WriterGate {
        void beforeProcess() throws Exception;
    }

    record Submission(SubmissionStatus status, CompletableFuture<CommandResult> response, long queueWaitNanos) {
        boolean accepted() { return status == SubmissionStatus.ACCEPTED; }
    }

    static final class GroupToken {
        private final int show;
        private final long identity;
        private final long version;
        private final int[] seats;

        private GroupToken(int show, long identity, long version, int[] seats) {
            this.show = show;
            this.identity = identity;
            this.version = version;
            this.seats = seats.clone();
        }

        int show() { return show; }
        long identity() { return identity; }
        long version() { return version; }
        int[] seats() { return seats.clone(); }
    }

    record CommandResult(ResultStatus status, GroupToken token, List<Integer> heldSeats) {
        CommandResult {
            heldSeats = heldSeats == null ? List.of() : List.copyOf(heldSeats);
        }
        static CommandResult held(GroupToken token) { return new CommandResult(ResultStatus.HELD, token, List.of()); }
        static CommandResult conflict() { return new CommandResult(ResultStatus.CONFLICT, null, List.of()); }
        static CommandResult released() { return new CommandResult(ResultStatus.RELEASED, null, List.of()); }
        static CommandResult staleRelease() { return new CommandResult(ResultStatus.STALE_RELEASE, null, List.of()); }
        static CommandResult snapshot(List<Integer> seats) { return new CommandResult(ResultStatus.SNAPSHOT, null, seats); }
        static CommandResult queueFull() { return new CommandResult(ResultStatus.QUEUE_FULL, null, List.of()); }
    }
}
