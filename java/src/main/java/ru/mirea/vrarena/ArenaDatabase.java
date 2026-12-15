package ru.mirea.vrarena;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;

final class ArenaDatabase {
    private static final int SCHEMA_VERSION = 1;
    private final String url;
    private final Properties properties;

    ArenaDatabase(String url, String user, String password) {
        if (url == null || !url.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("Укажите VR_ARENA_DB_URL в формате jdbc:postgresql://хост:порт/база");
        }
        this.url = url;
        properties = new Properties();
        properties.setProperty("connectTimeout", "5");
        properties.setProperty("ApplicationName", "vr-arena");
        if (user != null) properties.setProperty("user", user);
        if (password != null) properties.setProperty("password", password);
    }

    @FunctionalInterface
    interface Operation<T> {
        T apply(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    interface RowMapper<T> {
        T read(ResultSet row) throws SQLException;
    }

    <T> T transaction(Operation<T> operation) throws SQLException {
        try (Connection connection = DriverManager.getConnection(url, properties)) {
            connection.setAutoCommit(false);
            try {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET LOCAL lock_timeout = '4s'");
                    statement.execute("SET LOCAL statement_timeout = '15s'");
                }
                T result = operation.apply(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException error) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    error.addSuppressed(rollbackError);
                }
                throw error;
            }
        }
    }

    boolean migrate() throws SQLException {
        return transaction(connection -> {
            lockSchema(connection);
            update(connection, "CREATE TABLE IF NOT EXISTS arena_schema_version (version INTEGER PRIMARY KEY)");
            int version = one(connection, "SELECT coalesce(max(version), 0) FROM arena_schema_version", row -> row.getInt(1))
                    .orElseThrow();
            if (version == SCHEMA_VERSION) return false;
            if (version != 0) throw new IllegalStateException("Версия схемы не поддерживается: " + version);
            executeResource(connection, "/db/001_initial.sql");
            update(connection, "INSERT INTO arena_schema_version VALUES (?)", SCHEMA_VERSION);
            return true;
        });
    }

    void seedDemo() throws SQLException {
        transaction(connection -> {
            lockSchema(connection);
            executeResource(connection, "/db/demo_data.sql");
            return null;
        });
    }

    private static void lockSchema(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SELECT pg_advisory_xact_lock(hashtext(current_database()), hashtext(current_schema()))");
        }
    }

    private static void executeResource(Connection connection, String path) throws SQLException {
        try (InputStream input = ArenaDatabase.class.getResourceAsStream(path);
             Statement statement = connection.createStatement()) {
            if (input == null) throw new IllegalStateException("Отсутствует ресурс " + path);
            statement.execute(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new IllegalStateException("Не удалось прочитать ресурс " + path, error);
        }
    }

    static int update(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, parameters)) {
            return statement.executeUpdate();
        }
    }

    static <T> Optional<T> one(Connection connection, String sql, RowMapper<T> mapper, Object... parameters)
            throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, parameters);
             ResultSet result = statement.executeQuery()) {
            return result.next() ? Optional.of(mapper.read(result)) : Optional.empty();
        }
    }

    static <T> List<T> rows(Connection connection, String sql, RowMapper<T> mapper, Object... parameters)
            throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, parameters);
             ResultSet result = statement.executeQuery()) {
            List<T> rows = new ArrayList<>();
            while (result.next()) rows.add(mapper.read(result));
            return List.copyOf(rows);
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object[] parameters) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            for (int index = 0; index < parameters.length; index++) {
                Object parameter = parameters[index];
                if (parameter instanceof Instant instant) parameter = instant.atOffset(ZoneOffset.UTC);
                statement.setObject(index + 1, parameter);
            }
            return statement;
        } catch (SQLException error) {
            statement.close();
            throw error;
        }
    }

    static long returningId(Connection connection, String sql, Object... parameters) throws SQLException {
        return one(connection, sql, row -> row.getLong(1), parameters).orElseThrow();
    }

    static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime time = row.getObject(column, OffsetDateTime.class);
        return time == null ? null : time.toInstant();
    }

    static void lockArenas(Connection connection, long first, long second) throws SQLException {
        List<Long> locked = rows(connection, """
                SELECT arena_id FROM arena WHERE arena_id IN (?, ?) ORDER BY arena_id FOR NO KEY UPDATE
                """, row -> row.getLong(1), first, second);
        if (locked.size() != (first == second ? 1 : 2)) throw new IllegalArgumentException("Площадка не найдена");
    }
}
