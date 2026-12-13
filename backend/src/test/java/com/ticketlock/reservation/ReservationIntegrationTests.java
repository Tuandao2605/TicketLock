package com.ticketlock.reservation;

import com.ticketlock.event.entity.Event;
import com.ticketlock.event.entity.Show;
import com.ticketlock.event.repository.EventRepository;
import com.ticketlock.event.repository.ShowRepository;
import com.ticketlock.event.service.EventService;
import com.ticketlock.event.service.SeatLayoutService;
import com.ticketlock.inventory.repository.ShowSeatRepository;
import com.ticketlock.reservation.service.ReservationService;
import com.ticketlock.reservation.repository.ReservationWriteRepository;
import com.ticketlock.reservation.service.OwnedReservationService;
import com.ticketlock.reservation.service.ReservationRequestService;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.http.MediaType;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.ticketlock.reservation.service.ReservationLifecycleService;
import com.ticketlock.reservation.service.ReservationRecoveryState;
import com.ticketlock.reservation.service.ReservationRecoveryRunner;
import com.ticketlock.reservation.api.ReservationBookingAccess;
import com.ticketlock.reservation.service.ReservationLifecycleService.Result;
import java.time.Clock;
import java.time.ZoneOffset;
import org.springframework.transaction.PlatformTransactionManager;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@AutoConfigureMockMvc
class ReservationIntegrationTests {
    @Autowired EventRepository events;
    @Autowired ShowRepository shows;
    @Autowired SeatLayoutService layouts;
    @Autowired EventService eventService;
    @Autowired ShowSeatRepository seats;
    @Autowired ReservationService reservations;
    @Autowired ReservationWriteRepository reservationWrites;
    @Autowired ReservationRequestService requests;
    @Autowired ReservationRecoveryState recoveryState;
    @Autowired ReservationRecoveryRunner recoveryRunner;
    @Autowired ReservationBookingAccess bookingReservationAccess;
    @Autowired com.ticketlock.booking.service.BookingService bookings;
    @Autowired com.ticketlock.booking.repository.BookingRepository bookingRepository;
    @Autowired com.ticketlock.booking.repository.BookingRequestRepository bookingRequestRepository;
    @Autowired OwnedReservationService owned;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired PlatformTransactionManager transactionManager;

    private ReservationLifecycleService lifecycleAt(Instant instant) {
        return new ReservationLifecycleService(reservationWrites, Clock.fixed(instant, ZoneOffset.UTC), transactionManager, 100, recoveryState);
    }

    private record Fixture(UUID event, UUID show, List<UUID> seats) { }
    private Fixture fixture() { return fixture(List.of("A1", "A2")); }
    private Fixture fixture(List<String> labels) {
        UUID[] ids = transactions.execute(s -> {
            Event e = events.saveAndFlush(new Event("Hold test", "", Instant.now()));
            Show show = shows.saveAndFlush(new Show(e.getId(), Instant.now().plusSeconds(3600), "Hall", Instant.now()));
            return new UUID[]{e.getId(), show.getId()};
        });
        layouts.importSeats(ids[1], labels);
        layouts.setUniformPrice(ids[1], 100, "VND");
        eventService.publishShow(ids[1]);
        return new Fixture(ids[0], ids[1], seats.findByShowId(ids[1]).stream().map(s -> s.getId()).toList());
    }
    private void clean(Fixture f) {
        transactions.executeWithoutResult(s -> {
            jdbc.update("UPDATE show_seats SET status='AVAILABLE', reservation_id=NULL, hold_expires_at=NULL WHERE show_id=?", f.show());
            jdbc.update("DELETE FROM booking_requests WHERE booking_id IN (SELECT b.id FROM bookings b JOIN reservations r ON r.id=b.reservation_id WHERE r.show_id=?)", f.show());
            jdbc.update("DELETE FROM bookings WHERE reservation_id IN (SELECT id FROM reservations WHERE show_id=?)", f.show());
            jdbc.update("DELETE FROM reservation_requests WHERE reservation_id IN (SELECT id FROM reservations WHERE show_id=?)", f.show());
            jdbc.update("DELETE FROM reservation_seats WHERE show_id=?", f.show());
            jdbc.update("DELETE FROM reservations WHERE show_id=?", f.show());
            jdbc.update("DELETE FROM show_seats WHERE show_id=?", f.show());
            jdbc.update("DELETE FROM seats WHERE event_id=?", f.event());
            jdbc.update("DELETE FROM shows WHERE id=?", f.show());
            jdbc.update("DELETE FROM events WHERE id=?", f.event());
        });
    }
    @Test void holdsAtomicallyAndPreservesPriceSnapshot() {
        Fixture f = fixture();
        try {
            UUID owner = UUID.randomUUID();
            long version = jdbc.queryForObject("SELECT seat_map_version FROM shows WHERE id=?", Long.class, f.show());
            long seatVersion = jdbc.queryForObject("SELECT min(version) FROM show_seats WHERE show_id=?", Long.class, f.show());
            var hold = reservations.hold(f.show(), owner, f.seats());
            assertEquals(200, hold.totalAmount());
            assertEquals(Duration.ofMinutes(10), Duration.between(hold.createdAt(), hold.expiresAt()));
            assertEquals(owner, jdbc.queryForObject("SELECT owner_id FROM reservations WHERE id=?", UUID.class, hold.id()));
            assertEquals(f.show(), jdbc.queryForObject("SELECT show_id FROM reservations WHERE id=?", UUID.class, hold.id()));
            assertEquals(version + 1, jdbc.queryForObject("SELECT seat_map_version FROM shows WHERE id=?", Long.class, f.show()));
            jdbc.update("UPDATE show_seats SET price_amount=200 WHERE show_id=?", f.show());
            assertEquals(200L, jdbc.queryForObject("SELECT sum(price_amount) FROM reservation_seats WHERE reservation_id=?", Long.class, hold.id()));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE reservation_id=? AND status='HELD' AND version=?", Integer.class, hold.id(), seatVersion + 1));
        } finally { clean(f); }
    }

    @Test void recoveryReadsCommittedHoldsAndExpiresDueRowsBeforeOpeningCommands() {
        Fixture f = fixture();
        try {
            UUID owner = UUID.randomUUID();
            var persisted = reservations.hold(f.show(), owner, List.of(f.seats().get(0)));
            jdbc.update("UPDATE reservations SET created_at=?, expires_at=? WHERE id=?",
                    java.sql.Timestamp.from(Instant.now().minusSeconds(601)),
                    java.sql.Timestamp.from(Instant.now().minusSeconds(1)), persisted.id());
            jdbc.update("UPDATE show_seats SET hold_expires_at=? WHERE reservation_id=?", java.sql.Timestamp.from(Instant.now().minusSeconds(1)), persisted.id());

            recoveryState.beginRecovery();
            assertThrows(ReservationRecoveryState.RecoveryInProgressException.class,
                    () -> reservations.hold(f.show(), UUID.randomUUID(), List.of(f.seats().get(1))));
            recoveryRunner.recover();

            assertTrue(recoveryState.isReady());
            assertEquals("EXPIRED", jdbc.queryForObject("SELECT status FROM reservations WHERE id=?", String.class, persisted.id()));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE show_id=? AND status='AVAILABLE'", Integer.class, f.show()));
            var next = reservations.hold(f.show(), UUID.randomUUID(), f.seats());
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE reservation_id=? AND status='HELD'", Integer.class, next.id()));
        } finally { clean(f); }
    }

    @Test void commitFailureRollsBackAndLostResponseAfterCommitReplaysSameHold() {
        Fixture f = fixture();
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String function = "test_crash_req_fail_" + suffix, trigger = "test_crash_req_trigger_" + suffix;
        try {
            UUID owner = UUID.randomUUID();
            String beforeKey = "crash-before-" + UUID.randomUUID();
            jdbc.execute("CREATE FUNCTION " + function + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                    + "IF NEW.owner_id = '" + owner + "'::uuid THEN RAISE EXCEPTION 'injected pre-commit failure'; END IF; RETURN NEW; END $$");
            jdbc.execute("CREATE CONSTRAINT TRIGGER " + trigger + " AFTER INSERT ON reservation_requests DEFERRABLE INITIALLY DEFERRED "
                    + "FOR EACH ROW EXECUTE FUNCTION " + function + "()");
            assertThrows(org.springframework.orm.jpa.JpaSystemException.class,
                    () -> requests.create(owner, beforeKey, f.show(), f.seats(), "before"));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM reservations WHERE show_id=?", Integer.class, f.show()));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM reservation_requests WHERE owner_id=?", Integer.class, owner));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE show_id=? AND status='AVAILABLE'", Integer.class, f.show()));
            jdbc.execute("DROP TRIGGER " + trigger + " ON reservation_requests");
            jdbc.execute("DROP FUNCTION " + function + "()");

            String afterKey = "crash-after-" + UUID.randomUUID();
            assertThrows(SimulatedCrash.class, () -> {
                var committed = requests.create(owner, afterKey, f.show(), f.seats(), "after");
                assertEquals("COMPLETED", committed.status());
                throw new SimulatedCrash(); // model a process loss before the HTTP response is delivered
            });
            UUID committedId = jdbc.queryForObject("SELECT reservation_id FROM reservation_requests WHERE owner_id=?", UUID.class, owner);
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE reservation_id=? AND status='HELD'", Integer.class, committedId));
            var replay = requests.create(owner, afterKey, f.show(), f.seats(), "retry");
            assertEquals("COMPLETED", replay.status());
            assertEquals(committedId, replay.reservation().id());
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM reservations WHERE show_id=?", Integer.class, f.show()));
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS " + trigger + " ON reservation_requests");
            jdbc.execute("DROP FUNCTION IF EXISTS " + function + "()");
            clean(f);
        }
    }

    private static final class SimulatedCrash extends RuntimeException { }
    @Test void holdsSixSeatsInOneGroup() {
        Fixture f = fixture(List.of("A1", "A2", "A3", "A4", "A5", "A6"));
        try {
            var selection = new java.util.ArrayList<>(f.seats());
            java.util.Collections.reverse(selection);
            var hold = reservations.hold(f.show(), UUID.randomUUID(), selection);
            assertEquals(600, hold.totalAmount());
            assertEquals(new java.util.HashSet<>(selection), hold.seats().stream()
                    .map(ReservationService.HeldSeat::showSeatId).collect(java.util.stream.Collectors.toSet()));
            assertEquals(6, jdbc.queryForObject("SELECT count(*) FROM reservation_seats WHERE reservation_id=?", Integer.class, hold.id()));
            assertEquals(6, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE reservation_id=? AND status='HELD'", Integer.class, hold.id()));
        } finally { clean(f); }
    }
    @Test void rejectsInvalidGroupWithoutPartialHold() {
        Fixture f = fixture();
        try {
            UUID owner = UUID.randomUUID();
            assertThrows(IllegalArgumentException.class, () -> reservations.hold(f.show(), owner, List.of(f.seats().get(0), f.seats().get(0))));
            assertThrows(IllegalArgumentException.class, () -> reservations.hold(f.show(), owner, List.of(f.seats().get(0), UUID.randomUUID())));
            reservations.hold(f.show(), owner, List.of(f.seats().get(0)));
            assertThrows(IllegalStateException.class, () -> reservations.hold(f.show(), owner, f.seats()));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE show_id=? AND status='AVAILABLE'", Integer.class, f.show()));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM reservations WHERE show_id=?", Integer.class, f.show()));
        } finally { clean(f); }
    }
    @Test void rejectsSeatFromAnotherShow() {
        Fixture first = fixture();
        Fixture second = fixture();
        try {
            assertThrows(IllegalArgumentException.class, () -> reservations.hold(first.show(), UUID.randomUUID(),
                    List.of(first.seats().get(0), second.seats().get(0))));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM reservations WHERE show_id=?", Integer.class, first.show()));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE show_id=? AND status='AVAILABLE'", Integer.class, first.show()));
        } finally { clean(second); clean(first); }
    }

    @Test void failureAfterSeatWritesRollsBackEntireHold() {
        Fixture f = fixture();
        try {
            jdbc.update("UPDATE shows SET seat_map_version=? WHERE id=?", Long.MAX_VALUE, f.show());
            assertThrows(org.springframework.dao.DataAccessException.class,
                    () -> reservations.hold(f.show(), UUID.randomUUID(), f.seats()));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM reservations WHERE show_id=?", Integer.class, f.show()));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM reservation_seats WHERE show_id=?", Integer.class, f.show()));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE show_id=? AND status='AVAILABLE' AND reservation_id IS NULL", Integer.class, f.show()));
        } finally { clean(f); }
    }

    @Test void commitFailureDoesNotReturnSuccess() {
        Fixture f = fixture();
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String function = "test_hold_fail_" + suffix;
        String trigger = "test_hold_trigger_" + suffix;
        try {
            jdbc.execute("CREATE FUNCTION " + function + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                    + "IF NEW.show_id = '" + f.show() + "'::uuid THEN RAISE EXCEPTION 'test commit failure'; END IF; RETURN NEW; END $$");
            jdbc.execute("CREATE CONSTRAINT TRIGGER " + trigger + " AFTER INSERT ON reservations DEFERRABLE INITIALLY DEFERRED "
                    + "FOR EACH ROW EXECUTE FUNCTION " + function + "()");
            assertThrows(org.springframework.orm.jpa.JpaSystemException.class,
                    () -> reservations.hold(f.show(), UUID.randomUUID(), f.seats()));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM reservations WHERE show_id=?", Integer.class, f.show()));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE show_id=? AND status='AVAILABLE'", Integer.class, f.show()));
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS " + trigger + " ON reservations");
            jdbc.execute("DROP FUNCTION IF EXISTS " + function + "()");
            clean(f);
        }
    }

    @Test void deadlineIsCheckedWithoutWaitingForWorker() {
        Fixture f = fixture();
        try {
            var hold = reservations.hold(f.show(), UUID.randomUUID(), f.seats());
            var before = lifecycleAt(hold.expiresAt().minusNanos(1000));
            var at = lifecycleAt(hold.expiresAt());
            assertEquals(Result.NOT_DUE, before.expire(hold.id(), hold.version()));
            assertEquals(Result.EXPIRED, at.confirm(hold.id(), hold.version()));
            assertEquals("HELD", jdbc.queryForObject("SELECT status FROM reservations WHERE id=?", String.class, hold.id()));
            assertEquals(Result.APPLIED, at.expire(hold.id(), hold.version()));
            assertEquals(Result.STALE, at.expire(hold.id(), hold.version()));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE show_id=? AND status='AVAILABLE'", Integer.class, f.show()));
        } finally { clean(f); }
    }

    @Test void staleCommandsCannotTouchNewHold() {
        Fixture f = fixture();
        try {
            var old = reservations.hold(f.show(), UUID.randomUUID(), f.seats());
            var lifecycle = lifecycleAt(old.createdAt());
            long before = jdbc.queryForObject("SELECT seat_map_version FROM shows WHERE id=?", Long.class, f.show());
            assertEquals(Result.APPLIED, lifecycle.release(old.id(), old.version()));
            assertEquals(Result.STALE, lifecycle.release(old.id(), old.version()));
            var newer = reservations.hold(f.show(), UUID.randomUUID(), f.seats());
            var later = lifecycleAt(old.expiresAt());
            assertEquals(Result.STALE, later.expire(old.id(), old.version()));
            assertEquals(Result.STALE, later.release(old.id(), old.version()));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE reservation_id=? AND status='HELD'", Integer.class, newer.id()));
            assertEquals(before + 2, jdbc.queryForObject("SELECT seat_map_version FROM shows WHERE id=?", Long.class, f.show()));
        } finally { clean(f); }
    }

    @Test void expiredHoldCannotReleaseItsReplacement() {
        Fixture f = fixture();
        try {
            var old = reservations.hold(f.show(), UUID.randomUUID(), f.seats());
            var lifecycle = lifecycleAt(old.expiresAt());
            assertEquals(Result.STALE, lifecycle.expire(old.id(), old.version() + 1));
            assertEquals(Result.APPLIED, lifecycle.expire(old.id(), old.version()));
            var newer = reservations.hold(f.show(), UUID.randomUUID(), f.seats());
            assertEquals(Result.STALE, lifecycle.expire(old.id(), old.version()));
            assertEquals(Result.STALE, lifecycle.release(old.id(), old.version()));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE reservation_id=? AND status='HELD'", Integer.class, newer.id()));
        } finally { clean(f); }
    }

    @Test void lifecycleWriteFailureRollsBackAllChanges() {
        Fixture f = fixture();
        try {
            var hold = reservations.hold(f.show(), UUID.randomUUID(), f.seats());
            jdbc.update("UPDATE shows SET seat_map_version=? WHERE id=?", Long.MAX_VALUE, f.show());
            assertThrows(org.springframework.dao.DataAccessException.class,
                    () -> lifecycleAt(hold.createdAt()).release(hold.id(), hold.version()));
            assertEquals("HELD", jdbc.queryForObject("SELECT status FROM reservations WHERE id=?", String.class, hold.id()));
            assertEquals(0L, jdbc.queryForObject("SELECT version FROM reservations WHERE id=?", Long.class, hold.id()));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE reservation_id=? AND status='HELD'", Integer.class, hold.id()));
        } finally { clean(f); }
    }

    @Test void confirmBeforeDeadlineIsAtomicAndRepeatIsStale() {
        Fixture f = fixture();
        try {
            var hold = reservations.hold(f.show(), UUID.randomUUID(), f.seats());
            var lifecycle = lifecycleAt(hold.expiresAt().minusNanos(1000));
            assertEquals(Result.APPLIED, lifecycle.confirm(hold.id(), hold.version()));
            assertEquals(Result.STALE, lifecycle.confirm(hold.id(), hold.version()));
            assertEquals(Result.STALE, lifecycle.release(hold.id(), hold.version()));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE reservation_id=? AND status='SOLD' AND hold_expires_at IS NULL", Integer.class, hold.id()));
            assertEquals("CONFIRMED", jdbc.queryForObject("SELECT status FROM reservations WHERE id=?", String.class, hold.id()));
        } finally { clean(f); }
    }

    @Test void workerIsRepeatableAndRechecksDeadline() {
        Fixture f = fixture();
        try {
            var hold = reservations.hold(f.show(), UUID.randomUUID(), f.seats());
            lifecycleAt(hold.expiresAt().minusNanos(1000)).expireDue();
            assertEquals("HELD", jdbc.queryForObject("SELECT status FROM reservations WHERE id=?", String.class, hold.id()));
            var worker = lifecycleAt(hold.expiresAt());
            worker.expireDue(); worker.expireDue();
            assertEquals("EXPIRED", jdbc.queryForObject("SELECT status FROM reservations WHERE id=?", String.class, hold.id()));
            assertEquals(1L, jdbc.queryForObject("SELECT version FROM reservations WHERE id=?", Long.class, hold.id()));
        } finally { clean(f); }
    }

    @Test void confirmAndExpireRaceHasOneWinner() throws Exception {
        Fixture f = fixture();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var hold = reservations.hold(f.show(), UUID.randomUUID(), f.seats());
            var before = lifecycleAt(hold.expiresAt().minusNanos(1000));
            var at = lifecycleAt(hold.expiresAt());
            CountDownLatch start = new CountDownLatch(1);
            var confirm = pool.submit(() -> { start.await(); return before.confirm(hold.id(), hold.version()); });
            var expire = pool.submit(() -> { start.await(); return at.expire(hold.id(), hold.version()); });
            start.countDown();
            Result c = confirm.get(15, TimeUnit.SECONDS), e = expire.get(15, TimeUnit.SECONDS);
            assertTrue((c == Result.APPLIED && e == Result.STALE) || (c == Result.STALE && e == Result.APPLIED));
            assertEquals(c == Result.APPLIED ? "CONFIRMED" : "EXPIRED", jdbc.queryForObject("SELECT status FROM reservations WHERE id=?", String.class, hold.id()));
        } finally { clean(f); }
    }

    @Test void idempotentReplayAndLookupPersistOriginalResult() {
        Fixture f = fixture();
        try {
            UUID owner = UUID.randomUUID();
            String key = UUID.randomUUID().toString();
            var first = requests.create(owner, key, f.show(), f.seats(), "trace-one");
            var reversed = new java.util.ArrayList<>(f.seats()); java.util.Collections.reverse(reversed);
            var replay = requests.create(owner, key, f.show(), reversed, "trace-two");
            assertEquals(first.reservation(), replay.reservation());
            assertEquals(first.reservation(), requests.lookup(owner, key).reservation());
            assertEquals(404, requests.lookup(UUID.randomUUID(), key).httpStatus());
            assertEquals("IDEMPOTENCY_KEY_REUSED", requests.create(owner, key, f.show(), List.of(f.seats().get(0)), "trace").error().code());
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM reservations WHERE show_id=?", Integer.class, f.show()));
        } finally { clean(f); }
    }

    @Test void idempotencyKeepsFinalBusinessFailure() {
        Fixture f = fixture();
        try {
            UUID owner = UUID.randomUUID(); String key = UUID.randomUUID().toString();
            var original = reservations.hold(f.show(), UUID.randomUUID(), f.seats());
            var failed = requests.create(owner, key, f.show(), f.seats(), "first-trace");
            assertEquals(409, failed.httpStatus());
            assertEquals(Result.APPLIED, lifecycleAt(original.createdAt()).release(original.id(), original.version()));
            assertEquals(failed.error(), requests.create(owner, key, f.show(), f.seats(), "new-trace").error());
            assertEquals(failed.error(), requests.lookup(owner, key).error());
            jdbc.update("DELETE FROM reservation_requests WHERE owner_id=?", owner);
        } finally { clean(f); }
    }

    @Test void idempotencyRollsBackWithCommitFailure() {
        Fixture f = fixture(); UUID owner = UUID.randomUUID(); String key = UUID.randomUUID().toString();
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String function = "test_req_fail_" + suffix, trigger = "test_req_trigger_" + suffix;
        try {
            jdbc.execute("CREATE FUNCTION " + function + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                    + "IF NEW.owner_id = '" + owner + "'::uuid THEN RAISE EXCEPTION 'test commit failure'; END IF; RETURN NEW; END $$");
            jdbc.execute("CREATE CONSTRAINT TRIGGER " + trigger + " AFTER INSERT ON reservation_requests DEFERRABLE INITIALLY DEFERRED "
                    + "FOR EACH ROW EXECUTE FUNCTION " + function + "()");
            assertThrows(org.springframework.orm.jpa.JpaSystemException.class,
                    () -> requests.create(owner, key, f.show(), f.seats(), "trace"));
            assertEquals(404, requests.lookup(owner, key).httpStatus());
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM reservations WHERE show_id=?", Integer.class, f.show()));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE show_id=? AND status='AVAILABLE'", Integer.class, f.show()));
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS " + trigger + " ON reservation_requests");
            jdbc.execute("DROP FUNCTION IF EXISTS " + function + "()"); clean(f);
        }
    }

    @Test void concurrentSameKeyReportsPendingThenReplaysCommittedResult() throws Exception {
        Fixture f = fixture();
        CountDownLatch showLocked = new CountDownLatch(1), unlock = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                UUID owner = UUID.randomUUID(); String key = UUID.randomUUID().toString();
                var blocker = pool.submit(() -> transactions.executeWithoutResult(s -> {
                    jdbc.queryForObject("SELECT id FROM shows WHERE id=? FOR UPDATE", UUID.class, f.show());
                    showLocked.countDown(); try { if (!unlock.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("timeout"); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                }));
                assertTrue(showLocked.await(5, TimeUnit.SECONDS));
                var first = pool.submit(() -> requests.create(owner, key, f.show(), f.seats(), "trace"));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                int waiting = 0;
                while (System.nanoTime() < deadline) {
                    waiting = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE 'SELECT status FROM shows WHERE id = %'", Integer.class);
                    if (waiting > 0) break;
                    Thread.sleep(10);
                }
                assertTrue(waiting > 0, "create request did not reach the locked show");
                assertEquals("PENDING", requests.lookup(owner, key).status());
                assertEquals("PENDING", requests.create(owner, key, f.show(), f.seats(), "trace").status());
                unlock.countDown(); blocker.get(10, TimeUnit.SECONDS);
                var completed = first.get(10, TimeUnit.SECONDS);
                assertEquals(completed.reservation(), requests.lookup(owner, key).reservation());
                assertEquals(completed.reservation(), requests.create(owner, key, f.show(), f.seats(), "trace").reservation());
                assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM reservations WHERE show_id=?", Integer.class, f.show()));
            } finally { unlock.countDown(); }
        } finally { clean(f); }
    }

    @Test void reservationEndpointsEnforceCustomerCsrfOwnerAndStrictBody() throws Exception {
        Fixture f = fixture();
        try {
            var csrfCookie = mvc.perform(get("/api/auth/csrf")).andReturn().getResponse().getCookie("XSRF-TOKEN");
            assertNotNull(csrfCookie);
            String a = UUID.randomUUID().toString(), b = UUID.randomUUID().toString(), key = UUID.randomUUID().toString();
            String body = "{\"showId\":\"" + f.show() + "\",\"showSeatIds\":[\"" + f.seats().get(0) + "\"]}";
            mvc.perform(post("/api/v1/reservations").cookie(csrfCookie).header("X-XSRF-TOKEN", csrfCookie.getValue()).header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isUnauthorized());
            mvc.perform(post("/api/v1/reservations").with(user(a).roles("ADMIN")).cookie(csrfCookie).header("X-XSRF-TOKEN", csrfCookie.getValue()).header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
            mvc.perform(post("/api/v1/reservations").with(user(a).roles("CUSTOMER")).header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
            mvc.perform(post("/api/v1/reservations").with(user(a).roles("CUSTOMER")).cookie(csrfCookie).header("X-XSRF-TOKEN", csrfCookie.getValue()).header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body.replace("}", ",\"ownerId\":\"" + b + "\"}"))).andExpect(status().isBadRequest());
            mvc.perform(post("/api/v1/reservations").with(user(a).roles("CUSTOMER")).cookie(csrfCookie).header("X-XSRF-TOKEN", csrfCookie.getValue()).header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("HELD"));
            mvc.perform(get("/api/v1/reservation-requests").with(user(b).roles("CUSTOMER")).header("Idempotency-Key", key)).andExpect(status().isNotFound());
            mvc.perform(get("/api/v1/reservation-requests").with(user(a).roles("CUSTOMER")).header("Idempotency-Key", key)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"));
            assertEquals(UUID.fromString(a), jdbc.queryForObject("SELECT owner_id FROM reservations WHERE show_id=?", UUID.class, f.show()));
        } finally { clean(f); }
    }

    @Test void ownedEndpointsEnforceOwnershipCsrfAndVersion() throws Exception {
        Fixture f = fixture();
        try {
            UUID owner = UUID.randomUUID(), other = UUID.randomUUID();
            var hold = reservations.hold(f.show(), owner, f.seats());
            var csrfCookie = mvc.perform(get("/api/auth/csrf")).andReturn().getResponse().getCookie("XSRF-TOKEN");
            assertNotNull(csrfCookie);
            String path = "/api/v1/reservations/" + hold.id();
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).with(user(other.toString()).roles("CUSTOMER"))).andExpect(status().isForbidden());
            mvc.perform(get(path).with(user(owner.toString()).roles("ADMIN"))).andExpect(status().isForbidden());
            mvc.perform(delete(path).with(user(owner.toString()).roles("CUSTOMER")).header("X-Reservation-Version", "0")).andExpect(status().isForbidden());
            mvc.perform(delete(path).with(user(owner.toString()).roles("ADMIN")).cookie(csrfCookie).header("X-XSRF-TOKEN", csrfCookie.getValue()).header("X-Reservation-Version", "0")).andExpect(status().isForbidden());
            mvc.perform(delete(path).with(user(owner.toString()).roles("CUSTOMER")).cookie(csrfCookie).header("X-XSRF-TOKEN", csrfCookie.getValue())).andExpect(status().isBadRequest());
            mvc.perform(get("/api/v1/reservations/" + UUID.randomUUID()).with(user(owner.toString()).roles("CUSTOMER"))).andExpect(status().isNotFound());
            mvc.perform(delete(path).with(user(other.toString()).roles("CUSTOMER")).cookie(csrfCookie).header("X-XSRF-TOKEN", csrfCookie.getValue()).header("X-Reservation-Version", "0")).andExpect(status().isForbidden());
            mvc.perform(delete(path).with(user(owner.toString()).roles("CUSTOMER")).cookie(csrfCookie).header("X-XSRF-TOKEN", csrfCookie.getValue()).header("X-Reservation-Version", "1")).andExpect(status().isConflict());
            mvc.perform(get(path).with(user(owner.toString()).roles("CUSTOMER"))).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(0)).andExpect(jsonPath("$.status").value("HELD"));
            mvc.perform(delete(path).with(user(owner.toString()).roles("CUSTOMER")).cookie(csrfCookie).header("X-XSRF-TOKEN", csrfCookie.getValue()).header("X-Reservation-Version", "0")).andExpect(status().isNoContent());
            var newer = reservations.hold(f.show(), other, f.seats());
            mvc.perform(delete(path).with(user(owner.toString()).roles("CUSTOMER")).cookie(csrfCookie).header("X-XSRF-TOKEN", csrfCookie.getValue()).header("X-Reservation-Version", "0")).andExpect(status().isNoContent());
            mvc.perform(get(path).with(user(owner.toString()).roles("CUSTOMER"))).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED")).andExpect(jsonPath("$.version").value(1));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE reservation_id=? AND status='HELD'", Integer.class, newer.id()));
        } finally { clean(f); }
    }

    @Test void ownershipIsEnforcedInServiceEvenWithoutController() {
        Fixture f = fixture();
        try {
            UUID owner = UUID.randomUUID(), other = UUID.randomUUID();
            var hold = reservations.hold(f.show(), owner, f.seats());
            assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> owned.get(other, hold.id()));
            assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> owned.cancel(other, hold.id(), hold.version()));
            assertEquals(hold.id(), owned.get(owner, hold.id()).id());
        } finally { clean(f); }
    }

    @Test void manyRequestsForOneSeatProduceOneHold() throws Exception {
        Fixture f = fixture();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            long baseline = jdbc.queryForObject("SELECT seat_map_version FROM shows WHERE id=?", Long.class, f.show());
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 16; i++) futures.add(pool.submit(() -> { start.await(); try {
                reservations.hold(f.show(), UUID.randomUUID(), List.of(f.seats().get(0))); return true;
            } catch (IllegalStateException expected) { return false; } }));
            start.countDown(); int winners = 0;
            for (var future : futures) if (future.get(15, TimeUnit.SECONDS)) winners++;
            assertEquals(1, winners);
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM reservations WHERE show_id=?", Integer.class, f.show()));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE show_id=? AND status='HELD'", Integer.class, f.show()));
            assertEquals(baseline + 1, jdbc.queryForObject("SELECT seat_map_version FROM shows WHERE id=?", Long.class, f.show()));
        } finally { clean(f); }
    }

    @Test void overlappingGroupsHaveOneWinnerAndNoPartialHold() throws Exception {
        Fixture f = fixture(List.of("A1", "A2", "A3"));
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            long baseline = jdbc.queryForObject("SELECT seat_map_version FROM shows WHERE id=?", Long.class, f.show());
            long versions = jdbc.queryForObject("SELECT sum(version) FROM show_seats WHERE show_id=?", Long.class, f.show());
            CountDownLatch start = new CountDownLatch(1);
            Callable<Boolean> first = () -> { start.await(); try { reservations.hold(f.show(), UUID.randomUUID(), f.seats().subList(0, 2)); return true; } catch (IllegalStateException ex) { return false; } };
            Callable<Boolean> second = () -> { start.await(); try { reservations.hold(f.show(), UUID.randomUUID(), f.seats().subList(1, 3)); return true; } catch (IllegalStateException ex) { return false; } };
            var a = pool.submit(first); var b = pool.submit(second); start.countDown();
            assertNotEquals(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM reservations WHERE show_id=?", Integer.class, f.show()));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM reservation_seats WHERE show_id=?", Integer.class, f.show()));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE show_id=? AND status='HELD'", Integer.class, f.show()));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE show_id=? AND status='AVAILABLE'", Integer.class, f.show()));
            assertEquals(versions + 2, jdbc.queryForObject("SELECT sum(version) FROM show_seats WHERE show_id=?", Long.class, f.show()));
            assertEquals(baseline + 1, jdbc.queryForObject("SELECT seat_map_version FROM shows WHERE id=?", Long.class, f.show()));
        } finally { clean(f); }
    }

    @Test void concurrentHoldsHaveOneWinner() throws Exception {
        Fixture f = fixture();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch start = new CountDownLatch(1);
            Callable<Boolean> attempt = () -> { start.await(); try { reservations.hold(f.show(), UUID.randomUUID(), List.of(f.seats().get(0))); return true; } catch (IllegalStateException e) { return false; } };
            var a = pool.submit(attempt); var b = pool.submit(attempt); start.countDown();
            assertNotEquals(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM reservations WHERE show_id=?", Integer.class, f.show()));
        } finally { clean(f); }
    }

    @Test void bookingIdempotencyOwnershipAndLifecycle() throws Exception {
        Fixture f = fixture();
        UUID owner = UUID.randomUUID(), other = UUID.randomUUID();
        try {
            var hold = reservations.hold(f.show(), owner, f.seats());
            var first = bookings.create(owner, "booking-key", hold.id(), "trace");
            assertEquals(201, first.httpStatus());
            assertEquals("PENDING", first.booking().status());
            assertEquals(200, first.booking().total().amount());
            assertEquals(first.booking(), bookings.create(owner, "booking-key", hold.id(), "trace2").booking());
            assertEquals("BOOKING_EXISTS", bookings.create(owner, "other-key", hold.id(), "trace").error().code());
            assertEquals("IDEMPOTENCY_KEY_REUSED", bookings.create(owner, "booking-key", UUID.randomUUID(), "trace").error().code());
            assertEquals(first.booking(), bookings.lookup(owner, "booking-key").booking());
            mvc.perform(get("/api/v1/booking-requests").with(user(other.toString()).roles("CUSTOMER")).header("Idempotency-Key", "booking-key")).andExpect(status().isNotFound());
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE reservation_id=? AND status='HELD'", Integer.class, hold.id()));
            String path = "/api/v1/bookings/" + first.booking().id();
            mvc.perform(get(path).with(user(other.toString()).roles("CUSTOMER"))).andExpect(status().isForbidden());
            mvc.perform(get(path).with(user(owner.toString()).roles("ADMIN"))).andExpect(status().isForbidden());
            mvc.perform(get(path).with(user(owner.toString()).roles("CUSTOMER"))).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));
            mvc.perform(get("/api/v1/bookings").with(user(other.toString()).roles("CUSTOMER"))).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
            assertEquals(Result.APPLIED, lifecycleAt(hold.createdAt()).release(hold.id(), 0));
            assertEquals("CANCELLED", bookings.get(owner, first.booking().id()).status());
            assertEquals("PENDING", bookings.lookup(owner, "booking-key").booking().status());
        } finally { clean(f); }
    }
    @Test void bookingDeadlineAndConcurrentDifferentKeys() throws Exception {
        Fixture f = fixture(); UUID owner = UUID.randomUUID();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var hold = reservations.hold(f.show(), owner, f.seats());
            CountDownLatch start = new CountDownLatch(1);
            java.util.function.Function<String, com.ticketlock.booking.dto.BookingOutcome> attempt = key -> {
                try { start.await(); return bookings.create(owner, key, hold.id(), "trace"); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
            };
            var a = pool.submit(() -> attempt.apply("race-a")); var b = pool.submit(() -> attempt.apply("race-b")); start.countDown();
            var first = a.get(10, TimeUnit.SECONDS); var second = b.get(10, TimeUnit.SECONDS);
            assertEquals(java.util.Set.of(201,409), java.util.Set.of(first.httpStatus(),second.httpStatus()));
            var winner = first.booking() != null ? first.booking() : second.booking();
            var deadlineService = new com.ticketlock.booking.service.BookingService(bookingRepository, bookingRequestRepository, bookingReservationAccess, Clock.fixed(hold.expiresAt(), ZoneOffset.UTC), transactionManager);
            assertEquals("EXPIRED", deadlineService.get(owner, winner.id()).status());
            assertEquals("HELD", reservationWrites.lockReservation(hold.id()).orElseThrow().status());
        } finally { clean(f); }
    }

    @Test void bookingHttpChecksCsrfInputAndOwner() throws Exception {
        Fixture f = fixture(); UUID owner = UUID.randomUUID(), other = UUID.randomUUID();
        try {
            var hold = reservations.hold(f.show(), owner, f.seats());
            var cookie = mvc.perform(get("/api/auth/csrf")).andReturn().getResponse().getCookie("XSRF-TOKEN");
            String body = "{\"reservationId\":\"" + hold.id() + "\"}";
            mvc.perform(post("/api/v1/bookings").with(user(owner.toString()).roles("CUSTOMER")).header("Idempotency-Key", "api-key").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
            mvc.perform(post("/api/v1/bookings").with(user(owner.toString()).roles("CUSTOMER")).cookie(cookie).header("X-XSRF-TOKEN", cookie.getValue()).header("Idempotency-Key", "api-key").contentType(MediaType.APPLICATION_JSON).content(body.replace("}", ",\"total\":1}"))).andExpect(status().isBadRequest());
            mvc.perform(post("/api/v1/bookings").with(user(other.toString()).roles("CUSTOMER")).cookie(cookie).header("X-XSRF-TOKEN", cookie.getValue()).header("Idempotency-Key", "other").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
            mvc.perform(post("/api/v1/bookings").with(user(owner.toString()).roles("CUSTOMER")).cookie(cookie).header("X-XSRF-TOKEN", cookie.getValue()).header("Idempotency-Key", "api-key").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING"));
            mvc.perform(get("/api/v1/booking-requests").with(user(owner.toString()).roles("CUSTOMER")).header("Idempotency-Key", "api-key")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"));
            mvc.perform(get("/api/v1/bookings").with(user(owner.toString()).roles("CUSTOMER"))).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
            mvc.perform(post("/api/auth/logout").with(user(owner.toString()).roles("CUSTOMER")).cookie(cookie).header("X-XSRF-TOKEN", cookie.getValue())).andExpect(status().isNoContent());
            mvc.perform(get("/api/v1/bookings").with(user(owner.toString()).roles("CUSTOMER"))).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        } finally { clean(f); }
    }
    @Test void cannotCreateBookingAtDeadline() {
        Fixture f = fixture(); UUID owner = UUID.randomUUID();
        try {
            var hold = reservations.hold(f.show(), owner, f.seats());
            var service = new com.ticketlock.booking.service.BookingService(bookingRepository, bookingRequestRepository, bookingReservationAccess, Clock.fixed(hold.expiresAt(), ZoneOffset.UTC), transactionManager);
            assertEquals("RESERVATION_UNAVAILABLE", service.create(owner, "deadline", hold.id(), "trace").error().code());
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM bookings WHERE reservation_id=?", Integer.class, hold.id()));
        } finally { clean(f); }
    }

    @Test void recoveryBlocksWriteApisWithHttp503AndProcessesMultipleBatches() throws Exception {
        Fixture f = fixture(List.of("A1", "A2", "A3", "A4"));
        UUID owner = UUID.randomUUID();
        try {
            var hold1 = reservations.hold(f.show(), owner, List.of(f.seats().get(0)));
            var hold2 = reservations.hold(f.show(), owner, List.of(f.seats().get(1)));
            var hold3 = reservations.hold(f.show(), owner, List.of(f.seats().get(2)));
            var activeHold = reservations.hold(f.show(), owner, List.of(f.seats().get(3)));
            var past = java.sql.Timestamp.from(Instant.now().minusSeconds(5));
            for (var expired : List.of(hold1, hold2, hold3)) {
                jdbc.update("UPDATE reservations SET created_at=?, expires_at=? WHERE id=?",
                        java.sql.Timestamp.from(Instant.now().minusSeconds(605)), past, expired.id());
                jdbc.update("UPDATE show_seats SET hold_expires_at=? WHERE reservation_id=?", past, expired.id());
            }

            var csrfCookie = mvc.perform(get("/api/auth/csrf")).andReturn().getResponse().getCookie("XSRF-TOKEN");
            assertNotNull(csrfCookie);
            var customer = user(owner.toString()).roles("CUSTOMER");

            recoveryState.beginRecovery();
            try {
                mvc.perform(post("/api/v1/reservations").with(customer).cookie(csrfCookie)
                        .header("X-XSRF-TOKEN", csrfCookie.getValue()).header("Idempotency-Key", "rec-hold")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"showId\":\"" + f.show() + "\",\"showSeatIds\":[\"" + f.seats().get(0) + "\"]}"))
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.code").value("RECOVERY_IN_PROGRESS"))
                        .andExpect(jsonPath("$.traceId").isNotEmpty());
                mvc.perform(delete("/api/v1/reservations/" + activeHold.id()).with(customer).cookie(csrfCookie)
                        .header("X-XSRF-TOKEN", csrfCookie.getValue()).header("X-Reservation-Version", "0"))
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.code").value("RECOVERY_IN_PROGRESS"));
                mvc.perform(post("/api/v1/bookings").with(customer).cookie(csrfCookie)
                        .header("X-XSRF-TOKEN", csrfCookie.getValue()).header("Idempotency-Key", "rec-book")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reservationId\":\"" + activeHold.id() + "\"}"))
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.code").value("RECOVERY_IN_PROGRESS"));
                mvc.perform(get("/api/v1/reservations/" + activeHold.id()).with(customer))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("HELD"));
            } finally {
                recoveryState.completeRecovery();
            }

            var failingWrites = new ReservationWriteRepository(jdbc) {
                @Override public List<Candidate> findDue(Instant now, int limit) { throw new IllegalStateException("db down"); }
            };
            var failingRunner = new ReservationRecoveryRunner(recoveryState,
                    new ReservationLifecycleService(failingWrites, Clock.systemUTC(), transactionManager, 2, recoveryState));
            assertThrows(IllegalStateException.class, failingRunner::recover);
            assertFalse(recoveryState.isReady());

            var batchedRunner = new ReservationRecoveryRunner(recoveryState,
                    new ReservationLifecycleService(reservationWrites, Clock.systemUTC(), transactionManager, 2, recoveryState));
            batchedRunner.recover();

            assertTrue(recoveryState.isReady());
            for (var expired : List.of(hold1, hold2, hold3)) {
                assertEquals("EXPIRED", jdbc.queryForObject("SELECT status FROM reservations WHERE id=?", String.class, expired.id()));
            }
            assertEquals("HELD", jdbc.queryForObject("SELECT status FROM reservations WHERE id=?", String.class, activeHold.id()));
            assertEquals(3, jdbc.queryForObject("SELECT count(*) FROM show_seats WHERE show_id=? AND status='AVAILABLE'", Integer.class, f.show()));
        } finally {
            recoveryState.completeRecovery();
            clean(f);
        }
    }

    @Test void reservationAndBookingHttpEndpointsReturn202ConflictAndPagination() throws Exception {
        Fixture f = fixture(List.of("A1", "A2", "A3"));
        UUID owner = UUID.randomUUID(), other = UUID.randomUUID();
        CountDownLatch showLocked = new CountDownLatch(1), unlock = new CountDownLatch(1);
        try {
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                try {
                    var csrfCookie = mvc.perform(get("/api/auth/csrf")).andReturn().getResponse().getCookie("XSRF-TOKEN");
            assertNotNull(csrfCookie);
            var customer = user(owner.toString()).roles("CUSTOMER");

            var hold = reservations.hold(f.show(), other, List.of(f.seats().get(0)));
            String conflictBody = "{\"showId\":\"" + f.show() + "\",\"showSeatIds\":[\"" + f.seats().get(0) + "\"]}";
            mvc.perform(post("/api/v1/reservations").with(customer).cookie(csrfCookie)
                    .header("X-XSRF-TOKEN", csrfCookie.getValue()).header("Idempotency-Key", "http-res-conflict")
                    .contentType(MediaType.APPLICATION_JSON).content(conflictBody))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("SEAT_UNAVAILABLE"));
            mvc.perform(post("/api/v1/reservations").with(customer).cookie(csrfCookie)
                    .header("X-XSRF-TOKEN", csrfCookie.getValue()).header("Idempotency-Key", "http-res-conflict")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"showId\":\"" + f.show() + "\",\"showSeatIds\":[\"" + f.seats().get(1) + "\"]}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

            var blocker = pool.submit(() -> transactions.executeWithoutResult(s -> {
                jdbc.queryForObject("SELECT id FROM shows WHERE id=? FOR UPDATE", UUID.class, f.show());
                showLocked.countDown();
                try { if (!unlock.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            }));
            assertTrue(showLocked.await(5, TimeUnit.SECONDS));
            String pendingKey = "http-pending-" + UUID.randomUUID();
            String pendingBody = "{\"showId\":\"" + f.show() + "\",\"showSeatIds\":[\"" + f.seats().get(1) + "\"]}";
            var inFlight = pool.submit(() -> requests.create(owner, pendingKey, f.show(), List.of(f.seats().get(1)), "trace"));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            int waiting = 0;
            while (System.nanoTime() < deadline) {
                waiting = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE 'SELECT status FROM shows WHERE id = %'", Integer.class);
                if (waiting > 0) break;
                Thread.sleep(10);
            }
            assertTrue(waiting > 0);
            mvc.perform(post("/api/v1/reservations").with(customer).cookie(csrfCookie)
                    .header("X-XSRF-TOKEN", csrfCookie.getValue()).header("Idempotency-Key", pendingKey)
                    .contentType(MediaType.APPLICATION_JSON).content(pendingBody))
                    .andExpect(status().isAccepted())
                    .andExpect(header().string("Retry-After", "1"))
                    .andExpect(jsonPath("$.status").value("PENDING"));
            mvc.perform(get("/api/v1/reservation-requests").with(customer).header("Idempotency-Key", pendingKey))
                    .andExpect(status().isAccepted())
                    .andExpect(header().string("Retry-After", "1"))
                    .andExpect(jsonPath("$.status").value("PENDING"));
            unlock.countDown();
            blocker.get(10, TimeUnit.SECONDS);
            inFlight.get(10, TimeUnit.SECONDS);

            var holdA = reservations.hold(f.show(), owner, List.of(f.seats().get(2)));
            mvc.perform(post("/api/v1/bookings").with(customer).cookie(csrfCookie)
                    .header("X-XSRF-TOKEN", csrfCookie.getValue()).header("Idempotency-Key", "book-404")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"reservationId\":\"" + UUID.randomUUID() + "\"}"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("NOT_FOUND"));
            mvc.perform(post("/api/v1/bookings").with(customer).cookie(csrfCookie)
                    .header("X-XSRF-TOKEN", csrfCookie.getValue()).header("Idempotency-Key", "book-1")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"reservationId\":\"" + holdA.id() + "\"}"))
                    .andExpect(status().isCreated());
            mvc.perform(post("/api/v1/bookings").with(customer).cookie(csrfCookie)
                    .header("X-XSRF-TOKEN", csrfCookie.getValue()).header("Idempotency-Key", "book-2")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"reservationId\":\"" + holdA.id() + "\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("BOOKING_EXISTS"));

            assertEquals(Result.APPLIED, lifecycleAt(hold.createdAt()).release(hold.id(), hold.version()));
            var holdC = reservations.hold(f.show(), owner, List.of(f.seats().get(0)));
            mvc.perform(post("/api/v1/bookings").with(customer).cookie(csrfCookie)
                    .header("X-XSRF-TOKEN", csrfCookie.getValue()).header("Idempotency-Key", "book-3")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"reservationId\":\"" + holdC.id() + "\"}"))
                    .andExpect(status().isCreated());
            mvc.perform(get("/api/v1/bookings?page=0&size=1").with(customer))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.totalElements").value(2));
            mvc.perform(get("/api/v1/bookings?page=1&size=1").with(customer))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.totalElements").value(2));
            mvc.perform(get("/api/v1/bookings?page=-1").with(customer))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            mvc.perform(get("/api/v1/bookings?size=101").with(customer))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
                } finally {
                    unlock.countDown();
                }
            }
        } finally {
            jdbc.update("DELETE FROM booking_requests WHERE owner_id=?", owner);
            jdbc.update("DELETE FROM reservation_requests WHERE owner_id=?", owner);
            clean(f);
        }
    }

    @Test void bookingCommitFailureRollsBackAndLostResponseAfterCommitReplaysSameBooking() {
        Fixture f = fixture();
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String function = "test_crash_book_fail_" + suffix, trigger = "test_crash_book_trigger_" + suffix;
        UUID owner = UUID.randomUUID();
        try {
            var hold = reservations.hold(f.show(), owner, f.seats());
            jdbc.execute("CREATE FUNCTION " + function + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                    + "IF NEW.owner_id = '" + owner + "'::uuid THEN RAISE EXCEPTION 'injected booking pre-commit failure'; END IF; RETURN NEW; END $$");
            jdbc.execute("CREATE CONSTRAINT TRIGGER " + trigger + " AFTER INSERT ON booking_requests DEFERRABLE INITIALLY DEFERRED "
                    + "FOR EACH ROW EXECUTE FUNCTION " + function + "()");
            assertThrows(org.springframework.orm.jpa.JpaSystemException.class,
                    () -> bookings.create(owner, "book-before-" + UUID.randomUUID(), hold.id(), "before"));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM bookings WHERE reservation_id=?", Integer.class, hold.id()));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM booking_requests WHERE owner_id=?", Integer.class, owner));
            jdbc.execute("DROP TRIGGER " + trigger + " ON booking_requests");
            jdbc.execute("DROP FUNCTION " + function + "()");

            String afterKey = "book-after-" + UUID.randomUUID();
            assertThrows(SimulatedCrash.class, () -> {
                var committed = bookings.create(owner, afterKey, hold.id(), "after");
                assertEquals("COMPLETED", committed.status());
                throw new SimulatedCrash();
            });
            UUID committedBookingId = jdbc.queryForObject("SELECT booking_id FROM booking_requests WHERE owner_id=?", UUID.class, owner);
            var replay = bookings.create(owner, afterKey, hold.id(), "retry");
            assertEquals("COMPLETED", replay.status());
            assertEquals(committedBookingId, replay.booking().id());
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM bookings WHERE reservation_id=?", Integer.class, hold.id()));
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS " + trigger + " ON booking_requests");
            jdbc.execute("DROP FUNCTION IF EXISTS " + function + "()");
            jdbc.update("DELETE FROM booking_requests WHERE owner_id=?", owner);
            clean(f);
        }
    }
}
