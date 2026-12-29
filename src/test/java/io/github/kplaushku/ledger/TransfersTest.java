package io.github.kplaushku.ledger;

import static io.github.kplaushku.ledger.LedgerException.Reason.INSUFFICIENT_FUNDS;
import static io.github.kplaushku.ledger.LedgerException.Reason.INVALID_REQUEST;
import static io.github.kplaushku.ledger.LedgerException.Reason.KEY_REUSED;
import static io.github.kplaushku.ledger.LedgerException.Reason.MIXED_CURRENCIES;
import static io.github.kplaushku.ledger.LedgerException.Reason.UNKNOWN_ACCOUNT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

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

    @Test
    void sameKeyAndSameTransferMovesTheMoneyOnce() {
        Transfer first = ledger.transfers.post("k", postings("alice", -100, "bob", 100));
        Transfer again = ledger.transfers.post("k", postings("alice", -100, "bob", 100));

        assertThat(again).isEqualTo(first);
        assertThat(ledger.balance("bob")).isEqualTo(100);
    }

    @Test
    void sameKeyForAnotherTransferIsAConflict() {
        ledger.transfers.post("k", postings("alice", -100, "bob", 100));

        assertThatThrownBy(() -> ledger.transfers.post("k", postings("alice", -101, "bob", 101)))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.reason).isEqualTo(KEY_REUSED));
        assertThat(ledger.balance("bob")).isEqualTo(100);
    }

    @Test
    void aRefusedKeyStaysRefusedAfterTheAccountIsToppedUp() {
        List<Posting> tooMuch = postings("alice", -1500, "bob", 1500);
        String refusal = "Account alice has 1000 and a floor of 0, so it cannot pay 1500.";
        assertThatThrownBy(() -> ledger.transfers.post("k", tooMuch)).hasMessage(refusal);
        post("bank", -1000, "alice", 1000);

        assertThatThrownBy(() -> ledger.transfers.post("k", tooMuch)).hasMessage(refusal);
        assertThat(ledger.balance("bob")).isZero();

        ledger.transfers.post("another-key", tooMuch);
        assertThat(ledger.balance("bob")).isEqualTo(1500);
    }

    @Test
    void aRetryAfterACrashBetweenCommitAndResponseGetsTheCommittedTransfer() {
        TransactionTemplate crashing = new TransactionTemplate(new JdbcTransactionManager(losingTheFirstCommitAnswer()));
        Transfers transfers = new Transfers(ledger.jdbc, crashing);
        List<Posting> postings = postings("alice", -100, "bob", 100);

        assertThatThrownBy(() -> transfers.post("k", postings)).isInstanceOf(DataAccessException.class);
        Transfer retry = transfers.post("k", postings);

        assertThat(retry.postings()).isEqualTo(postings);
        assertThat(ledger.balance("bob")).isEqualTo(100);
    }

    private DelegatingDataSource losingTheFirstCommitAnswer() {
        AtomicBoolean lost = new AtomicBoolean();
        return new DelegatingDataSource(ledger.pool) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection real = super.getConnection();
                return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class},
                        (proxy, method, arguments) -> {
                            try {
                                Object result = method.invoke(real, arguments);
                                if (method.getName().equals("commit") && lost.compareAndSet(false, true)) {
                                    throw new SQLException("connection lost", "08006");
                                }
                                return result;
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }
        };
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "with space", "tab\t", "caff\u00e8"})
    void rejectsKeysThatCannotBeAHeaderValue(String key) {
        assertThatThrownBy(() -> ledger.transfers.post(key, postings("alice", -1, "bob", 1)))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.reason).isEqualTo(INVALID_REQUEST));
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
        assertThatThrownBy(() -> ledger.transfers.post("k", postings))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.reason).isEqualTo(INVALID_REQUEST));
    }

    private void assertRefused(LedgerException.Reason reason, String message, Object... accountsAndAmounts) {
        assertThatThrownBy(() -> post(accountsAndAmounts))
                .hasMessage(message)
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.reason).isEqualTo(reason));
    }

    private Transfer post(Object... accountsAndAmounts) {
        return ledger.transfers.post(UUID.randomUUID().toString(), postings(accountsAndAmounts));
    }

    static List<Posting> postings(Object... accountsAndAmounts) {
        return Stream.iterate(0, i -> i < accountsAndAmounts.length, i -> i + 2)
                .map(i -> new Posting((String) accountsAndAmounts[i], (Integer) accountsAndAmounts[i + 1]))
                .toList();
    }
}
