package ru.mirea.vrarena;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PostgresWorkflowTest {
    private static final Instant SLOT = Instant.parse("2026-12-15T15:00:00Z");
    private String baseUrl;
    private String user;
    private String password;
    private String schema;
    private String url;
    private ArenaDatabase db;
    private long client;
    private long arena;
    private long secondArena;
    private long game;
    private long tariff;
    private long prepaidTariff;

    @BeforeEach
    void startWithEmptySchema() throws SQLException {
        baseUrl = System.getenv("VR_ARENA_TEST_DB_URL");
        assumeTrue(baseUrl != null && !baseUrl.isBlank(), "Set VR_ARENA_TEST_DB_URL to a disposable PostgreSQL database");
        user = System.getenv("VR_ARENA_DB_USER");
        password = System.getenv("VR_ARENA_DB_PASSWORD");
        String generated = "vr_workflow_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(baseUrl, user, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + generated);
        }
        schema = generated;
        url = baseUrl + (baseUrl.contains("?") ? "&" : "?") + "currentSchema=" + schema + ",public";
        db = connect();
        assertTrue(db.migrate());
        assertFalse(connect().migrate());
        db.seedDemo();
        connect().seedDemo();
        assertEquals(2, scalar("SELECT count(*) FROM arena"));
        assertEquals(10, scalar("SELECT count(*) FROM equipment_set"));
        client = scalar("SELECT client_id FROM client");
        game = scalar("SELECT game_id FROM game");
        arena = scalar("SELECT min(arena_id) FROM arena");
        secondArena = scalar("SELECT max(arena_id) FROM arena");
        tariff = scalar("SELECT tariff_id FROM tariff WHERE NOT prepayment_required");
        prepaidTariff = scalar("SELECT tariff_id FROM tariff WHERE prepayment_required");
        assertEquals(1, tariff);
        assertEquals(2, prepaidTariff);
    }

    @AfterEach
    void removeTestSchema() throws SQLException {
        if (schema == null) return;
        try (var connection = DriverManager.getConnection(baseUrl, user, password);
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @Test
    void operatorFlowCanContinueThroughFreshConnections() throws SQLException {
        PostgresBookings bookings = bookingsAt(-120);
        var first = bookings.create(client, arena, game, tariff, SLOT, 2, 0);
        assertNotNull(first.id());
        var blocked = bookings.create(client, arena, game, tariff, at(10), 2, 0);
        assertNull(blocked.id());
        assertEquals(BookingService.SlotCode.CONFLICT, blocked.decision().slot().code());
        assertEquals(first.id(), blocked.decision().slot().conflict());
        assertEquals(at(70), blocked.decision().alternatives().get(0));

        var second = bookings.create(client, arena, game, tariff, at(90), 2, 0);
        assertNotNull(bookings.move(second.id(), secondArena, at(100), "Перенос группы").id());
        assertEquals(0, bookings.close(second.id(), false, "Отмена клиента"));
        assertEquals(2, scalar("SELECT count(*) FROM booking_equipment"));

        var start = sessionsAt(2).start(first.id());
        assertEquals(at(62), start.plannedEnd());
        assertEquals(first.decision().slot().kits(), start.equipment());
        assertEquals(SessionService.TimeState.ENDING_SOON, sessionsAt(58).time(start.id()).state());
        assertEquals(2, sessionsAt(64).time(start.id()).overtimeMin());
        long faulty = start.equipment().get(0);
        long unaffected = start.equipment().get(1);
        var replacement = sessionsAt(20).replace(start.id(), faulty);
        assertTrue(replacement.faultRecorded());
        assertNotNull(replacement.replacementId());

        assertEquals(7, sessionsAt(69).finish(start.id()).overtimeMin());
        assertThrows(IllegalArgumentException.class, () -> sessionsAt(70).returnEquipment(start.id(), Map.of(unaffected, "ok")));
        assertEquals(2, scalar("SELECT count(*) FROM session_equipment WHERE returned_at IS NULL"));
        assertEquals(List.of(unaffected, replacement.replacementId()), sessionsAt(70).returnEquipment(start.id(),
                Map.of(unaffected, "ok", replacement.replacementId(), "damaged")));
        sessionsAt(71).changeEquipment(unaffected, EquipmentStatus.SERVICING, "Зарядка");
        sessionsAt(72).changeEquipment(unaffected, EquipmentStatus.AVAILABLE, "Готов к выдаче");

        assertEquals(7, sessionsAt(73).report(start.id()).overtimeMin());
        assertEquals(0, scalar("SELECT count(*) FROM booking_equipment"));
        assertEquals(0, scalar("SELECT count(*) FROM session_equipment WHERE returned_at IS NULL"));
        assertEquals(4, scalar("SELECT count(*) FROM booking_history"));
        assertEquals(8, scalar("SELECT count(*) FROM equipment_status_log"));
        assertTrue(output("schedule", Long.toString(arena), "2026-12-15").contains("status=COMPLETED"));
        assertTrue(output("booking-history", Long.toString(second.id())).contains("event_type=RESCHEDULED"));
        assertTrue(output("issues", Long.toString(start.id())).contains("return_condition=damaged"));
    }

    @Test
    void prepaymentAndNoShowGuardLeaveConsistentState() throws SQLException {
        var before = bookingsAt(-60);
        assertThrows(IllegalArgumentException.class, () -> before.create(client, arena, game, prepaidTariff, SLOT, 2, 0));
        assertEquals(0, scalar("SELECT count(*) FROM booking"));
        assertEquals(0, scalar("SELECT count(*) FROM booking_history"));
        long id = before.create(client, arena, game, prepaidTariff, SLOT, 2, 10_000).id();
        long cancelled = before.create(client, secondArena, game, prepaidTariff, SLOT, 2, 10_000).id();
        assertEquals(10_000, before.close(cancelled, false, "Отмена клиента"));
        assertThrows(IllegalStateException.class, () -> sessionsAt(-1).start(id));
        var beforeNoShow = new PostgresBookings(connect(), Clock.fixed(at(15).minusSeconds(1), ZoneOffset.UTC));
        assertThrows(IllegalStateException.class, () -> beforeNoShow.close(id, true, "Неявка"));
        assertThrows(IllegalStateException.class, () -> sessionsAt(15).start(id));
        assertEquals(10_000, bookingsAt(15).close(id, true, "Неявка"));
        assertEquals(0, scalar("SELECT count(*) FROM session"));
        assertEquals(0, scalar("SELECT count(*) FROM booking_equipment"));
        assertTrue(output("booking-history", Long.toString(id)).contains("event_type=NO_SHOW"));
    }

    @Test
    void failedHistoryWriteRollsBackMoveAndReservations() throws SQLException {
        var service = bookingsAt(-60);
        long id = service.create(client, arena, game, tariff, SLOT, 2, 0).id();
        assertThrows(SQLException.class, () -> service.move(id, secondArena, at(80), "x".repeat(201)));
        assertEquals(arena, scalar("SELECT arena_id FROM booking"));
        assertEquals(2, scalar("SELECT count(*) FROM booking_equipment WHERE arena_id = " + arena));
        assertEquals(1, scalar("SELECT count(*) FROM booking_history"));
    }

    @Test
    void concurrentOperatorRequestsConfirmOnlyOneBooking() throws Exception {
        var workers = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try {
            var first = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return bookingsAt(-20).create(client, arena, game, tariff, SLOT, 2, 0);
            });
            var second = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return bookingsAt(-20).create(client, arena, game, tariff, at(5), 2, 0);
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            var results = List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
            assertEquals(1, results.stream().filter(result -> result.id() != null).count());
            assertEquals(1, results.stream().filter(result -> result.decision().slot().code() == BookingService.SlotCode.CONFLICT).count());
            assertEquals(1, scalar("SELECT count(*) FROM booking"));
            assertEquals(2, scalar("SELECT count(*) FROM booking_equipment"));
            assertEquals(1, scalar("SELECT count(*) FROM booking_history"));
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void slotBoundaryAndInvalidInputsAreCheckedInApplication() throws SQLException {
        var service = bookingsAt(-60);
        var first = service.create(client, arena, game, tariff, SLOT, 2, 0);
        assertNotNull(first.id());
        assertEquals(2, scalar("SELECT count(*) FROM booking_equipment"));
        var overlap = service.check(arena, game, tariff, at(69), 2);
        assertEquals(BookingService.SlotCode.CONFLICT, overlap.slot().code());
        assertEquals(at(84), overlap.alternatives().get(0));
        assertTrue(service.check(arena, game, tariff, at(70), 2).slot().available());
        assertTrue(service.check(secondArena, game, tariff, at(69), 2).slot().available());

        assertEquals(BookingService.SlotCode.PLAYERS_OUT_OF_RANGE,
                service.create(client, arena, game, tariff, at(70), 7, 0).decision().slot().code());
        assertEquals(BookingService.SlotCode.IN_THE_PAST,
                service.create(client, arena, game, tariff, at(-61), 2, 0).decision().slot().code());
        connect().transaction(connection -> ArenaDatabase.update(connection,
                "UPDATE arena SET is_active = FALSE WHERE arena_id = ?", secondArena));
        assertEquals(BookingService.SlotCode.INVALID_INPUT,
                service.create(client, secondArena, game, tariff, at(70), 2, 0).decision().slot().code());

        for (long equipment : ids("SELECT equipment_id FROM equipment_set WHERE arena_id = " + arena + " ORDER BY equipment_id LIMIT 5")) {
            sessionsAt(-40).changeEquipment(equipment, EquipmentStatus.FAULTY, "Подготовка теста дефицита");
        }
        var shortage = service.create(client, arena, game, tariff, at(70), 2, 0);
        assertEquals(BookingService.SlotCode.NOT_ENOUGH_KITS, shortage.decision().slot().code());
        assertTrue(shortage.decision().alternatives().isEmpty());
        assertEquals(1, scalar("SELECT count(*) FROM booking"));
        assertEquals(1, scalar("SELECT count(*) FROM booking_history"));
        assertEquals(2, scalar("SELECT count(*) FROM booking_equipment"));
    }

    @Test
    void refusedMoveAndSameSlotPreserveHistoryThenCancelReopensSlot() throws SQLException {
        var service = bookingsAt(-60);
        long first = service.create(client, arena, game, tariff, SLOT, 2, 0).id();
        var second = service.create(client, arena, game, tariff, at(90), 2, 0);
        long id = second.id();
        var rejected = service.move(id, arena, at(5), "Занятый слот");
        assertNull(rejected.id());
        assertEquals(first, rejected.decision().slot().conflict());
        assertFalse(rejected.decision().alternatives().isEmpty());
        assertEquals(id, service.move(id, arena, at(90), "То же время").id());
        assertEquals(1, scalar("SELECT count(*) FROM booking_history WHERE booking_id = " + id));
        assertEquals(second.decision().slot().kits(),
                ids("SELECT equipment_id FROM booking_equipment WHERE booking_id = " + id + " ORDER BY equipment_id"));

        assertEquals(id, service.move(id, secondArena, at(5), "Другая площадка").id());
        assertTrue(service.check(arena, game, tariff, at(90), 2).slot().available());
        assertEquals(2, scalar("SELECT count(*) FROM booking_equipment WHERE booking_id = " + id + " AND arena_id = " + secondArena));
        assertEquals(1, scalar("SELECT count(*) FROM booking_history WHERE booking_id = " + id
                + " AND event_type = 'RESCHEDULED' AND old_arena_id = " + arena + " AND new_arena_id = " + secondArena
                + " AND old_start_at = TIMESTAMPTZ '2026-12-15 16:30:00+00' AND new_start_at = TIMESTAMPTZ '2026-12-15 15:05:00+00'"));
        service.close(id, false, "Отмена");
        assertTrue(service.check(secondArena, game, tariff, at(5), 2).slot().available());
        assertEquals(0, scalar("SELECT count(*) FROM booking_equipment WHERE booking_id = " + id));
        assertEquals(3, scalar("SELECT count(*) FROM booking_history WHERE booking_id = " + id));
    }

    @Test
    void runningTimeOnWholeMinuteBoundariesAndRepeatedCompletion() throws SQLException {
        long session = createAndStart();
        var beforeWarning = new PostgresSessions(connect(), Clock.fixed(at(57).minusMillis(500), ZoneOffset.UTC));
        assertEquals(SessionService.TimeState.RUNNING, beforeWarning.time(session).state());
        assertEquals(SessionService.TimeState.ENDING_SOON, sessionsAt(57).time(session).state());
        assertEquals(SessionService.TimeState.TIME_UP, sessionsAt(62).time(session).state());
        assertEquals(0, sessionsAt(62).time(session).overtimeMin());
        assertEquals(2, sessionsAt(64).time(session).overtimeMin());
        var report = sessionsAt(69).finish(session);
        assertEquals(at(62), report.plannedEnd());
        assertEquals(at(69), report.actualEnd());
        assertEquals(67, report.actualMin());
        assertEquals(7, report.overtimeMin());
        assertEquals(report, sessionsAt(71).report(session));
        assertEquals(SessionService.TimeState.COMPLETED, sessionsAt(71).time(session).state());
        assertThrows(IllegalStateException.class, () -> sessionsAt(71).finish(session));
        assertThrows(IllegalStateException.class, () -> bookingsAt(71).close(1, true, "Неявка после сеанса"));
    }

    @Test
    void warningRemainsActiveUntilExactPlannedEnd() throws SQLException {
        long session = createAndStart();
        var nearEnd = new PostgresSessions(connect(), Clock.fixed(at(62).minusMillis(500), ZoneOffset.UTC));
        var state = nearEnd.time(session);
        assertEquals(0, state.overtimeMin());
        assertEquals(SessionService.TimeState.ENDING_SOON, state.state(), "19:01:59.500 по Москве, плановое окончание 19:02:00.000");
    }

    @Test
    void runtimeOvertimeWholeMinutesMatchSavedReport() throws SQLException {
        long session = createAndStart();
        assertEquals(1, sessionsAt(63).time(session).overtimeMin());
        var nearMinute = new PostgresSessions(connect(), Clock.fixed(at(63).minusMillis(500), ZoneOffset.UTC));
        var state = nearMinute.time(session);
        var report = nearMinute.finish(session);
        assertEquals(SessionService.TimeState.TIME_UP, state.state());
        assertEquals(0, report.overtimeMin());
        assertEquals(report.overtimeMin(), state.overtimeMin(), "19:02:59.500 по Москве, фактическое превышение 59,5 секунды");
    }

    @Test
    void changedArenaPreparationAffectsNewBookingOnly() throws SQLException {
        var service = bookingsAt(-60);
        long first = service.create(client, arena, game, tariff, SLOT, 2, 0).id();
        connect().transaction(connection -> ArenaDatabase.update(connection,
                "UPDATE arena SET prep_min = 20 WHERE arena_id = ?", arena));
        assertEquals(BookingService.SlotCode.CONFLICT, service.check(arena, game, tariff, at(69), 2).slot().code());
        long second = service.create(client, arena, game, tariff, at(70), 2, 0).id();
        assertEquals(10, scalar("SELECT prep_min FROM booking WHERE booking_id = " + first));
        assertEquals(20, scalar("SELECT prep_min FROM booking WHERE booking_id = " + second));
        assertEquals(BookingService.SlotCode.CONFLICT, service.check(arena, game, tariff, at(149), 2).slot().code());
        assertTrue(service.check(arena, game, tariff, at(150), 2).slot().available());
    }

    @Test
    void failedStartPreservesAllReservationsAndRetryIssuesOnSameArena() throws SQLException {
        long booking = bookingsAt(-60).create(client, arena, game, tariff, SLOT, 6, 0).id();
        long faulty = scalar("SELECT min(equipment_id) FROM equipment_set WHERE arena_id = " + arena);
        sessionsAt(0).changeEquipment(faulty, EquipmentStatus.FAULTY, "Неисправен перед стартом");
        assertThrows(IllegalStateException.class, () -> sessionsAt(1).start(booking));
        assertEquals(0, scalar("SELECT count(*) FROM session"));
        assertEquals(0, scalar("SELECT count(*) FROM session_equipment"));
        assertEquals(6, scalar("SELECT count(*) FROM booking_equipment"));
        sessionsAt(2).changeEquipment(faulty, EquipmentStatus.SERVICING, "В ремонт");
        sessionsAt(3).changeEquipment(faulty, EquipmentStatus.AVAILABLE, "Исправен");
        var started = sessionsAt(4).start(booking);
        assertEquals(ids("SELECT equipment_id FROM equipment_set WHERE arena_id = " + arena + " ORDER BY equipment_id"),
                started.equipment());
        assertEquals(0, scalar("SELECT count(*) FROM booking_equipment"));
        assertEquals(6, scalar("SELECT count(*) FROM session_equipment WHERE returned_at IS NULL"));
    }

    @Test
    void faultWithoutReplacementIsRecordedAndCannotBeRepeated() throws SQLException {
        long booking = bookingsAt(-60).create(client, arena, game, tariff, SLOT, 6, 0).id();
        var started = sessionsAt(2).start(booking);
        long faulty = started.equipment().get(0);
        var outcome = sessionsAt(18).replace(started.id(), faulty);
        assertTrue(outcome.faultRecorded());
        assertNull(outcome.replacementId());
        assertEquals("NO_REPLACEMENT", outcome.reason());
        assertEquals(1, scalar("SELECT count(*) FROM session_equipment WHERE return_condition = 'damaged'"));
        assertEquals(5, scalar("SELECT count(*) FROM session_equipment WHERE returned_at IS NULL"));
        assertEquals(4, scalar("SELECT count(*) FROM equipment_set WHERE arena_id = " + secondArena + " AND status = 'AVAILABLE'"));
        assertThrows(IllegalArgumentException.class, () -> sessionsAt(19).replace(started.id(), faulty));
        assertEquals(1, scalar("SELECT count(*) FROM equipment_status_log WHERE new_status = 'FAULTY'"));
    }

    @Test
    void incompleteReturnAndIllegalStatusDoNotChangeIssuesOrJournal() throws SQLException {
        long booking = bookingsAt(-60).create(client, arena, game, tariff, SLOT, 2, 0).id();
        var started = sessionsAt(2).start(booking);
        long good = started.equipment().get(0);
        long damaged = started.equipment().get(1);
        sessionsAt(40).finish(started.id());
        assertThrows(IllegalArgumentException.class, () -> sessionsAt(41).returnEquipment(started.id(), Map.of(good, "ok")));
        assertEquals(2, scalar("SELECT count(*) FROM session_equipment WHERE returned_at IS NULL"));
        assertEquals(2, scalar("SELECT count(*) FROM equipment_status_log"));
        assertEquals(started.equipment(), sessionsAt(42).returnEquipment(started.id(), Map.of(good, "ok", damaged, "damaged")));
        assertEquals(0, scalar("SELECT count(*) FROM session_equipment WHERE returned_at IS NULL"));
        assertThrows(IllegalStateException.class, () -> sessionsAt(43).returnEquipment(started.id(), Map.of(good, "ok", damaged, "damaged")));
        assertThrows(IllegalStateException.class, () -> sessionsAt(43).changeEquipment(good, EquipmentStatus.AVAILABLE, "Пропуск обслуживания"));
        assertEquals(4, scalar("SELECT count(*) FROM equipment_status_log"));
        assertEquals(1, scalar("SELECT count(*) FROM equipment_set WHERE equipment_id = " + damaged + " AND status = 'FAULTY'"));
        sessionsAt(44).changeEquipment(good, EquipmentStatus.SERVICING, "Обслуживание");
        sessionsAt(45).changeEquipment(good, EquipmentStatus.AVAILABLE, "Готов к выдаче");
        assertEquals(6, scalar("SELECT count(*) FROM equipment_status_log"));
        assertEquals(1, scalar("SELECT count(*) FROM equipment_set WHERE equipment_id = " + good + " AND status = 'AVAILABLE'"));
    }

    private long createAndStart() throws SQLException {
        long booking = bookingsAt(-60).create(client, arena, game, tariff, SLOT, 2, 0).id();
        return sessionsAt(2).start(booking).id();
    }

    private List<Long> ids(String query) throws SQLException {
        return connect().transaction(connection -> ArenaDatabase.rows(connection, query, row -> row.getLong(1)));
    }

    private ArenaDatabase connect() { return new ArenaDatabase(url, user, password); }
    private PostgresBookings bookingsAt(int minutes) { return new PostgresBookings(connect(), clock(minutes)); }
    private PostgresSessions sessionsAt(int minutes) { return new PostgresSessions(connect(), clock(minutes)); }
    private static Instant at(int minutes) { return SLOT.plus(Duration.ofMinutes(minutes)); }
    private static Clock clock(int minutes) { return Clock.fixed(at(minutes), ZoneOffset.UTC); }

    private long scalar(String query) throws SQLException {
        return connect().transaction(connection -> ArenaDatabase.one(connection, query, row -> row.getLong(1)).orElseThrow());
    }

    private String output(String... args) throws SQLException {
        var bytes = new ByteArrayOutputStream();
        try (var stream = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            assertEquals(0, new ArenaConsole(connect(), clock(120), stream).run(args));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
