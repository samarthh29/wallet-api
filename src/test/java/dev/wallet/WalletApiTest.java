package dev.wallet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Drives the real HTTP server against a fresh SQLite file per test. */
class WalletApiTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();

    @TempDir
    Path tmp;
    private Path dbFile;
    private Javalin app;
    private String base;

    @BeforeEach
    void start() {
        dbFile = tmp.resolve("wallet.db");
        // Short busy timeout so the 503 test doesn't wait 5 seconds. Other tests have no contention.
        app = App.create(new WalletService(new Database(dbFile.toString(), 250))).start(0);
        base = "http://localhost:" + app.port();
    }

    @AfterEach
    void stop() {
        app.stop();
    }

    // ---- The two required tests ------------------------------------------------------------

    @Test
    void transferMovesMoneyBetweenAccounts() throws Exception {
        String a = createAccount();
        String b = createAccount();
        assertEquals(201, post("/accounts/" + a + "/deposits", "{\"amount\": 1000}").statusCode());

        HttpResponse<String> res = post("/transfers", transferBody(a, b, 300));

        assertEquals(201, res.statusCode(), res.body());
        JsonNode body = JSON.readTree(res.body());
        assertEquals(700, body.get("fromBalance").asLong());
        assertEquals(300, body.get("toBalance").asLong());
        assertEquals(700, balance(a));
        assertEquals(300, balance(b));
        assertEquals(1, countTransfers());
    }

    @Test
    void transferThatWouldOverdraftIsRefusedAndChangesNothing() throws Exception {
        String a = createAccount();
        String b = createAccount();
        post("/accounts/" + a + "/deposits", "{\"amount\": 100}");

        HttpResponse<String> res = post("/transfers", transferBody(a, b, 300));

        assertEquals(409, res.statusCode(), res.body());
        JsonNode body = JSON.readTree(res.body());
        assertEquals("insufficient_funds", body.get("error").asText());
        assertFalse(body.get("retryable").asBoolean());
        assertEquals(100, balance(a));
        assertEquals(0, balance(b));
        assertEquals(0, countTransfers());
    }

    // ---- Strict JSON: no silent coercion of money -------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"amount\": 10.5}",   // would be truncated to 10 by Jackson's defaults
            "{\"amount\": \"100\"}", // would be coerced to 100 by Jackson's defaults
            "{\"amount\": 10.0}",
            "{\"amount\": true}",
            "{\"amount\": null}",
            "{}",
            "{\"amount\": 0}",
            "{\"amount\": -5}",
            "{\"amount\": 99999999999999999999}",
            "{\"amount\": 100, \"extra\": 1}",
            "not json"
    })
    void depositRejectsAnythingButAPositiveIntegerAmount(String json) throws Exception {
        String a = createAccount();

        HttpResponse<String> res = post("/accounts/" + a + "/deposits", json);

        assertEquals(400, res.statusCode(), json + " -> " + res.body());
        assertFalse(JSON.readTree(res.body()).get("retryable").asBoolean());
        assertEquals(0, balance(a));
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.5", "\"100\""})
    void transferRejectsCoercibleAmounts(String amount) throws Exception {
        String a = createAccount();
        String b = createAccount();
        post("/accounts/" + a + "/deposits", "{\"amount\": 1000}");

        String json = "{\"fromId\":\"" + a + "\",\"toId\":\"" + b + "\",\"amount\":" + amount + "}";
        HttpResponse<String> res = post("/transfers", json);

        assertEquals(400, res.statusCode(), res.body());
        assertEquals(1000, balance(a));
        assertEquals(0, balance(b));
    }

    // ---- Other refusals ----------------------------------------------------------------------

    @Test
    void transferToSameAccountOrUnknownAccountIsRefused() throws Exception {
        String a = createAccount();
        post("/accounts/" + a + "/deposits", "{\"amount\": 1000}");

        assertEquals(400, post("/transfers", transferBody(a, a, 10)).statusCode());
        assertEquals(404, post("/transfers", transferBody(a, "nope", 10)).statusCode());
        assertEquals(404, post("/transfers", transferBody("nope", a, 10)).statusCode());
        assertEquals(404, post("/accounts/nope/deposits", "{\"amount\": 10}").statusCode());
        assertEquals(404, get("/accounts/nope").statusCode());
        assertEquals(1000, balance(a));
    }

    // ---- Busy database -> 503 retryable ------------------------------------------------------

    @Test
    void busyDatabaseReturns503RetryableAndChangesNothing() throws Exception {
        String a = createAccount();
        String b = createAccount();
        post("/accounts/" + a + "/deposits", "{\"amount\": 1000}");

        try (Connection other = DriverManager.getConnection("jdbc:sqlite:" + dbFile);
             Statement s = other.createStatement()) {
            s.execute("BEGIN IMMEDIATE"); // another writer holds the lock past our 250 ms busy_timeout

            HttpResponse<String> res = post("/transfers", transferBody(a, b, 300));

            assertEquals(503, res.statusCode(), res.body());
            JsonNode body = JSON.readTree(res.body());
            assertEquals("database_busy", body.get("error").asText());
            assertTrue(body.get("retryable").asBoolean());
            assertEquals("1", res.headers().firstValue("Retry-After").orElse(null));
            s.execute("ROLLBACK");
        }

        assertEquals(1000, balance(a));
        assertEquals(201, post("/transfers", transferBody(a, b, 300)).statusCode()); // retry works
    }

    // ---- helpers -----------------------------------------------------------------------------

    private String createAccount() throws Exception {
        HttpResponse<String> res = post("/accounts", "");
        assertEquals(201, res.statusCode(), res.body());
        return JSON.readTree(res.body()).get("id").asText();
    }

    private long balance(String id) throws Exception {
        HttpResponse<String> res = get("/accounts/" + id);
        assertEquals(200, res.statusCode(), res.body());
        return JSON.readTree(res.body()).get("balance").asLong();
    }

    private long countTransfers() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile);
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM transfers")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String transferBody(String from, String to, long amount) {
        return "{\"fromId\":\"" + from + "\",\"toId\":\"" + to + "\",\"amount\":" + amount + "}";
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + path)).GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
