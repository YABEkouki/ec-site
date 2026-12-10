package com.example.ecsite.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.ecsite.entity.AdminAccount;
import com.example.ecsite.entity.AdminRole;
import com.example.ecsite.entity.Order;
import com.example.ecsite.repository.AdminAccountRepository;
import com.example.ecsite.repository.OrderRepository;

/**
 * Feature164: a システム管理者 deletes an administrator account (docs/feature164/admin-delete.md). The row stays,
 * disabled and frozen by V125; the orders it was assigned to are unassigned with an assignee history row each.
 * Lock order: the account row first, then its orders by id. An assignment made at the same moment either waits for
 * this deletion and is refused (V125 trigger), or commits first and is then unassigned here.
 */
@Service
public class AdminAccountDeletionService {

    public static final String SYSTEM_ADMIN_MESSAGE =
            "システム管理者は削除できません。先に権限を変更してください。";
    public static final String ALREADY_DELETED_MESSAGE =
            "この管理者アカウントはすでに削除されています。";
    public static final String SELF_MESSAGE =
            "ログイン中の管理者アカウントは削除できません。";

    public record Result(String username, int unassignedOrderCount) {
    }

    private final AdminAccountRepository adminAccountRepository;
    private final OrderRepository orderRepository;
    private final OrderAssigneeHistoryService orderAssigneeHistoryService;
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    public AdminAccountDeletionService(
            AdminAccountRepository adminAccountRepository,
            OrderRepository orderRepository,
            OrderAssigneeHistoryService orderAssigneeHistoryService,
            JdbcTemplate jdbcTemplate,
            Clock clock) {
        this.adminAccountRepository = adminAccountRepository;
        this.orderRepository = orderRepository;
        this.orderAssigneeHistoryService = orderAssigneeHistoryService;
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
    }

    @Transactional
    public Result delete(Long id, Long actorAdminAccountId, String actorUsername) {
        if (id.equals(actorAdminAccountId)) {
            throw new IllegalArgumentException(SELF_MESSAGE);
        }
        AdminAccount account = adminAccountRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new IllegalArgumentException(
                        "管理者アカウントが見つかりません。id=" + id));
        if (account.isDeleted()) {
            throw new IllegalArgumentException(ALREADY_DELETED_MESSAGE);
        }
        if (account.getRole() == AdminRole.SYSTEM_ADMIN) {
            throw new IllegalArgumentException(SYSTEM_ADMIN_MESSAGE);
        }

        List<Order> orders = orderRepository.findByAssignedAdminAccountIdForUpdate(id);
        UUID changeEventId = UUID.randomUUID();
        for (Order order : orders) {
            order.changeAssignedAdminAccount(null);
            orderAssigneeHistoryService.record(
                    order,
                    account.getId(),
                    account.getUsername(),
                    null,
                    null,
                    actorAdminAccountId,
                    actorUsername,
                    changeEventId);
        }

        // V97 records the permission removal with this administrator as the one who made it.
        jdbcTemplate.queryForObject(
                "select set_config('ecsite.actor_admin_account_id', ?, true)",
                String.class,
                String.valueOf(actorAdminAccountId));
        account.markDeleted(actorAdminAccountId, LocalDateTime.now(clock));
        try {
            adminAccountRepository.saveAndFlush(account);
        } catch (DataIntegrityViolationException e) {
            // The checks above make this unreachable unless V125 disagrees; never report a partial deletion.
            throw new IllegalStateException("管理者アカウントを削除できませんでした。", e);
        }
        return new Result(account.getUsername(), orders.size());
    }
}
