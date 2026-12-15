package ru.mirea.vrarena;

import java.io.PrintStream;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static ru.mirea.vrarena.ArenaDatabase.*;

public final class ArenaConsole {
    private static final ZoneId ZONE = ZoneId.of("Europe/Moscow");
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withZone(ZONE);

    private static final String HELP = """
            Команды VR-арены. Дата и время ввода в часовом поясе Europe/Moscow.
              init                                         создать или проверить схему
              demo-data                                    загрузить демонстрационные справочники
              catalog                                      список площадок, игр, тарифов и клиентов
              client <имя> <телефон>                       зарегистрировать клиента
              check <площадка> <игра> <тариф> <датаTвремя> <игроки>
              book <клиент> <площадка> <игра> <тариф> <датаTвремя> <игроки> <предоплата_руб>
              move <бронь> <площадка> <датаTвремя> <причина>
              cancel <бронь> <причина>
              no-show <бронь> <причина>
              schedule <площадка> <дата>                   расписание на дату
              booking <бронь>                              карточка, резерв и ID сеанса
              booking-history <бронь>
              start <бронь>                                старт с выдачей оборудования
              time <сеанс>
              finish <сеанс>
              report <сеанс>                               итог завершённого сеанса
              issues <сеанс>
              replace <сеанс> <неисправный_комплект>
              return <сеанс> <комплект=ok|damaged> [<комплект=ok|damaged> …]
              equipment <площадка>
              equipment-history <комплект>
              status <комплект> <AVAILABLE|SERVICING|FAULTY> <комментарий>
            Идентификаторы берутся из catalog, schedule, booking и issues. Пример времени 2026-12-15T18:00.
            """;

    private final ArenaDatabase database;
    private final PostgresBookings bookings;
    private final PostgresSessions sessions;
    private final PrintStream out;
    private final Clock clock;

    ArenaConsole(ArenaDatabase database, Clock clock, PrintStream out) {
        this.database = database;
        this.clock = clock;
        this.out = out;
        bookings = new PostgresBookings(database, clock);
        sessions = new PostgresSessions(database, clock);
    }

    public static void main(String[] args) {
        if (args.length == 0 || args[0].equals("help") || args[0].equals("--help")) {
            System.out.print(HELP);
            return;
        }
        int result;
        try {
            ArenaDatabase database = new ArenaDatabase(System.getenv("VR_ARENA_DB_URL"),
                    System.getenv("VR_ARENA_DB_USER"), System.getenv("VR_ARENA_DB_PASSWORD"));
            result = new ArenaConsole(database, Clock.systemUTC(), System.out).run(args);
        } catch (SQLException error) {
            System.err.println(databaseError(error));
            result = 3;
        } catch (IllegalArgumentException | IllegalStateException | DateTimeParseException | ArithmeticException error) {
            System.err.println("Отказ: " + error.getMessage());
            result = 2;
        }
        if (result != 0) System.exit(result);
    }

    int run(String... args) throws SQLException {
        String command = args[0];
        int expected = switch (command) {
            case "init", "demo-data", "catalog" -> 1;
            case "booking", "booking-history", "start", "time", "finish", "report", "equipment", "issues", "equipment-history" -> 2;
            case "client", "cancel", "no-show", "schedule", "replace", "return" -> 3;
            case "move", "status" -> command.equals("move") ? 5 : 4;
            case "check" -> 6;
            case "book" -> 8;
            default -> throw new IllegalArgumentException("Неизвестная команда. Введите help");
        };
        if (args.length < expected || args.length != expected && !command.equals("return")) {
            throw new IllegalArgumentException("Неверное количество параметров. Введите help");
        }

        switch (command) {
            case "init" -> out.println(database.migrate() ? "Схема PostgreSQL создана" : "Схема PostgreSQL уже готова");
            case "demo-data" -> {
                database.seedDemo();
                out.println("Демонстрационные справочники готовы");
            }
            case "catalog" -> catalog();
            case "client" -> client(args[1], args[2]);
            case "check" -> {
                return showSlot(bookings.check(id(args[1]), id(args[2]), id(args[3]), start(args[4]), players(args[5])));
            }
            case "book" -> {
                return showBooking(bookings.create(id(args[1]), id(args[2]), id(args[3]), id(args[4]),
                        start(args[5]), players(args[6]), new BigDecimal(args[7]).movePointRight(2).longValueExact()));
            }
            case "move" -> {
                return showBooking(bookings.move(id(args[1]), id(args[2]), start(args[3]), args[4]));
            }
            case "cancel", "no-show" -> {
                boolean noShow = command.equals("no-show");
                long prepaid = bookings.close(id(args[1]), noShow, args[2]);
                out.printf("Бронь %s. Учтённая предоплата: %s руб.%n", noShow ? "NO_SHOW" : "CANCELLED",
                        BigDecimal.valueOf(prepaid, 2).toPlainString());
            }
            case "schedule" -> schedule(id(args[1]), LocalDate.parse(args[2]));
            case "booking" -> booking(id(args[1]));
            case "booking-history" -> list("История брони", """
                    SELECT event_type, changed_at, old_start_at, new_start_at, old_arena_id, new_arena_id, reason
                    FROM booking_history WHERE booking_id = ? ORDER BY changed_at, history_id
                    """, id(args[1]));
            case "start" -> {
                var result = sessions.start(id(args[1]));
                out.printf("Сеанс %d: IN_PROGRESS, выдача %s, плановое окончание %s%n",
                        result.id(), result.equipment(), display(result.plannedEnd()));
            }
            case "time" -> {
                var time = sessions.time(id(args[1]));
                out.printf("%s, остаток %d мин, превышение %d мин%n", time.state(), time.remainingMin(), time.overtimeMin());
            }
            case "finish" -> showReport(sessions.finish(id(args[1])));
            case "report" -> showReport(sessions.report(id(args[1])));
            case "replace" -> {
                var replacement = sessions.replace(id(args[1]), id(args[2]));
                out.println(replacement.replacementId() == null ? "Неисправность записана. Резервный комплект отсутствует"
                        : "Неисправность записана. Выдан новый комплект: " + replacement.replacementId());
            }
            case "return" -> out.println("Возврат комплектов: " + sessions.returnEquipment(id(args[1]), conditions(args)));
            case "equipment" -> list("Комплекты площадки", """
                    SELECT equipment_id, inventory_code, kind, status FROM equipment_set WHERE arena_id = ? ORDER BY equipment_id
                    """, id(args[1]));
            case "equipment-history" -> list("История комплекта", """
                    SELECT changed_at, old_status, new_status, comment FROM equipment_status_log
                    WHERE equipment_id = ? ORDER BY changed_at, log_id
                    """, id(args[1]));
            case "issues" -> list("Выдачи сеанса", """
                    SELECT issue_id, equipment_id, issued_at, returned_at, return_condition FROM session_equipment
                    WHERE session_id = ? ORDER BY issue_id
                    """, id(args[1]));
            case "status" -> {
                EquipmentStatus status = EquipmentStatus.valueOf(args[2]);
                if (status == EquipmentStatus.ISSUED || status == EquipmentStatus.RETURNED_PENDING) {
                    throw new IllegalArgumentException("Для выдачи и возврата используйте команды сеанса");
                }
                sessions.changeEquipment(id(args[1]), status, args[3]);
                out.println("Комплект: " + status);
            }
            default -> throw new AssertionError(command);
        }
        return 0;
    }

    private void client(String name, String phone) throws SQLException {
        String normalized = phone.replaceAll("[ ()-]", "");
        if (name.isBlank() || name.strip().length() > 100 || !normalized.matches("\\+?[0-9]{7,15}")) {
            throw new IllegalArgumentException("Укажите имя до 100 символов и номер из 7–15 цифр");
        }
        long assigned = database.transaction(connection -> returningId(connection, """
                INSERT INTO client (full_name, phone, created_at) VALUES (?, ?, ?) RETURNING client_id
                """, name.strip(), normalized, clock.instant()));
        out.println("Клиент " + assigned + " зарегистрирован");
    }

    private void catalog() throws SQLException {
        list("Площадки", "SELECT arena_id, name, capacity, prep_min, is_active FROM arena ORDER BY arena_id");
        list("Игры", "SELECT game_id, title, min_players, max_players FROM game ORDER BY game_id");
        list("Тарифы", """
                SELECT tariff_id, name, game_id, duration_min, price_per_player_kopecks / 100.0 AS price_rub,
                       prepayment_required, is_active FROM tariff ORDER BY tariff_id
                """);
        list("Клиенты", "SELECT client_id, full_name FROM client ORDER BY client_id");
    }

    private void booking(long id) throws SQLException {
        list("Карточка брони", """
                SELECT b.booking_id, b.arena_id, b.client_id, b.start_at, b.slot_end_at, b.players_count, b.status, s.session_id
                FROM booking b LEFT JOIN session s USING (booking_id) WHERE b.booking_id = ?
                """, id);
        list("Текущий резерв", "SELECT equipment_id FROM booking_equipment WHERE booking_id = ? ORDER BY equipment_id", id);
    }

    private void schedule(long arena, LocalDate date) throws SQLException {
        Instant from = date.atStartOfDay(ZONE).toInstant();
        Instant until = date.plusDays(1).atStartOfDay(ZONE).toInstant();
        list("Расписание", """
                SELECT b.booking_id, b.start_at, b.slot_end_at, b.client_id, b.players_count, b.status, s.session_id
                FROM booking b LEFT JOIN session s USING (booking_id)
                WHERE b.arena_id = ? AND b.start_at < ? AND b.slot_end_at > ? ORDER BY b.start_at, b.booking_id
                """, arena, until, from);
    }

    private void list(String title, String sql, Object... parameters) throws SQLException {
        List<String> lines = database.transaction(connection -> rows(connection, sql, ArenaConsole::formatRow, parameters));
        out.println(title);
        if (lines.isEmpty()) out.println("Нет записей");
        else lines.forEach(out::println);
    }

    private static String formatRow(ResultSet row) throws SQLException {
        var metadata = row.getMetaData();
        List<String> fields = new ArrayList<>();
        for (int i = 1; i <= metadata.getColumnCount(); i++) {
            String label = metadata.getColumnLabel(i);
            String value = "timestamptz".equals(metadata.getColumnTypeName(i)) ? display(instant(row, label)) : row.getString(i);
            fields.add(label + "=" + (value == null ? "—" : value));
        }
        return String.join("  ", fields);
    }

    private int showBooking(PostgresBookings.BookingResult result) {
        if (result.id() != null) out.println("Бронь " + result.id() + ": CONFIRMED");
        return showSlot(result.decision());
    }

    private int showSlot(PostgresBookings.SlotDecision result) {
        var slot = result.slot();
        if (slot.available()) {
            out.println("Слот доступен. Комплекты " + slot.kits());
            return 0;
        }
        String message = switch (slot.code()) {
            case CONFLICT -> "пересечение с бронью " + slot.conflict();
            case NOT_ENOUGH_KITS -> "недостаточно доступных комплектов";
            case PLAYERS_OUT_OF_RANGE -> "число игроков вне ограничений игры или площадки";
            case IN_THE_PAST -> "время начала уже прошло";
            default -> "неактивная площадка или некорректные данные";
        };
        out.println(slot.code() + ": " + message);
        if (!result.alternatives().isEmpty()) out.println("Альтернативы: " + result.alternatives().stream().map(ArenaConsole::display).toList());
        return 2;
    }

    private void showReport(SessionService.FinishReport report) {
        out.printf("COMPLETED, плановое окончание %s, факт %s, длительность %d мин, превышение %d мин%n",
                display(report.plannedEnd()), display(report.actualEnd()), report.actualMin(), report.overtimeMin());
    }

    private static Map<Long, String> conditions(String[] args) {
        Map<Long, String> conditions = new HashMap<>();
        for (int i = 2; i < args.length; i++) {
            String[] entry = args[i].split("=", -1);
            if (entry.length != 2 || conditions.putIfAbsent(id(entry[0]), entry[1]) != null) {
                throw new IllegalArgumentException("Передайте один параметр комплект=ok или комплект=damaged для каждого комплекта");
            }
        }
        return conditions;
    }

    private static String databaseError(SQLException error) {
        return switch (String.valueOf(error.getSQLState())) {
            case "23P01" -> "CONFLICT: на это время уже подтверждена пересекающаяся бронь";
            case "23503", "23514", "22001" -> "Операция отклонена ограничением целостности БД (" + error.getSQLState() + ")";
            case "23505" -> "Операция отклонена: активная или уникальная запись уже существует";
            case "55P03", "40P01", "40001" -> "Данные заняты другой операцией. Повторите запрос";
            case "42P01" -> "Схема отсутствует. Выполните init";
            default -> "Ошибка PostgreSQL (SQLSTATE " + error.getSQLState() + "). Проверьте подключение и журнал сервера";
        };
    }

    private static long id(String text) {
        long value = Long.parseLong(text);
        if (value < 1) throw new IllegalArgumentException("Идентификатор должен быть положительным");
        return value;
    }

    private static int players(String value) { return Math.toIntExact(id(value)); }
    private static Instant start(String value) { return LocalDateTime.parse(value).atZone(ZONE).toInstant(); }
    private static String display(Instant value) { return value == null ? "—" : DISPLAY.format(value); }
}
