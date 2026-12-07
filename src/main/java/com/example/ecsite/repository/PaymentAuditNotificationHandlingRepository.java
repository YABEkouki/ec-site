package com.example.ecsite.repository;

import com.example.ecsite.entity.PaymentAuditNotification;
import com.example.ecsite.entity.PaymentAuditNotificationHandling;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface PaymentAuditNotificationHandlingRepository
        extends JpaRepository<PaymentAuditNotificationHandling, Long> {
    @Query(
            value = "select * from payment_audit_notifications where id=:id for update",
            nativeQuery = true)
    Optional<PaymentAuditNotification> lockNotification(
            long id);

    @Query(
            value =
                    "select attempt_no from payment_audit_notification_attempts where"
                        + " notification_id=:id and result='UNKNOWN' order by attempt_no",
            nativeQuery = true)
    List<Integer> findUnknownAttemptNumbers(long id);

    @Query(
            value =
                    """
                    select exists(select 1 from payment_audit_notification_handlings h
                    where h.notification_id=:id and h.handling_status='RESOLVED' and (
                        exists(select 1 from payment_audit_notification_attempts a
                            where a.notification_id=h.notification_id and a.result='UNKNOWN'
                            and not exists(select 1 from payment_audit_notification_handling_history_unknowns u
                                where u.history_id=h.last_resolved_history_id and u.notification_id=h.notification_id and u.attempt_no=a.attempt_no))
                        or exists(select 1 from payment_audit_notification_manual_resend_attempts m
                            where m.notification_id=h.notification_id and m.result='UNKNOWN'
                            and not exists(select 1 from payment_audit_notification_handling_history_manual_unknowns v
                                where v.history_id=h.last_resolved_history_id and v.notification_id=h.notification_id and v.manual_attempt_id=m.id))))
                    """,
            nativeQuery = true)
    boolean needsReconfirmation(long id);
}
