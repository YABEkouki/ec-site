package com.example.ecsite.support;

import java.time.Duration;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import org.testcontainers.containers.wait.strategy.WaitStrategy;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Feature157-E1: every disposable PostgreSQL 17 of the tests.
 *
 * <p>Testcontainers' own PostgreSQL readiness is the server's "ready to accept connections" log line only. Under
 * load the published host port could still refuse a connection right after that (Connection refused at the guard's
 * READ_ONLY_CONNECTION check). The container is ready here only when the log line has appeared twice (after the
 * image's initialization restart) and the host port also accepts a connection. This waits before first use; it never
 * repeats a test.
 */
public final class TestPostgres {
    public static final String IMAGE="postgres:17";
    private TestPostgres() {}

    /** A new {@code postgres:17} container that waits for both readiness signals. */
    public static PostgreSQLContainer container() {
        return ready(new PostgreSQLContainer(IMAGE));
    }

    /** Applies the readiness of {@link #container()} to a container built from another compatible image. */
    public static PostgreSQLContainer ready(PostgreSQLContainer container) {
        return container.waitingFor(readiness());
    }

    static WaitStrategy readiness() {
        return new WaitAllStrategy(WaitAllStrategy.Mode.WITH_MAXIMUM_OUTER_TIMEOUT)
            .withStrategy(Wait.forLogMessage(".*database system is ready to accept connections.*\\s",2))
            .withStrategy(Wait.forListeningPort())
            .withStartupTimeout(Duration.ofMinutes(2));
    }
}
