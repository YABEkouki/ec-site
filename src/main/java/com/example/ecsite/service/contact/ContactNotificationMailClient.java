package com.example.ecsite.service.contact;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Properties;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

/**
 * Feature184-A: a private SMTP sender with bounded timeouts for the staff notice (same approach as Feature133's
 * CustomerOrderNotificationMailClient), so a hanging server never holds the shared scheduler thread for long.
 */
@Component
@ConditionalOnProperty(prefix = "app.contact.notification", name = "enabled", havingValue = "true")
public class ContactNotificationMailClient {

    public enum Result { SUCCESS, FAILURE, UNKNOWN }

    public record Outcome(Result result, String failureCode) {}

    private final JavaMailSenderImpl sender;
    private final String from;

    public ContactNotificationMailClient(JavaMailSender shared, @Value("${app.mail.from}") String from,
            @Value("${app.contact.notification.smtp-timeout:10s}") Duration timeout) {
        if (!(shared instanceof JavaMailSenderImpl existing))
            throw new IllegalStateException("Contact notification requires a configurable mail sender");
        this.from = from;
        sender = new JavaMailSenderImpl();
        sender.setHost(existing.getHost());
        sender.setPort(existing.getPort());
        sender.setProtocol(existing.getProtocol());
        sender.setUsername(existing.getUsername());
        sender.setPassword(existing.getPassword());
        sender.setDefaultEncoding(StandardCharsets.UTF_8.name());
        var copied = new Properties();
        for (String key : existing.getSession().getProperties().stringPropertyNames())
            copied.setProperty(key, existing.getSession().getProperty(key));
        copied.putAll(existing.getJavaMailProperties());
        copied.setProperty("mail.debug", "false");
        for (String protocol : new String[] {"smtp", "smtps"})
            for (String key : new String[] {"connectiontimeout", "timeout", "writetimeout"})
                copied.setProperty("mail." + protocol + "." + key, Long.toString(timeout.toMillis()));
        sender.setJavaMailProperties(copied);
    }

    /** Never throws; addresses and SMTP diagnostics never leave this method. */
    public Outcome send(List<String> recipients, String subject, String body) {
        MimeMessage message;
        try {
            message = sender.createMimeMessage();
            var helper = new MimeMessageHelper(message, StandardCharsets.UTF_8.name());
            helper.setFrom(from);
            helper.setTo(recipients.toArray(String[]::new));
            helper.setSubject(subject);
            helper.setText(body, false);
        } catch (MessagingException | RuntimeException failure) {
            return new Outcome(Result.FAILURE, "MESSAGE_PREPARATION_FAILED");
        }
        try {
            sender.send(message);
            return new Outcome(Result.SUCCESS, null);
        } catch (MailAuthenticationException failure) {
            return new Outcome(Result.FAILURE, "SMTP_AUTHENTICATION_FAILED");
        } catch (RuntimeException failure) {
            return neverConnected(failure)
                    ? new Outcome(Result.FAILURE, "SMTP_CONNECT_FAILED")
                    : new Outcome(Result.UNKNOWN, "SMTP_SEND_UNCERTAIN");
        }
    }

    /** True only when the connection itself could not be opened, so no message data reached the server. */
    static boolean neverConnected(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof UnknownHostException) return true;
            if (t instanceof MessagingException m && m.getNextException() != null && neverConnected(m.getNextException()))
                return true;
            if (t instanceof MailSendException s)
                for (Exception inner : s.getFailedMessages().values())
                    if (neverConnected(inner)) return true;
            if (t.getCause() == t) break;
        }
        return false;
    }
}
