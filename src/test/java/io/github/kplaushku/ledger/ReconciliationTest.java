package io.github.kplaushku.ledger;

import static io.github.kplaushku.ledger.TransfersTest.postings;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class ReconciliationTest {

    @AutoClose
    final TestLedger ledger = new TestLedger();

    @BeforeEach
    void aLedgerWithASnapshotAndLaterPostings() {
        ledger.accounts.open("bank", "EUR", null);
        ledger.accounts.open("fees", "EUR", null);
        ledger.accounts.open("alice", "EUR", 0L);
        BalanceSnapshots snapshots = new BalanceSnapshots(ledger.jdbc);
        ledger.transfers.post("1", postings("bank", -100, "alice", 90, "fees", 10));
        snapshots.advance();
        ledger.transfers.post("2", postings("bank", -100, "alice", 90, "fees", 10));
        snapshots.advance();
    }

    @Test
    void findsNothingInALedgerThatIsRight(CapturedOutput output) {
        assertThat(reconcile(ledger.pool.getJdbcUrl())).isZero();
        assertThat(output.getOut()).endsWith("0 stored balances differ from their postings\n");
    }

    @Test
    void reportsStoredBalancesAndSnapshotsThatAreWrong(CapturedOutput output) {
        ledger.jdbc.sql("update account set balance = 185 where id = 'alice'").update();
        ledger.jdbc.sql("update balance_snapshot set balance = 9 where account_id = 'fees'").update();

        assertThat(reconcile(ledger.pool.getJdbcUrl())).isEqualTo(1);
        assertThat(output.getOut()).endsWith("""
                alice: stored 185, postings sum to 180
                fees: stored 9, postings sum to 10
                2 stored balances differ from their postings
                """);
    }

    @Test
    void saysSoWhenItCannotReadTheLedger(CapturedOutput output) {
        assertThat(reconcile(ledger.pool.getJdbcUrl().replaceFirst("ledger_", "missing_"))).isEqualTo(2);
        assertThat(output.getErr()).contains("Could not read the ledger: ").contains("does not exist");
    }

    private int reconcile(String url) {
        return LedgerApplication.reconcile("--spring.datasource.url=" + url,
                "--spring.datasource.username=" + ledger.pool.getUsername(),
                "--spring.datasource.password=" + ledger.pool.getPassword());
    }
}
