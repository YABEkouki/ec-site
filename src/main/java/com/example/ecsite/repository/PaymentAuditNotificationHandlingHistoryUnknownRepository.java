package com.example.ecsite.repository;

import com.example.ecsite.entity.PaymentAuditNotificationHandlingHistoryUnknown;
import com.example.ecsite.entity.PaymentAuditNotificationHandlingHistoryUnknownId;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface PaymentAuditNotificationHandlingHistoryUnknownRepository
        extends JpaRepository<
                PaymentAuditNotificationHandlingHistoryUnknown,
                PaymentAuditNotificationHandlingHistoryUnknownId> {
    List<PaymentAuditNotificationHandlingHistoryUnknown> findByHistoryIdOrderByAttemptNoAsc(
            Long historyId);
}
