package dev.wallet;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

/** All the money rules live here. Amounts are whole paise. */
public final class WalletService {

    public record Account(String id, long balance) {}

    public record Deposit(String depositId, String accountId, long amount, long balance) {}

    public record Transfer(String transferId, String fromId, String toId, long amount,
                           long fromBalance, long toBalance) {}

    private final Database db;

    public WalletService(Database db) {
        this.db = db;
    }

    public Account createAccount() {
        String id = UUID.randomUUID().toString();
        return db.inTransaction(c -> {
            update(c, "INSERT INTO accounts (id, balance, created_at) VALUES (?, 0, ?)", id, now());
            return new Account(id, 0);
        });
    }

    public Account getAccount(String id) {
        return db.read(c -> new Account(id, balanceOf(c, id)));
    }

    public Deposit deposit(String accountId, long amount) {
        requirePositive(amount);
        return db.inTransaction(c -> {
            requireExists(c, accountId);
            credit(c, accountId, amount);
            String depositId = UUID.randomUUID().toString();
            update(c, "INSERT INTO deposits (id, account_id, amount, created_at) VALUES (?, ?, ?, ?)",
                    depositId, accountId, amount, now());
            return new Deposit(depositId, accountId, amount, balanceOf(c, accountId));
        });
    }

    public Transfer transfer(String fromId, String toId, long amount) {
        requirePositive(amount);
        if (fromId.equals(toId)) {
            throw ApiException.badRequest("same_account", "fromId and toId must be different accounts");
        }
        return db.inTransaction(c -> {
            requireExists(c, fromId);
            requireExists(c, toId);

            // Check and deduct in one statement: no read-then-write gap for another transfer to slip into.
            // BEGIN IMMEDIATE already serialises writers; this makes the rule hold even without that,
            // and the CHECK (balance >= 0) constraint is the last line of defence.
            int debited = update(c,
                    "UPDATE accounts SET balance = balance - ? WHERE id = ? AND balance >= ?",
                    amount, fromId, amount);
            if (debited == 0) {
                throw ApiException.insufficientFunds(fromId);
            }
            credit(c, toId, amount);

            String transferId = UUID.randomUUID().toString();
            update(c, "INSERT INTO transfers (id, from_id, to_id, amount, created_at) VALUES (?, ?, ?, ?, ?)",
                    transferId, fromId, toId, amount, now());
            return new Transfer(transferId, fromId, toId, amount, balanceOf(c, fromId), balanceOf(c, toId));
        });
    }

    /**
     * Adds to a balance, refusing to overflow a signed 64-bit integer. (On overflow SQLite silently
     * switches the value to a floating-point REAL instead of failing, so guard it explicitly.)
     */
    private static void credit(Connection c, String accountId, long amount) throws SQLException {
        int credited = update(c,
                "UPDATE accounts SET balance = balance + ? WHERE id = ? AND balance <= ?",
                amount, accountId, Long.MAX_VALUE - amount);
        if (credited == 0) {
            throw ApiException.balanceOverflow(accountId);
        }
    }

    private static void requirePositive(long amount) {
        if (amount <= 0) {
            throw ApiException.badRequest("invalid_amount", "amount must be a positive whole number of paise");
        }
    }

    private static void requireExists(Connection c, String id) throws SQLException {
        balanceOf(c, id);
    }

    private static long balanceOf(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT balance FROM accounts WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw ApiException.notFound("account " + id + " not found");
                }
                return rs.getLong(1);
            }
        }
    }

    private static int update(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            return ps.executeUpdate();
        }
    }

    private static String now() {
        return Instant.now().toString();
    }
}
