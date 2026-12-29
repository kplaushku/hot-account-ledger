package io.github.kplaushku.ledger;

/** Positive amounts enter the account, negative amounts leave it. */
record Posting(String account, long amount) {
}
