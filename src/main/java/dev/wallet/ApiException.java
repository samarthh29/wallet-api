package dev.wallet;

/** An error the client caused or can act on. Rendered as {"error", "message", "retryable"}. */
public final class ApiException extends RuntimeException {

    public final int status;
    public final String code;
    public final boolean retryable;

    public ApiException(int status, String code, String message, boolean retryable) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryable = retryable;
    }

    public static ApiException badRequest(String code, String message) {
        return new ApiException(400, code, message, false);
    }

    public static ApiException notFound(String message) {
        return new ApiException(404, "account_not_found", message, false);
    }

    public static ApiException insufficientFunds(String accountId) {
        return new ApiException(409, "insufficient_funds",
                "account " + accountId + " does not have enough balance for this transfer", false);
    }

    public static ApiException balanceOverflow(String accountId) {
        return new ApiException(422, "balance_overflow",
                "account " + accountId + " would exceed the maximum balance", false);
    }
}
