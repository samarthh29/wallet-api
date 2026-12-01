package dev.wallet;

import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * SQLite access. Every unit of work gets its own connection, opened and closed around it.
 *
 * Why one connection per transaction (not one shared connection):
 *  - Transaction state lives on the JDBC Connection. If two request threads shared one, thread A's
 *    COMMIT would also commit whatever thread B had half-written, and B's ROLLBACK would undo A's work.
 *  - The thing that actually serialises writers is SQLite's database lock. With a connection per
 *    transaction, concurrency control is SQLite's job (BEGIN IMMEDIATE + busy_timeout), not ours, and it
 *    still holds if two processes open the same file.
 *  - Opening a SQLite connection is just opening a local file: cheap enough that a pool isn't worth it here.
 *
 * Why explicit "BEGIN IMMEDIATE" instead of setAutoCommit(false) + transaction_mode=IMMEDIATE:
 *  sqlite-jdbc's commit() runs "commit;" and then immediately "begin immediate;" again to re-open a
 *  transaction. That second BEGIN can fail with SQLITE_BUSY after the commit already succeeded, so the
 *  caller would see an error for money that did move. Issuing BEGIN/COMMIT ourselves avoids that.
 *  IMMEDIATE takes the write lock up front, so two transfers can't both read and then race to write.
 */
public final class Database {

    @FunctionalInterface
    public interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    /** SQLITE_BUSY (or LOCKED) outlasted busy_timeout. Safe for the client to retry. */
    public static final class BusyException extends RuntimeException {
        BusyException(Throwable cause) {
            super("database is busy", cause);
        }
    }

    private final SQLiteDataSource dataSource;

    public Database(String path, int busyTimeoutMillis) {
        SQLiteConfig config = new SQLiteConfig();
        config.setBusyTimeout(busyTimeoutMillis);
        config.enforceForeignKeys(true);
        this.dataSource = new SQLiteDataSource(config);
        this.dataSource.setUrl("jdbc:sqlite:" + path);
        migrate();
    }

    /** Runs work inside BEGIN IMMEDIATE ... COMMIT. Any exception rolls back and is rethrown. */
    public <T> T inTransaction(Work<T> work) {
        try (Connection c = dataSource.getConnection()) {
            exec(c, "BEGIN IMMEDIATE");
            try {
                T result = work.run(c);
                exec(c, "COMMIT");
                return result;
            } catch (Throwable t) {
                rollbackQuietly(c);
                throw t;
            }
        } catch (SQLException e) {
            throw translate(e);
        }
    }

    /** Runs a read in autocommit mode. In WAL mode readers don't wait for writers. */
    public <T> T read(Work<T> work) {
        try (Connection c = dataSource.getConnection()) {
            return work.run(c);
        } catch (SQLException e) {
            throw translate(e);
        }
    }

    private void migrate() {
        read(c -> {
            exec(c, "PRAGMA journal_mode=WAL");
            exec(c, """
                    CREATE TABLE IF NOT EXISTS accounts (
                        id         TEXT    PRIMARY KEY,
                        balance    INTEGER NOT NULL CHECK (balance >= 0),
                        created_at TEXT    NOT NULL
                    )""");
            exec(c, """
                    CREATE TABLE IF NOT EXISTS deposits (
                        id         TEXT    PRIMARY KEY,
                        account_id TEXT    NOT NULL REFERENCES accounts(id),
                        amount     INTEGER NOT NULL CHECK (amount > 0),
                        created_at TEXT    NOT NULL
                    )""");
            exec(c, """
                    CREATE TABLE IF NOT EXISTS transfers (
                        id         TEXT    PRIMARY KEY,
                        from_id    TEXT    NOT NULL REFERENCES accounts(id),
                        to_id      TEXT    NOT NULL REFERENCES accounts(id),
                        amount     INTEGER NOT NULL CHECK (amount > 0),
                        created_at TEXT    NOT NULL,
                        CHECK (from_id <> to_id)
                    )""");
            return null;
        });
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static void rollbackQuietly(Connection c) {
        try {
            exec(c, "ROLLBACK");
        } catch (SQLException ignored) {
            // Closing the connection rolls back anyway.
        }
    }

    private static RuntimeException translate(SQLException e) {
        if (e instanceof SQLiteException se) {
            int primary = se.getResultCode().code & 0xFF;
            if (primary == SQLiteErrorCode.SQLITE_BUSY.code || primary == SQLiteErrorCode.SQLITE_LOCKED.code) {
                return new BusyException(e);
            }
        }
        return new IllegalStateException("database error", e);
    }
}
