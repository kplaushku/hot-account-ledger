package io.github.kplaushku.ledger;

/** Amounts are in minor units. minBalance is null for an account without a floor. */
record Account(String id, String currency, Long minBalance, long balance) {
}
