package dev.wallet;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.javalin.json.JavalinJackson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class App {

    private static final Logger log = LoggerFactory.getLogger(App.class);

    record DepositRequest(Long amount) {}

    record TransferRequest(String fromId, String toId, Long amount) {}

    record ErrorBody(String error, String message, boolean retryable) {}

    public static void main(String[] args) {
        String dbPath = System.getenv().getOrDefault("WALLET_DB", "wallet.db");
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "7070"));
        Database db = new Database(dbPath, 5_000);
        create(new WalletService(db)).start(port);
        log.info("wallet-api listening on http://localhost:{} (db: {})", port, dbPath);
    }

    public static Javalin create(WalletService wallet) {
        ObjectMapper mapper = Json.strictMapper();
        Javalin app = Javalin.create(config -> {
            config.jsonMapper(new JavalinJackson(mapper, false));
            config.showJavalinBanner = false;
        });

        app.post("/accounts", ctx -> ctx.status(201).json(wallet.createAccount()));

        app.get("/accounts/{id}", ctx -> ctx.json(wallet.getAccount(ctx.pathParam("id"))));

        app.post("/accounts/{id}/deposits", ctx -> {
            DepositRequest req = Json.read(mapper, ctx.body(), DepositRequest.class);
            long amount = required(req.amount(), "amount");
            ctx.status(201).json(wallet.deposit(ctx.pathParam("id"), amount));
        });

        app.post("/transfers", ctx -> {
            TransferRequest req = Json.read(mapper, ctx.body(), TransferRequest.class);
            String fromId = required(req.fromId(), "fromId");
            String toId = required(req.toId(), "toId");
            long amount = required(req.amount(), "amount");
            ctx.status(201).json(wallet.transfer(fromId, toId, amount));
        });

        app.exception(ApiException.class, (e, ctx) ->
                ctx.status(e.status).json(new ErrorBody(e.code, e.getMessage(), e.retryable)));

        app.exception(Database.BusyException.class, (e, ctx) -> {
            ctx.header("Retry-After", "1");
            ctx.status(503).json(new ErrorBody("database_busy",
                    "the database is busy, nothing was changed; retry the request", true));
        });

        app.exception(Exception.class, (e, ctx) -> {
            log.error("unhandled error on {} {}", ctx.method(), ctx.path(), e);
            ctx.status(500).json(new ErrorBody("internal_error", "unexpected server error", false));
        });

        return app;
    }

    private static <T> T required(T value, String field) {
        if (value == null) {
            throw ApiException.badRequest("invalid_request", field + " is required");
        }
        if (value instanceof String s && s.isBlank()) {
            throw ApiException.badRequest("invalid_request", field + " must not be blank");
        }
        return value;
    }
}
