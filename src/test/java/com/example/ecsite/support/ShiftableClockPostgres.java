package com.example.ecsite.support;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Feature154-D1: a disposable PostgreSQL 17 whose server clock a test can move forward.
 *
 * <p>The image is {@code postgres:17} with Debian's libfaketime preloaded into every server process. The offset
 * is read from a file on each clock call, so {@link #advance} moves {@code clock_timestamp()} and {@code now()}
 * of the running server without restarting it. Nothing in the application, the migrations or the triggers changes:
 * deadline guards run exactly as in production, only later. Use it only from a test class that starts its own
 * container (never the shared {@code ecsite_test} database), and only forward, so append-only evidence keeps
 * a monotonic database time.
 */
public final class ShiftableClockPostgres {
    /** Accepted by {@link com.example.ecsite.support.isolation.IsolatedDatabaseGuard} as a test PostgreSQL 17. */
    public static final String IMAGE="ecsite-test/postgres-faketime:17";
    private static final String OFFSET="/etc/faketime/offset";
    private static final Map<String,Long> OFFSETS=new ConcurrentHashMap<>();
    private ShiftableClockPostgres() {}

    /** Builds the image (the first build downloads libfaketime from Debian; later builds use the Docker cache),
     * applies the caller's database name and server settings, and starts the container. */
    public static PostgreSQLContainer start(java.util.function.UnaryOperator<PostgreSQLContainer> configure) {
        String image=new ImageFromDockerfile(IMAGE,false).withDockerfileFromBuilder(b->b
            .from("postgres:17")
            .run("apt-get update && apt-get install -y --no-install-recommends libfaketime && rm -rf /var/lib/apt/lists/*"
                +" && ln -s \"$(dpkg -L libfaketime | grep '/faketime/libfaketime.so.1$')\" /usr/local/lib/libfaketime.so.1"
                +" && mkdir -p /etc/faketime && printf '+0' > "+OFFSET+" && chmod 666 "+OFFSET
                // Preload only the server binary: the entrypoint shell hangs when it runs under libfaketime itself.
                +" && B=/usr/lib/postgresql/17/bin && mv $B/postgres $B/postgres.real"
                +" && printf '#!/bin/sh\\nLD_PRELOAD=/usr/local/lib/libfaketime.so.1 exec /usr/lib/postgresql/17/bin/postgres.real \"$@\"\\n' > $B/postgres"
                +" && chmod 755 $B/postgres")
            .env("FAKETIME_TIMESTAMP_FILE",OFFSET)
            .env("FAKETIME_NO_CACHE","1")
            .env("FAKETIME_DONT_FAKE_MONOTONIC","1")
            .build()).get();
        var container=configure.apply(TestPostgres.ready(new PostgreSQLContainer(DockerImageName.parse(image).asCompatibleSubstituteFor("postgres"))));
        container.start();
        OFFSETS.put(container.getContainerId(),0L);
        return container;
    }

    /** The Java clock moved by the same offset, for test doubles whose timestamps the database compares with its
     * own clock (for example a mocked PAY.JP observation time). */
    public static java.time.Clock clock(PostgreSQLContainer container) {
        return java.time.Clock.offset(java.time.Clock.systemUTC(),Duration.ofSeconds(OFFSETS.getOrDefault(container.getContainerId(),0L)));
    }

    /** Moves the server clock forward by {@code by} (whole seconds, rounded up). Never backwards. */
    public static void advance(PostgreSQLContainer container,Duration by) {
        if(by.isNegative())throw new IllegalArgumentException("The database clock only moves forward");
        long seconds=by.getSeconds()+(by.getNano()>0?1:0);
        long next=OFFSETS.merge(container.getContainerId(),seconds,Long::sum);
        try {
            // Write then rename, so the server never reads a half-written offset.
            var result=container.execInContainer("sh","-c","printf '+%d' "+next+" > "+OFFSET+".next && mv "+OFFSET+".next "+OFFSET);
            if(result.getExitCode()!=0)throw new IllegalStateException("Database clock offset not written: "+result.getStderr());
        } catch(java.io.IOException failure) {
            throw new IllegalStateException("Database clock offset not written",failure);
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();throw new IllegalStateException("Database clock offset not written",interrupted);
        }
    }
}
