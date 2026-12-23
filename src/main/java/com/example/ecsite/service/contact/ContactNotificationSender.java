package com.example.ecsite.service.contact;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Feature184-A: tells the operations staff that an inquiry arrived. The mail has the number, the category, the time
 * and the admin URL only: the name, the address and the text stay in the database. A failure before the server took
 * the message is retried up to {@code max-attempts}; an uncertain send is never resent. Inquiries older than
 * {@code max-age} (for example while the notice was disabled) expire instead of being sent.
 */
@Component
@ConditionalOnProperty(prefix = "app.contact.notification", name = "enabled", havingValue = "true")
public class ContactNotificationSender {
    private static final Logger log = LoggerFactory.getLogger(ContactNotificationSender.class);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    static final int BATCH = 20;

    private record Pending(long id, ContactCategory category, LocalDateTime receivedAt, int attempts) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ContactNotificationMailClient mail;
    private final Clock clock;
    private final List<String> recipients;
    private final String baseUrl;
    private final int maxAttempts;
    private final Duration maxAge;

    public ContactNotificationSender(JdbcTemplate jdbc, TransactionTemplate tx, ContactNotificationMailClient mail, Clock clock,
            @Value("${app.contact.notification.recipients:}") String recipients,
            @Value("${app.base-url}") String baseUrl,
            @Value("${app.contact.notification.max-attempts:3}") int maxAttempts,
            @Value("${app.contact.notification.max-age:24h}") Duration maxAge) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.mail = mail;
        this.clock = clock;
        this.recipients = Arrays.stream(recipients.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        if (this.recipients.isEmpty())
            throw new IllegalStateException("app.contact.notification.recipients (CONTACT_NOTIFICATION_RECIPIENTS) is required");
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.maxAttempts = maxAttempts;
        this.maxAge = maxAge;
    }

    @Scheduled(fixedDelayString = "${app.contact.notification.fixed-delay:1m}")
    public void tick() {
        try {
            runPass();
        } catch (RuntimeException failure) {
            log.warn("CONTACT_NOTIFICATION pass deferred: error={}", failure.getClass().getSimpleName());
        }
    }

    /** One pass: expire the old ones, then try each pending inquiry once. */
    public void runPass() {
        LocalDateTime now = LocalDateTime.now(clock);
        int expired = jdbc.update("""
                update contact_inquiries set notification_state = 'EXPIRED'
                where notification_state = 'PENDING' and received_at < ?
                """, now.minus(maxAge));
        if (expired > 0) log.info("CONTACT_NOTIFICATION expired={} (older than {})", expired, maxAge);
        List<Long> ids = jdbc.queryForList(
                "select id from contact_inquiries where notification_state = 'PENDING' order by id limit ?", Long.class, BATCH);
        for (long id : ids) tx.executeWithoutResult(status -> sendOne(id));
    }

    private void sendOne(long id) {
        List<Pending> rows = jdbc.query("""
                select id, category, received_at, notification_attempts from contact_inquiries
                where id = ? and notification_state = 'PENDING' for update skip locked
                """, (rs, n) -> new Pending(rs.getLong("id"), ContactCategory.valueOf(rs.getString("category")),
                        rs.getTimestamp("received_at").toLocalDateTime(), rs.getInt("notification_attempts")), id);
        if (rows.isEmpty()) return;
        Pending p = rows.getFirst();
        var outcome = mail.send(recipients, "[お問い合わせ] 受付番号 " + p.id() + "（" + p.category().getDisplayName() + "）", """
                お問い合わせを受け付けました。

                受付番号：%d
                種類：%s
                受付日時：%s

                お名前・メールアドレス・内容は、管理画面で確かめてください。
                %s/admin/contacts/%d
                """.formatted(p.id(), p.category().getDisplayName(), TIME.format(p.receivedAt()), baseUrl, p.id()));
        int attempts = p.attempts() + 1;
        switch (outcome.result()) {
            case SUCCESS -> {
                jdbc.update("""
                        update contact_inquiries set notification_state = 'SENT', notified_at = ?,
                               notification_attempts = ?, notification_failure_code = null where id = ?
                        """, LocalDateTime.now(clock), attempts, id);
                log.info("CONTACT_NOTIFICATION sent id={}", id);
            }
            case FAILURE -> {
                String state = attempts >= maxAttempts ? "FAILED" : "PENDING";
                jdbc.update("""
                        update contact_inquiries set notification_state = ?, notification_attempts = ?,
                               notification_failure_code = ? where id = ?
                        """, state, attempts, outcome.failureCode(), id);
                log.warn("CONTACT_NOTIFICATION failed id={} attempt={} code={} state={}", id, attempts, outcome.failureCode(), state);
            }
            case UNKNOWN -> {
                jdbc.update("""
                        update contact_inquiries set notification_state = 'UNKNOWN', notification_attempts = ?,
                               notification_failure_code = ? where id = ?
                        """, attempts, outcome.failureCode(), id);
                log.warn("CONTACT_NOTIFICATION uncertain id={} code={} (not resent)", id, outcome.failureCode());
            }
        }
    }
}
