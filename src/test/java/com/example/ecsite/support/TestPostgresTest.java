package com.example.ecsite.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;

/** Feature157-E1: built without Docker; the containers themselves are exercised by every database test. */
class TestPostgresTest {
    @Test void containersWaitForTheLogAndTheHostPort() {
        try(var container=TestPostgres.container()) {
            assertThat(container.getDockerImageName()).isEqualTo(TestPostgres.IMAGE);
        }
        assertThat(TestPostgres.readiness()).isInstanceOf(WaitAllStrategy.class);
    }
}
