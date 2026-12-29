package io.github.kplaushku.ledger;

import com.zaxxer.hikari.HikariDataSource;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;

final class TestDatabase {

    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");
    private static final AtomicInteger DATABASES = new AtomicInteger();

    static {
        POSTGRES.start();
    }

    private TestDatabase() {
    }

    static HikariDataSource create() {
        HikariDataSource pool = connect(createEmpty(), 20);
        Flyway.configure().dataSource(pool).load().migrate();
        return pool;
    }

    static void configure(DynamicPropertyRegistry registry) {
        String url = createEmpty();
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    private static String createEmpty() {
        String name = "ledger_" + DATABASES.incrementAndGet();
        try (HikariDataSource admin = connect(POSTGRES.getJdbcUrl(), 1)) {
            JdbcClient.create(admin).sql("create database " + name).update();
        }
        return "jdbc:postgresql://%s:%d/%s".formatted(POSTGRES.getHost(), POSTGRES.getFirstMappedPort(), name);
    }

    private static HikariDataSource connect(String url, int size) {
        HikariDataSource pool = new HikariDataSource();
        pool.setJdbcUrl(url);
        pool.setUsername(POSTGRES.getUsername());
        pool.setPassword(POSTGRES.getPassword());
        pool.setMaximumPoolSize(size);
        pool.setMinimumIdle(0);
        return pool;
    }
}
