package com.example.ecsite.service.contact;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.example.ecsite.form.ContactForm;
import com.example.ecsite.service.contact.ContactNotificationMailClient.Outcome;
import com.example.ecsite.service.contact.ContactNotificationMailClient.Result;
import com.example.ecsite.support.TestPostgres;

/** Feature184-A: the staff notice carries no personal data, retries only safe failures and expires old inquiries. */
@SpringBootTest(properties = {"app.payment.discrepancy-audit.notification.enabled=false",
        "app.payment.discrepancy-audit.enabled=false", "app.payment.reconciliation.enabled=false",
        "spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.show-sql=false"})
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ContactNotificationPostgresTest {

    @Container static final PostgreSQLContainer POSTGRES = TestPostgres.container();

    @DynamicPropertySource static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user", POSTGRES::getUsername);
        r.add("spring.flyway.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired ContactInquiryService inquiries;
    @Autowired Clock clock;

    record Sent(List<String> to, String subject, String body) {}

    /** Answers with the queued outcomes (SUCCESS when empty) and records what would have been sent. */
    static class FakeClient extends ContactNotificationMailClient {
        final Deque<Result> answers = new ArrayDeque<>();
        final List<Sent> sent = new ArrayList<>();

        FakeClient() {
            super(new JavaMailSenderImpl(), "shop@example.com", Duration.ofSeconds(1));
        }

        @Override public Outcome send(List<String> recipients, String subject, String body) {
            sent.add(new Sent(recipients, subject, body));
            Result r = answers.isEmpty() ? Result.SUCCESS : answers.removeFirst();
            return new Outcome(r, switch (r) { case SUCCESS -> null; case FAILURE -> "SMTP_CONNECT_FAILED"; case UNKNOWN -> "SMTP_SEND_UNCERTAIN"; });
        }
    }

    FakeClient client = new FakeClient();

    ContactNotificationSender sender(String recipients) {
        return new ContactNotificationSender(jdbc, tx, client, clock, recipients, "https://shop.example/", 3, Duration.ofHours(24));
    }

    @BeforeEach void onlyThisTestsInquiries() {
        jdbc.update("update contact_inquiries set notification_state='EXPIRED' where notification_state='PENDING'");
    }

    long inquiry(String body) {
        var form = new ContactForm();
        form.setName("秘密 花子");
        form.setEmail("secret-person@example.com");
        form.setCategory(ContactCategory.PRODUCT);
        form.setBody(body);
        return inquiries.receive(form, null);
    }

    Map<String, Object> row(long id) {
        return jdbc.queryForMap("select * from contact_inquiries where id=?", id);
    }

    @Test void theNoticeHasTheNumberAndCategoryButNoPersonalData() {
        long id = inquiry("とても個人的な内容");
        sender(" ops1@example.com, ops2@example.com ").runPass();
        assertThat(client.sent).singleElement().satisfies(s -> {
            assertThat(s.to()).containsExactly("ops1@example.com", "ops2@example.com");
            assertThat(s.subject()).isEqualTo("[お問い合わせ] 受付番号 " + id + "（商品について）");
            assertThat(s.body()).contains("受付番号：" + id).contains("https://shop.example/admin/contacts/" + id)
                    .doesNotContain("秘密").doesNotContain("secret-person").doesNotContain("個人的");
        });
        var r = row(id);
        assertThat(r).containsEntry("notification_state", "SENT").containsEntry("notification_attempts", 1);
        assertThat(r.get("notified_at")).isNotNull();
        sender("ops1@example.com").runPass();
        assertThat(client.sent).hasSize(1);   // never sent twice
    }

    @Test void aFailureBeforeTheServerTookItIsRetriedUpToThreeTimes() {
        long id = inquiry("retry");
        client.answers.addAll(List.of(Result.FAILURE, Result.FAILURE, Result.FAILURE));
        var s = sender("ops@example.com");
        s.runPass();
        assertThat(row(id)).containsEntry("notification_state", "PENDING").containsEntry("notification_attempts", 1)
                .containsEntry("notification_failure_code", "SMTP_CONNECT_FAILED");
        s.runPass();
        s.runPass();
        assertThat(row(id)).containsEntry("notification_state", "FAILED").containsEntry("notification_attempts", 3);
        s.runPass();
        assertThat(client.sent).hasSize(3);
    }

    @Test void anUncertainSendIsNeverResent() {
        long id = inquiry("unknown");
        client.answers.add(Result.UNKNOWN);
        var s = sender("ops@example.com");
        s.runPass();
        s.runPass();
        assertThat(row(id)).containsEntry("notification_state", "UNKNOWN").containsEntry("notification_failure_code", "SMTP_SEND_UNCERTAIN");
        assertThat(client.sent).hasSize(1);
    }

    @Test void anInquiryOlderThanMaxAgeExpiresInsteadOfBeingSent() {
        long id = inquiry("old");
        jdbc.update("update contact_inquiries set received_at = received_at - interval '25 hours' where id=?", id);
        sender("ops@example.com").runPass();
        assertThat(row(id)).containsEntry("notification_state", "EXPIRED");
        assertThat(client.sent).isEmpty();
    }

    @Test void recipientsAreRequired() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> sender(" , "))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("CONTACT_NOTIFICATION_RECIPIENTS");
    }
}
