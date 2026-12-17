package com.example.ecsite.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Feature178: a deployed server must read environment variables as UTF-8.
 *
 * <p>The seller facts on the legal pages (Feature173, {@code LEGAL_*}) are Japanese and come from environment
 * variables. The JVM decodes environment variables with {@code sun.jnu.encoding}, which follows the process
 * locale: without a UTF-8 locale ({@code LANG=C.UTF-8} in deploy/systemd/ecsite.service) every Japanese
 * character becomes U+FFFD and the pages would show broken text. Turned on by the "server" profile
 * ({@code app.server.require-utf8-environment}). Runs while the environment is prepared, before the database
 * is touched (registered in META-INF/spring.factories).
 */
public class ServerEnvironmentEncodingCheck implements EnvironmentPostProcessor {
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        check(environment.getProperty("app.server.require-utf8-environment", Boolean.class, false),
                System.getProperty("sun.jnu.encoding"));
    }

    static void check(boolean required, String encoding) {
        if (required && !"UTF-8".equalsIgnoreCase(encoding))
            throw new IllegalStateException("Environment variables must be read as UTF-8 (sun.jnu.encoding is "
                    + encoding + "). Start the JVM with a UTF-8 locale, for example LANG=C.UTF-8.");
    }
}
