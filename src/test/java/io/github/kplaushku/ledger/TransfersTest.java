package io.github.kplaushku.ledger;

import static io.github.kplaushku.ledger.LedgerException.Reason.INSUFFICIENT_FUNDS;
import static io.github.kplaushku.ledger.LedgerException.Reason.INVALID_REQUEST;
import static io.github.kplaushku.ledger.LedgerException.Reason.MIXED_CURRENCIES;
import static io.github.kplaushku.ledger.LedgerException.Reason.UNKNOWN_ACCOUNT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;

class TransfersTest {

    @AutoClose
    final TestLedger ledger = new TestLedger();

    @BeforeEach
    void accounts() {
        ledger.accounts.open("bank", "EUR", null);
        ledger.accounts.open("fees", "EUR", null);
        ledger.accounts.open("alice", "EUR", 0L);
        ledger.accounts.open("bob", "EUR", 0L);
        ledger.accounts.open("carol", "EUR", -50L);
        ledger.accounts.open("dora", "USD", 0L);
        post("bank", -1000, "alice", 1000);
    }

    @AfterEach
    void invariants() {
        ledger.assertInvariants();
    }

    @Test
    void movesMoneyBetweenAllAccountsOfATransfer() {
        Transfer transfer = post("alice", -1000, "bob", 970, "fees", 30);

        assertThat(transfer.postings()).containsExactly(
                new Posting("alice", -1000), new Posting("bob", 970), new Posting("fees", 30));
        assertThat(ledger.balance("alice")).isZero();
        assertThat(ledger.balance("bob")).isEqualTo(970);
        assertThat(ledger.balance("fees")).isEqualTo(30);
        assertThat(ledger.balance("bank")).isEqualTo(-1000);
    }

    @Test
    void addsUpPostingsThatNameTheSameAccountTwice() {
        post("alice", -600, "alice", -400, "bob", 1000);
        assertThat(ledger.balance("alice")).isZero();
    }

    @Test
    void refusesToPassTheFloor() {
        assertRefused(INSUFFICIENT_FUNDS, "Account alice has 1000 and a floor of 0, so it cannot pay 1001.",
                "alice", -1001, "bob", 1001);
        assertThat(ledger.balance("alice")).isEqualTo(1000);
        assertThat(ledger.balance("bob")).isZero();
    }

    @Test
    void lendsDownToANegativeFloor() {
        post("carol", -50, "bob", 50);
        assertRefused(INSUFFICIENT_FUNDS, "Account carol has -50 and a floor of -50, so it cannot pay 1.",
                "carol", -1, "bob", 1);
    }

    @Test
    void refusesUnknownAccountsAndMixedCurrencies() {
        assertRefused(UNKNOWN_ACCOUNT, "Account nobody does not exist.", "alice", -1, "nobody", 1);
        assertRefused(MIXED_CURRENCIES, "A transfer has one currency, these accounts have EUR and USD.",
                "alice", -1, "dora", 1);
    }

    static final List<List<Posting>> invalid = List.of(
            List.of(),
            List.of(new Posting("alice", 1)),
            List.of(new Posting("alice", -2), new Posting("bob", 1)),
            List.of(new Posting("alice", 0), new Posting("bob", 0)),
            List.of(new Posting("Alice", -1), new Posting("bob", 1)),
            List.of(new Posting("alice\n", -1), new Posting("bob", 1)),
            Stream.of(new Posting(null, -1), new Posting("bob", 1)).toList(),
            Collections.nCopies(2, null),
            List.of(new Posting("alice", Long.MIN_VALUE), new Posting("bob", Long.MIN_VALUE)),
            List.of(new Posting("alice", -Transfers.MAX_AMOUNT - 1), new Posting("bob", Transfers.MAX_AMOUNT + 1)),
            Collections.nCopies(Transfers.MAX_POSTINGS + 2, new Posting("alice", 1)));

    @ParameterizedTest
    @FieldSource
    void invalid(List<Posting> postings) {
        assertThatThrownBy(() -> ledger.transfers.post(postings))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.reason).isEqualTo(INVALID_REQUEST));
    }

    private void assertRefused(LedgerException.Reason reason, String message, Object... accountsAndAmounts) {
        assertThatThrownBy(() -> post(accountsAndAmounts))
                .hasMessage(message)
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.reason).isEqualTo(reason));
    }

    private Transfer post(Object... accountsAndAmounts) {
        return ledger.transfers.post(postings(accountsAndAmounts));
    }

    static List<Posting> postings(Object... accountsAndAmounts) {
        return Stream.iterate(0, i -> i < accountsAndAmounts.length, i -> i + 2)
                .map(i -> new Posting((String) accountsAndAmounts[i], (Integer) accountsAndAmounts[i + 1]))
                .toList();
    }
}
