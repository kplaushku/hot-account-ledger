package io.github.kplaushku.ledger;

import java.util.Arrays;
import java.util.List;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
public class LedgerApplication {

    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("reconcile")) {
            System.exit(reconcile(Arrays.copyOfRange(args, 1, args.length)));
        }
        SpringApplication.run(LedgerApplication.class, args);
    }

    /** Exit code: 0 consistent, 1 drift, 2 error. */
    static int reconcile(String... args) {
        SpringApplicationBuilder command = new SpringApplicationBuilder(LedgerApplication.class)
                .web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF)
                .properties("spring.flyway.enabled=false", "logging.level.root=error");
        try (var context = command.run(args)) {
            List<Reconciliation.Drift> drift = context.getBean(Reconciliation.class).findDrift();
            drift.forEach(d -> System.out.printf("%s: stored %d, postings sum to %d%n",
                    d.accountId(), d.stored(), d.recomputed()));
            System.out.printf("%d stored balances differ from their postings%n", drift.size());
            return drift.isEmpty() ? 0 : 1;
        } catch (DataAccessException e) {
            System.err.println("Could not read the ledger: " + e.getMostSpecificCause().getMessage());
            return 2;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication
    @EnableScheduling
    static class BackgroundWork {
    }
}
