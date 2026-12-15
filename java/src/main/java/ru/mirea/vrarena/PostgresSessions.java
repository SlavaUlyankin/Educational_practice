package ru.mirea.vrarena;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static ru.mirea.vrarena.ArenaDatabase.*;

final class PostgresSessions {
    record StartResult(long id, Instant plannedEnd, List<Long> equipment) { }
    private record SessionRow(long booking, long arena, int duration, SessionStatus status,
                              Instant started, Instant ended) { }
    private record Kit(long id, long arena, EquipmentKind kind, EquipmentStatus status) { }
    private record Issue(long id, Kit kit) { }

    private final ArenaDatabase database;
    private final Clock clock;

    PostgresSessions(ArenaDatabase database, Clock clock) {
        this.database = database;
        this.clock = clock;
    }

    StartResult start(long bookingId) throws SQLException {
        return database.transaction(connection -> {
            PostgresBookings.BookingRow booking = PostgresBookings.lockedBooking(connection, bookingId, null);
            PostgresBookings.requireActive(booking);
            Instant at = now();
            if (at.isBefore(booking.start()) || !at.isBefore(booking.start().plus(Duration.ofMinutes(BookingService.NO_SHOW_WAIT_MIN)))) {
                throw new IllegalStateException("Старт возможен от начала слота до порога неявки в 15 минут");
            }
            if (one(connection, "SELECT session_id FROM session WHERE arena_id = ? AND status = 'IN_PROGRESS'",
                    row -> row.getLong(1), booking.arenaId()).isPresent()) {
                throw new IllegalStateException("На площадке уже идёт другой сеанс");
            }
            List<Kit> kits = available(connection, booking.arenaId(), bookingId, null, booking.players());
            if (kits.size() != booking.players()) throw new IllegalStateException("Недостаточно исправных комплектов для старта");
            long sessionId = returningId(connection, "INSERT INTO session (booking_id, arena_id) VALUES (?, ?) RETURNING session_id",
                    bookingId, booking.arenaId());
            for (Kit kit : kits) issue(connection, sessionId, kit, at, "Выдан в сеанс");
            PostgresBookings.release(connection, bookingId);
            update(connection, "UPDATE session SET status = 'IN_PROGRESS', started_at = ? WHERE session_id = ?", at, sessionId);
            return new StartResult(sessionId, at.plus(Duration.ofMinutes(booking.duration())), kits.stream().map(Kit::id).toList());
        });
    }

    SessionService.TimeResult time(long id) throws SQLException {
        return database.transaction(connection -> {
            SessionRow session = session(connection, id);
            return SessionService.timeState(session.status(), session.started(), session.duration(), 5, now());
        });
    }

    SessionService.FinishReport finish(long id) throws SQLException {
        return database.transaction(connection -> {
            SessionRow session = lockedSession(connection, id);
            Instant at = now();
            if (session.status() != SessionStatus.IN_PROGRESS || !at.isAfter(session.started())) {
                throw new IllegalStateException("Завершить можно запущенный сеанс после момента его старта");
            }
            update(connection, "UPDATE session SET status = 'COMPLETED', actual_end_at = ? WHERE session_id = ?", at, id);
            update(connection, "UPDATE booking SET status = 'COMPLETED' WHERE booking_id = ?", session.booking());
            return SessionService.finishReport(session.started(), at, session.duration());
        });
    }

    SessionService.FinishReport report(long id) throws SQLException {
        return database.transaction(connection -> {
            SessionRow session = session(connection, id);
            if (session.status() != SessionStatus.COMPLETED) throw new IllegalStateException("Сеанс ещё не завершён");
            return SessionService.finishReport(session.started(), session.ended(), session.duration());
        });
    }

    EquipmentService.ReplaceOutcome replace(long id, long faultyId) throws SQLException {
        return database.transaction(connection -> {
            SessionRow session = lockedSession(connection, id);
            if (session.status() != SessionStatus.IN_PROGRESS) throw new IllegalStateException("Замена возможна во время сеанса");
            Issue fault = activeIssues(connection, id).stream().filter(issue -> issue.kit().id() == faultyId).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Комплект не выдан этому сеансу"));
            if (fault.kit().status() != EquipmentStatus.ISSUED) throw new IllegalStateException("Комплект не находится в выдаче");
            Instant at = now();
            closeIssue(connection, fault.id(), at, "damaged");
            transition(connection, fault.kit(), EquipmentStatus.FAULTY, at, "Неисправность во время сеанса");
            List<Kit> candidates = available(connection, session.arena(), session.booking(), fault.kit().kind(), 1);
            if (candidates.isEmpty()) return new EquipmentService.ReplaceOutcome(true, null, "NO_REPLACEMENT");
            Kit replacement = candidates.get(0);
            issue(connection, id, replacement, at, "Замена неисправного комплекта");
            return new EquipmentService.ReplaceOutcome(true, replacement.id(), "OK");
        });
    }

    List<Long> returnEquipment(long id, Map<Long, String> conditions) throws SQLException {
        return database.transaction(connection -> {
            SessionRow session = lockedSession(connection, id);
            if (session.status() != SessionStatus.COMPLETED) throw new IllegalStateException("Сначала завершите сеанс");
            List<Issue> issues = activeIssues(connection, id);
            if (issues.isEmpty()) throw new IllegalStateException("У сеанса нет открытых выдач");
            Set<Long> expected = issues.stream().map(issue -> issue.kit().id()).collect(Collectors.toSet());
            if (!conditions.keySet().equals(expected) || conditions.values().stream().anyMatch(value -> !Set.of("ok", "damaged").contains(value))) {
                throw new IllegalArgumentException("Укажите ok или damaged для каждого открытого комплекта: " + expected);
            }
            Instant at = now();
            for (Issue issue : issues) {
                String condition = conditions.get(issue.kit().id());
                EquipmentStatus target = condition.equals("ok") ? EquipmentStatus.RETURNED_PENDING : EquipmentStatus.FAULTY;
                closeIssue(connection, issue.id(), at, condition);
                transition(connection, issue.kit(), target, at, "Возврат из сеанса");
            }
            return issues.stream().map(issue -> issue.kit().id()).toList();
        });
    }

    void changeEquipment(long id, EquipmentStatus target, String comment) throws SQLException {
        database.transaction(connection -> {
            Kit original = equipment(connection, id);
            lockArenas(connection, original.arena(), original.arena());
            Kit kit = equipment(connection, id);
            if (kit.arena() != original.arena()) throw new IllegalStateException("Площадка комплекта изменилась. Повторите операцию");
            if (target == EquipmentStatus.ISSUED || one(connection, """
                    SELECT issue_id FROM session_equipment WHERE equipment_id = ? AND returned_at IS NULL
                    """, row -> row.getLong(1), id).isPresent()) {
                throw new IllegalStateException("Для выданного комплекта используйте возврат или замену");
            }
            transition(connection, kit, target, now(), comment);
            return null;
        });
    }

    private static SessionRow session(Connection connection, long id) throws SQLException {
        return one(connection, """
                SELECT s.*, b.duration_min FROM session s JOIN booking b USING (booking_id) WHERE s.session_id = ?
                """, row -> new SessionRow(row.getLong("booking_id"), row.getLong("arena_id"), row.getInt("duration_min"),
                SessionStatus.valueOf(row.getString("status")), instant(row, "started_at"), instant(row, "actual_end_at")), id)
                .orElseThrow(() -> new IllegalArgumentException("Сеанс не найден"));
    }

    private static SessionRow lockedSession(Connection connection, long id) throws SQLException {
        long arena = session(connection, id).arena();
        lockArenas(connection, arena, arena);
        return session(connection, id);
    }

    private static Kit equipment(Connection connection, long id) throws SQLException {
        return one(connection, "SELECT equipment_id, arena_id, kind, status FROM equipment_set WHERE equipment_id = ?",
                PostgresSessions::readKit, id).orElseThrow(() -> new IllegalArgumentException("Комплект не найден"));
    }

    private static Kit readKit(ResultSet row) throws SQLException {
        return new Kit(row.getLong("equipment_id"), row.getLong("arena_id"), EquipmentKind.valueOf(row.getString("kind")),
                EquipmentStatus.valueOf(row.getString("status")));
    }

    private static List<Kit> available(Connection connection, long arena, long booking, EquipmentKind kind, int limit)
            throws SQLException {
        return rows(connection, """
                SELECT k.equipment_id, k.arena_id, k.kind, k.status FROM equipment_set k
                LEFT JOIN booking_equipment r ON r.equipment_id = k.equipment_id AND r.booking_id = ?
                WHERE k.arena_id = ? AND k.status = 'AVAILABLE' AND k.kind = coalesce(?, k.kind)
                  AND NOT EXISTS (SELECT 1 FROM session_equipment i WHERE i.equipment_id = k.equipment_id AND i.returned_at IS NULL)
                ORDER BY (r.booking_id IS NOT NULL) DESC, k.equipment_id LIMIT ?
                """, PostgresSessions::readKit, booking, arena, kind == null ? null : kind.name(), limit);
    }

    private static List<Issue> activeIssues(Connection connection, long session) throws SQLException {
        return rows(connection, """
                SELECT i.issue_id, k.equipment_id, k.arena_id, k.kind, k.status FROM session_equipment i
                JOIN equipment_set k USING (equipment_id) WHERE i.session_id = ? AND i.returned_at IS NULL ORDER BY i.issue_id
                """, row -> new Issue(row.getLong("issue_id"), readKit(row)), session);
    }

    private static void issue(Connection connection, long session, Kit kit, Instant at, String comment) throws SQLException {
        transition(connection, kit, EquipmentStatus.ISSUED, at, comment);
        update(connection, "INSERT INTO session_equipment (session_id, equipment_id, arena_id, issued_at) VALUES (?, ?, ?, ?)",
                session, kit.id(), kit.arena(), at);
    }

    private static void closeIssue(Connection connection, long id, Instant at, String condition) throws SQLException {
        update(connection, "UPDATE session_equipment SET returned_at = ?, return_condition = ? WHERE issue_id = ?", at, condition, id);
    }

    private static void transition(Connection connection, Kit kit, EquipmentStatus target, Instant at, String comment)
            throws SQLException {
        if (!EquipmentService.canTransition(kit.status(), target)) {
            throw new IllegalStateException("Недопустимый переход комплекта %d: %s → %s".formatted(kit.id(), kit.status(), target));
        }
        update(connection, "UPDATE equipment_set SET status = ? WHERE equipment_id = ?", target.name(), kit.id());
        update(connection, """
                INSERT INTO equipment_status_log (equipment_id, old_status, new_status, changed_at, comment) VALUES (?, ?, ?, ?, ?)
                """, kit.id(), kit.status().name(), target.name(), at, comment);
    }

    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MILLIS); }
}
