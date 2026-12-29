package io.github.kplaushku.ledger;

class LedgerException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    enum Reason {
        INVALID_REQUEST,
        ACCOUNT_NOT_FOUND,
        ACCOUNT_DEFINED_DIFFERENTLY,
        KEY_REUSED,
        UNKNOWN_ACCOUNT,
        MIXED_CURRENCIES,
        INSUFFICIENT_FUNDS
    }

    final Reason reason;

    LedgerException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }
}
