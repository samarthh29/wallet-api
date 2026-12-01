package dev.wallet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseTest {

    @TempDir
    Path tmp;

    /**
     * Proves our transactions are IMMEDIATE, not DEFERRED: the write lock is held from BEGIN, before the
     * transaction has written anything. With a deferred BEGIN the second writer below would succeed.
     */
    @Test
    void transactionTakesTheWriteLockAtBegin() {
        Path file = tmp.resolve("t.db");
        Database db = new Database(file.toString(), 250);

        db.inTransaction(c -> {
            // Our transaction has done nothing yet. Another connection must still be unable to start writing.
            try (Connection other = DriverManager.getConnection("jdbc:sqlite:" + file);
                 Statement s = other.createStatement()) {
                s.execute("PRAGMA busy_timeout = 0");
                SQLException e = assertThrows(SQLException.class, () -> s.execute("BEGIN IMMEDIATE"));
                assertTrue(e.getMessage().contains("SQLITE_BUSY"), e.getMessage());
            }
            return null;
        });
    }
}
