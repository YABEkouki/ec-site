package com.example.ecsite.service.operations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;

import com.example.ecsite.service.operations.OperationsStatusService.Alert;
import com.example.ecsite.service.operations.OperationsStatusService.Status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/** Feature183: an alert is logged at ERROR once, again after remind-after, and its clearing at INFO. */
class OperationsAlertWatchTest {
    static final Alert F125 = new Alert("F125_RUNTIME_UNAVAILABLE", "一括編集（Feature125）の runtime が使えません（RUNNING）。");
    static final Alert MAIL = new Alert("FAILURES_CUSTOMER_NOTIFICATION_1", "お客様への注文メール：送信できず（上限）が 2 件あります。");

    OperationsStatusService service = mock(OperationsStatusService.class);
    Instant now = Instant.parse("2026-12-22T00:00:00Z");
    Clock clock = new Clock() {
        @Override public ZoneId getZone() { return ZoneId.of("Asia/Tokyo"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    };
    OperationsAlertWatch watch = new OperationsAlertWatch(service, clock, Duration.ofHours(24));
    Logger logger = (Logger) LoggerFactory.getLogger(OperationsAlertWatch.class);
    Level previous;
    ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach void capture() {
        previous = logger.getLevel();
        logger.setLevel(Level.INFO);
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach void release() {
        logger.detachAppender(appender);
        appender.stop();
        logger.setLevel(previous);
    }

    void alerts(Alert... alerts) {
        doReturn(new Status(List.of(), List.of(), null, null, List.of(), List.of(alerts), null)).when(service).read();
    }

    List<String> drain() {
        var lines = new ArrayList<String>();
        for (ILoggingEvent e : appender.list) lines.add(e.getLevel() + " " + e.getFormattedMessage());
        appender.list.clear();
        return lines;
    }

    @Test void nothingIsLoggedWhileAllIsWell() {
        alerts();
        watch.check();
        watch.check();
        assertThat(drain()).isEmpty();
    }

    @Test void aNewAlertIsLoggedOnceAtErrorAndItsClearingAtInfo() {
        alerts(F125);
        watch.check();
        assertThat(drain()).containsExactly("ERROR OPERATIONS_ALERT key=F125_RUNTIME_UNAVAILABLE " + F125.message());
        now = now.plus(Duration.ofMinutes(5));
        watch.check();
        assertThat(drain()).isEmpty();
        alerts(F125, MAIL);
        watch.check();
        assertThat(drain()).containsExactly("ERROR OPERATIONS_ALERT key=FAILURES_CUSTOMER_NOTIFICATION_1 " + MAIL.message());
        alerts(MAIL);
        watch.check();
        assertThat(drain()).containsExactly("INFO OPERATIONS_ALERT_CLEARED key=F125_RUNTIME_UNAVAILABLE since=2026-12-22T09:00+09:00");
        // It comes back: a new alert again.
        alerts(F125, MAIL);
        watch.check();
        assertThat(drain()).singleElement().asString().startsWith("ERROR OPERATIONS_ALERT key=F125_RUNTIME_UNAVAILABLE ");
    }

    @Test void anAlertStillActiveIsLoggedAgainAfterRemindAfter() {
        alerts(F125);
        watch.check();
        drain();
        now = now.plus(Duration.ofHours(24)).minusSeconds(1);
        watch.check();
        assertThat(drain()).isEmpty();
        now = now.plusSeconds(1);
        watch.check();
        assertThat(drain()).containsExactly("ERROR OPERATIONS_ALERT key=F125_RUNTIME_UNAVAILABLE still active since 2026-12-22T09:00+09:00 "
                + F125.message());
        now = now.plus(Duration.ofHours(23));
        watch.check();
        assertThat(drain()).isEmpty();
    }

    @Test void aChangedCountKeepsTheSameAlert() {
        alerts(MAIL);
        watch.check();
        drain();
        alerts(new Alert(MAIL.key(), "お客様への注文メール：送信できず（上限）が 3 件あります。"));
        watch.check();
        assertThat(drain()).isEmpty();
    }

    @Test void anUnreadableStatusIsDeferredAndForgetsNothing() {
        alerts(F125);
        watch.check();
        drain();
        doThrow(new DataAccessResourceFailureException("down")).when(service).read();
        watch.check();
        assertThat(drain()).containsExactly("WARN OPERATIONS_ALERT check deferred: error=DataAccessResourceFailureException");
        alerts(F125);
        watch.check();
        assertThat(drain()).isEmpty();
    }
}
