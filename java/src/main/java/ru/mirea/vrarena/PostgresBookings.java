package ru.mirea.vrarena;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import ru.mirea.vrarena.BookingService.SlotCode;

import static ru.mirea.vrarena.ArenaDatabase.*;

final class PostgresBookings {
    record BookingRow(long gameId, long arenaId, Instant start, int duration, int prep, int players,
                      long prepaid, BookingStatus status, boolean hasSession) { }
    record Slot(SlotCode code, Long conflict, List<Long> kits) {
        boolean available() { return code == SlotCode.OK; }
    }
    record SlotDecision(Slot slot, List<Instant> alternatives) { }
    record BookingResult(Long id, SlotDecision decision) { }
    private record Request(Arena arena, Game game, Instant start, int duration, int prep, int players, long excludedId) {
        Instant end() { return start.plus(Duration.ofMinutes((long) duration + prep)); }
        Request at(Instant newStart) { return new Request(arena, game, newStart, duration, prep, players, excludedId); }
    }

    private final ArenaDatabase database;
    private final Clock clock;

    PostgresBookings(ArenaDatabase database, Clock clock) {
        this.database = database;
        this.clock = clock;
    }

    SlotDecision check(long arenaId, long gameId, long tariffId, Instant start, int players) throws SQLException {
        return database.transaction(connection -> {
            Tariff tariff = tariff(connection, tariffId, gameId);
            Arena arena = arena(connection, arenaId);
            return decide(connection, new Request(arena, game(connection, gameId), start,
                    tariff.durationMin(), arena.prepMin(), players, 0), now());
        });
    }

    BookingResult create(long clientId, long arenaId, long gameId, long tariffId, Instant start,
                         int players, long prepaid) throws SQLException {
        return database.transaction(connection -> {
            lockArenas(connection, arenaId, arenaId);
            Instant at = now();
            Tariff tariff = tariff(connection, tariffId, gameId);
            if (prepaid < 0 || tariff.prepaymentRequired() && prepaid == 0) {
                throw new IllegalArgumentException("Укажите фактически внесённую предоплату по тарифу");
            }
            if (one(connection, "SELECT client_id FROM client WHERE client_id = ?", row -> row.getLong(1), clientId).isEmpty()) {
                throw new IllegalArgumentException("Клиент не найден");
            }
            Arena arena = arena(connection, arenaId);
            Request request = new Request(arena, game(connection, gameId), start, tariff.durationMin(),
                    arena.prepMin(), players, 0);
            SlotDecision decision = decide(connection, request, at);
            if (!decision.slot().available()) return new BookingResult(null, decision);
            long id = returningId(connection, """
                    INSERT INTO booking (client_id, arena_id, game_id, tariff_id, start_at, duration_min,
                                         prep_min, players_count, prepaid_kopecks, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING booking_id
                    """, clientId, arenaId, gameId, tariffId, start, request.duration(), request.prep(), players, prepaid, at);
            reserve(connection, id, arenaId, decision.slot().kits());
            history(connection, id, BookingEventType.CREATED, at, null, start, null, arenaId, "Оформление брони");
            return new BookingResult(id, decision);
        });
    }

    BookingResult move(long id, long targetArena, Instant start, String reason) throws SQLException {
        return database.transaction(connection -> {
            BookingRow booking = lockedBooking(connection, id, targetArena);
            requireActive(booking);
            Instant at = now();
            if (!at.isBefore(booking.start())) throw new IllegalStateException("Перенос возможен до начала слота");
            if (start.equals(booking.start()) && targetArena == booking.arenaId()) {
                return new BookingResult(id, new SlotDecision(new Slot(SlotCode.OK, null, reservations(connection, id)), List.of()));
            }
            Arena arena = arena(connection, targetArena);
            int prep = targetArena == booking.arenaId() ? booking.prep() : arena.prepMin();
            Request request = new Request(arena, game(connection, booking.gameId()), start, booking.duration(), prep,
                    booking.players(), id);
            SlotDecision decision = decide(connection, request, at);
            if (!decision.slot().available()) return new BookingResult(null, decision);
            release(connection, id);
            update(connection, "UPDATE booking SET start_at = ?, arena_id = ?, prep_min = ? WHERE booking_id = ?",
                    start, targetArena, prep, id);
            reserve(connection, id, targetArena, decision.slot().kits());
            history(connection, id, BookingEventType.RESCHEDULED, at, booking.start(), start, booking.arenaId(), targetArena, reason);
            return new BookingResult(id, decision);
        });
    }

    long close(long id, boolean noShow, String reason) throws SQLException {
        return database.transaction(connection -> {
            BookingRow booking = lockedBooking(connection, id, null);
            requireActive(booking);
            Instant at = now();
            if (noShow && at.isBefore(booking.start().plus(Duration.ofMinutes(BookingService.NO_SHOW_WAIT_MIN)))) {
                throw new IllegalStateException("Для неявки нужно дождаться 15 минут от начала слота");
            }
            if (!noShow && !at.isBefore(booking.start())) throw new IllegalStateException("Отмена возможна до начала слота");
            BookingStatus status = noShow ? BookingStatus.NO_SHOW : BookingStatus.CANCELLED;
            BookingEventType event = noShow ? BookingEventType.NO_SHOW : BookingEventType.CANCELLED;
            release(connection, id);
            update(connection, "UPDATE booking SET status = ? WHERE booking_id = ?", status.name(), id);
            history(connection, id, event, at, booking.start(), null, booking.arenaId(), null, reason);
            return booking.prepaid();
        });
    }

    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MILLIS); }

    private static Arena arena(Connection connection, long id) throws SQLException {
        return one(connection, "SELECT name, capacity, prep_min, is_active FROM arena WHERE arena_id = ?",
                row -> new Arena(id, row.getString(1), row.getInt(2), row.getInt(3), row.getBoolean(4)), id)
                .orElseThrow(() -> new IllegalArgumentException("Площадка не найдена"));
    }

    private static Game game(Connection connection, long id) throws SQLException {
        return one(connection, "SELECT title, min_players, max_players, allows_group_merge FROM game WHERE game_id = ?",
                row -> new Game(id, row.getString(1), row.getInt(2), row.getInt(3), row.getBoolean(4)), id)
                .orElseThrow(() -> new IllegalArgumentException("Игра не найдена"));
    }

    private static Tariff tariff(Connection connection, long id, long gameId) throws SQLException {
        return one(connection, """
                SELECT game_id, name, duration_min, price_per_player_kopecks, prepayment_required, is_active
                FROM tariff WHERE tariff_id = ? AND is_active AND (game_id IS NULL OR game_id = ?)
                """, row -> new Tariff(id, row.getObject(1, Long.class), row.getString(2), row.getInt(3),
                row.getBigDecimal(4).movePointLeft(2), row.getBoolean(5), row.getBoolean(6)), id, gameId)
                .orElseThrow(() -> new IllegalArgumentException("Действующий тариф для этой игры не найден"));
    }

    private static SlotDecision decide(Connection connection, Request request, Instant at) throws SQLException {
        Slot slot = checkSlot(connection, request, at);
        List<Instant> alternatives = slot.code() == SlotCode.CONFLICT || slot.code() == SlotCode.NOT_ENOUGH_KITS
                ? BookingService.findAlternatives(request.start(), candidate -> checkSlot(connection, request.at(candidate), at).available())
                : List.of();
        return new SlotDecision(slot, alternatives);
    }

    private static Slot checkSlot(Connection connection, Request request, Instant at) throws SQLException {
        SlotCode code = BookingService.checkInput(request.start(), request.duration(), request.players(),
                request.game(), request.arena(), at);
        if (code != SlotCode.OK) return new Slot(code, null, List.of());
        Long conflict = one(connection, """
                SELECT booking_id FROM booking WHERE arena_id = ? AND status = 'CONFIRMED' AND booking_id <> ?
                   AND tstzrange(start_at, slot_end_at, '[)') && tstzrange(?, ?, '[)')
                ORDER BY start_at, booking_id LIMIT 1
                """, row -> row.getLong(1), request.arena().id(), request.excludedId(), request.start(), request.end()).orElse(null);
        if (conflict != null) return new Slot(SlotCode.CONFLICT, conflict, List.of());
        List<Long> kits = rows(connection, """
                SELECT k.equipment_id FROM equipment_set k WHERE k.arena_id = ? AND k.status = 'AVAILABLE'
                  AND NOT EXISTS (SELECT 1 FROM session_equipment i WHERE i.equipment_id = k.equipment_id AND i.returned_at IS NULL)
                  AND NOT EXISTS (
                    SELECT 1 FROM booking_equipment r JOIN booking b USING (booking_id)
                    WHERE r.equipment_id = k.equipment_id AND b.status = 'CONFIRMED' AND b.booking_id <> ?
                      AND tstzrange(b.start_at, b.slot_end_at, '[)') && tstzrange(?, ?, '[)')
                  )
                ORDER BY k.equipment_id LIMIT ?
                """, row -> row.getLong(1), request.arena().id(), request.excludedId(), request.start(), request.end(), request.players());
        return kits.size() == request.players() ? new Slot(SlotCode.OK, null, kits)
                : new Slot(SlotCode.NOT_ENOUGH_KITS, null, List.of());
    }

    static BookingRow lockedBooking(Connection connection, long id, Long targetArena) throws SQLException {
        long source = booking(connection, id).arenaId();
        lockArenas(connection, source, targetArena == null ? source : targetArena);
        BookingRow current = booking(connection, id);
        if (current.arenaId() != source) throw new IllegalStateException("Площадка брони изменилась. Повторите операцию");
        return current;
    }

    private static BookingRow booking(Connection connection, long id) throws SQLException {
        return one(connection, """
                SELECT b.game_id, b.arena_id, b.start_at, b.duration_min, b.prep_min, b.players_count,
                       b.prepaid_kopecks, b.status, EXISTS (SELECT 1 FROM session s WHERE s.booking_id = b.booking_id) AS has_session
                FROM booking b WHERE b.booking_id = ?
                """, row -> new BookingRow(row.getLong("game_id"), row.getLong("arena_id"), instant(row, "start_at"),
                row.getInt("duration_min"), row.getInt("prep_min"),
                row.getInt("players_count"), row.getLong("prepaid_kopecks"), BookingStatus.valueOf(row.getString("status")),
                row.getBoolean("has_session")), id).orElseThrow(() -> new IllegalArgumentException("Бронь не найдена"));
    }

    static void requireActive(BookingRow booking) {
        if (booking.status() != BookingStatus.CONFIRMED || booking.hasSession()) {
            throw new IllegalStateException("Нужна подтверждённая бронь без начатого сеанса");
        }
    }

    private static void reserve(Connection connection, long id, long arena, List<Long> kits) throws SQLException {
        for (long equipment : kits) {
            update(connection, "INSERT INTO booking_equipment VALUES (?, ?, ?)", id, equipment, arena);
        }
    }

    static List<Long> reservations(Connection connection, long id) throws SQLException {
        return rows(connection, "SELECT equipment_id FROM booking_equipment WHERE booking_id = ? ORDER BY equipment_id",
                row -> row.getLong(1), id);
    }

    static void release(Connection connection, long id) throws SQLException {
        update(connection, "DELETE FROM booking_equipment WHERE booking_id = ?", id);
    }

    private static void history(Connection connection, long id, BookingEventType event, Instant at, Instant from, Instant to,
                                Long oldArena, Long newArena, String reason) throws SQLException {
        update(connection, """
                INSERT INTO booking_history (booking_id, event_type, changed_at, old_start_at, new_start_at,
                                             old_arena_id, new_arena_id, reason) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, id, event.name(), at, from, to, oldArena, newArena, reason);
    }
}
