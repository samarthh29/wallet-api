# wallet-api

A small wallet service. Accounts hold a balance in **paise** (whole numbers only), and money moves between them.
Java 21, [Javalin](https://javalin.io), SQLite through plain JDBC.

## Run it

Needs only a JDK 21. The Maven wrapper downloads Maven itself.

```sh
./mvnw compile exec:java          # macOS / Linux / Git Bash
```
```powershell
.\mvnw.cmd compile exec:java      # Windows
```

The server listens on `http://localhost:7070` and stores data in `./wallet.db`.
Override with `PORT=8080` and `WALLET_DB=/path/to/file.db`.

Tests: `./mvnw test` (or `.\mvnw.cmd test`).

## API

| Method | Path | Body | Success |
|---|---|---|---|
| `POST` | `/accounts` | – | `201 {id, balance}` |
| `GET` | `/accounts/{id}` | – | `200 {id, balance}` |
| `POST` | `/accounts/{id}/deposits` | `{"amount": 1000}` | `201 {depositId, accountId, amount, balance}` |
| `POST` | `/transfers` | `{"fromId": "...", "toId": "...", "amount": 300}` | `201 {transferId, fromId, toId, amount, fromBalance, toBalance}` |

Errors always look like `{"error": "insufficient_funds", "message": "...", "retryable": false}`:

| Status | `error` | When |
|---|---|---|
| 400 | `invalid_request`, `invalid_amount`, `same_account` | bad JSON, a missing field, an amount that isn't a positive JSON integer (`10.5` and `"100"` are rejected, not coerced), transfer to self |
| 404 | `account_not_found` | unknown account |
| 409 | `insufficient_funds` | the transfer would take the balance below zero |
| 422 | `balance_overflow` | the credit would overflow a 64-bit balance |
| 503 | `database_busy` (`retryable: true`, `Retry-After: 1`) | couldn't get the write lock within 5 s. Nothing was changed |

```sh
A=$(curl -s -X POST localhost:7070/accounts | sed 's/.*"id":"\([^"]*\)".*/\1/')
B=$(curl -s -X POST localhost:7070/accounts | sed 's/.*"id":"\([^"]*\)".*/\1/')
curl -s -X POST localhost:7070/accounts/$A/deposits -d '{"amount": 1000}'
curl -s -X POST localhost:7070/transfers -d "{\"fromId\":\"$A\",\"toId\":\"$B\",\"amount\":300}"
curl -s localhost:7070/accounts/$A
```

## How it stays correct

- **No overdraft, even when transfers run at the same time.** A transfer runs in one SQLite transaction:
  `UPDATE accounts SET balance = balance - :amt WHERE id = :from AND balance >= :amt`. If no row changes,
  the API refuses with 409. The check and the deduction are one statement, so there's no read-then-write gap.
  `CHECK (balance >= 0)` on the table is a backstop if the code is ever wrong.
- **`BEGIN IMMEDIATE`, issued explicitly.** The write lock is taken at the start of the transaction, so writers
  queue up instead of racing. I don't use `setAutoCommit(false)` with sqlite-jdbc's `transaction_mode=IMMEDIATE`,
  because its `commit()` immediately runs `begin immediate` again. That second `BEGIN` can throw SQLITE_BUSY *after*
  a successful commit, which would report a failure for money that did move.
- **One connection per transaction.** JDBC transaction state belongs to the connection, so a connection shared
  across request threads would mix their commits and rollbacks. SQLite's own lock, plus `busy_timeout`, decides
  who writes next, and that still holds across processes.
- **Strict JSON.** Jackson's defaults turn `10.5` into `10` and `"100"` into `100`. Both are turned off.
- **Data survives a restart.** It's a SQLite file in WAL mode. `deposits` and `transfers` tables keep an audit trail
  of every movement.

## Tests

- `transferMovesMoneyBetweenAccounts`: 1000 → transfer 300 → balances are 700 and 300, and one transfer row is written.
- `transferThatWouldOverdraftIsRefusedAndChangesNothing`: 100 → transfer 300 → 409, balances and the transfer table are unchanged.
- Strict input: `10.5`, `"100"`, `10.0`, `true`, `null`, missing amount, 0, negative, too large, unknown field, and not-JSON all get 400.
- Same-account and unknown-account transfers are refused.
- Busy database: another connection holds the write lock → 503 with `retryable: true` → the retry succeeds.
- `DatabaseTest`: proves our `BEGIN` really is IMMEDIATE (a second writer is locked out before we write anything).

I checked that the tests actually catch bugs by breaking each guard on purpose and watching the matching test fail:
re-enabling coercion, using a deferred `BEGIN`, and removing `balance >= ?` from the debit. With that last one
removed, the `CHECK` constraint still blocked the negative balance and the API returned a 500.

## Status

The core is done: all four endpoints, the overdraft rule, and the tests above. I didn't attempt the stretch goals
(idempotency keys and a concurrent-transfer test). Data does survive a restart, because it's stored in a SQLite file.

## What I'd change with more time

**Map Jackson's raw 400 messages to our own.** Right now a bad body returns Jackson's own wording, for example
`Cannot coerce Floating-point value (10.5) to java.lang.Long value (but could if coercion was enabled using CoercionConfig)`.
It's accurate, but it exposes library internals and isn't a stable contract for API clients. I'd catch the specific
Jackson exceptions (`InvalidFormatException`, `MismatchedInputException`, `UnrecognizedPropertyException`,
`JsonParseException`) and map each one to a short message that names the field, like
`amount must be a positive integer number of paise` or `unknown field: extra`.
