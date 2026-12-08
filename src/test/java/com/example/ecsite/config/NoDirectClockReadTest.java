package com.example.ecsite.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * Feature160: application code never reads the JVM clock without a zone or clock. Services take the shared
 * Clock bean (TimeConfig); entities use TokyoTime. Comments are not checked differently: write such examples
 * without the parentheses.
 */
class NoDirectClockReadTest {
    private static final Pattern DIRECT = Pattern.compile(
            "\\b(LocalDateTime|LocalDate|LocalTime|Instant|OffsetDateTime|ZonedDateTime|YearMonth|Year)\\.now\\(\\s*\\)"
                    + "|System\\.currentTimeMillis\\(\\)|new\\s+(java\\.util\\.)?Date\\(\\s*\\)");

    @Test void mainCodeReadsTimeOnlyThroughTheClockOrTokyoTime() throws IOException {
        List<String> found;
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            found = files.filter(p -> p.toString().endsWith(".java")).flatMap(p -> {
                try {
                    var lines = Files.readAllLines(p);
                    return java.util.stream.IntStream.range(0, lines.size())
                            .filter(i -> DIRECT.matcher(lines.get(i)).find())
                            .mapToObj(i -> p + ":" + (i + 1) + ": " + lines.get(i).strip());
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }).toList();
        }
        assertThat(found).as("direct clock reads").isEmpty();
    }

    @Test void theGuardRecognisesTheForms() {
        assertThat(DIRECT.matcher("var a = LocalDateTime.now();").find()).isTrue();
        assertThat(DIRECT.matcher("Instant.now( )").find()).isTrue();
        assertThat(DIRECT.matcher("new Date()").find()).isTrue();
        assertThat(DIRECT.matcher("LocalDateTime.now(clock)").find()).isFalse();
        assertThat(DIRECT.matcher("TokyoTime.now()").find()).isFalse();
        assertThat(DIRECT.matcher("clock.instant()").find()).isFalse();
    }
}
