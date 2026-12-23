package com.example.ecsite.service.contact;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.ecsite.form.AdminContactUpdateForm;
import com.example.ecsite.form.ContactForm;

/**
 * Feature184-A: inquiries from the contact form. Logs carry the number, the category and the user id only, never the
 * name, the address or the text.
 */
@Service
public class ContactInquiryService {
    private static final Logger log = LoggerFactory.getLogger(ContactInquiryService.class);
    public static final int PAGE_SIZE = 50;

    /** The list filter: {@code OPEN} (未対応と対応中, the default), one status, or {@code ALL}. */
    public enum Filter {
        OPEN("未完了（未対応・対応中）"), NEW("未対応"), IN_PROGRESS("対応中"), DONE("完了"), ALL("すべて");

        private final String displayName;

        Filter(String displayName) {
            this.displayName = displayName;
        }

        public String getDisplayName() {
            return displayName;
        }

        String condition() {
            return switch (this) {
                case OPEN -> "c.status in ('NEW','IN_PROGRESS')";
                case ALL -> "true";
                default -> "c.status='" + name() + "'";
            };
        }
    }

    public record Row(long id, LocalDateTime receivedAt, ContactCategory category, String name, String orderNumber,
            ContactStatus status, String assignee, boolean member) {}

    public record Detail(long id, Long userId, String name, String email, ContactCategory category, String orderNumber,
            boolean orderExists, String body, LocalDateTime receivedAt, ContactStatus status, Long assigneeAdminAccountId,
            String assignee, String staffMemo, int version, LocalDateTime updatedAt, String updatedBy,
            String notificationState, LocalDateTime notifiedAt) {}

    public record Admin(long id, String username) {}

    public record Page(List<Row> rows, int page, boolean hasNext, long total) {}

    /** What the form starts with for a member: their e-mail address and the name on their profile, when known. */
    public record Prefill(String name, String email) {}

    public static class StaleVersionException extends RuntimeException {
        public StaleVersionException() {
            super("contact inquiry was updated by someone else");
        }
    }

    public static class UnknownAssigneeException extends RuntimeException {
        public UnknownAssigneeException() {
            super("assignee is not an active admin account");
        }
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public ContactInquiryService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional
    public long receive(ContactForm form, Long userId) {
        LocalDateTime now = LocalDateTime.now(clock);
        String orderNumber = form.getOrderNumber() == null || form.getOrderNumber().isBlank() ? null : form.getOrderNumber().trim();
        Long id = jdbc.queryForObject("""
                insert into contact_inquiries(user_id, name, email, category, order_number, body, received_at, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, ?) returning id
                """, Long.class, userId, form.getName().trim(), form.getEmail().trim(), form.getCategory().name(),
                orderNumber, form.getBody().strip(), now, now);
        log.info("CONTACT_RECEIVED id={} category={} userId={}", id, form.getCategory(), userId);
        return id;
    }

    @Transactional(readOnly = true)
    public Prefill prefill(long userId) {
        return jdbc.query("""
                select coalesce(p.name, '') name, coalesce(u.email, '') email
                from users u left join user_profiles p on p.user_id = u.id where u.id = ?
                """, (rs, n) -> new Prefill(rs.getString("name"), rs.getString("email")), userId)
                .stream().findFirst().orElse(new Prefill("", ""));
    }

    @Transactional(readOnly = true)
    public Page list(Filter filter, int page) {
        int safePage = Math.max(page, 0);
        long total = jdbc.queryForObject("select count(*) from contact_inquiries c where " + filter.condition(), Long.class);
        List<Row> rows = jdbc.query("""
                select c.id, c.received_at, c.category, c.name, c.order_number, c.status, a.username assignee,
                       c.user_id is not null member
                from contact_inquiries c left join admin_accounts a on a.id = c.assignee_admin_account_id
                where %s order by c.received_at desc, c.id desc limit ? offset ?
                """.formatted(filter.condition()),
                (rs, n) -> new Row(rs.getLong("id"), rs.getTimestamp("received_at").toLocalDateTime(),
                        ContactCategory.valueOf(rs.getString("category")), rs.getString("name"), rs.getString("order_number"),
                        ContactStatus.valueOf(rs.getString("status")), rs.getString("assignee"), rs.getBoolean("member")),
                PAGE_SIZE + 1, (long) safePage * PAGE_SIZE);
        boolean hasNext = rows.size() > PAGE_SIZE;
        return new Page(hasNext ? rows.subList(0, PAGE_SIZE) : rows, safePage, hasNext, total);
    }

    @Transactional(readOnly = true)
    public long openCount() {
        return jdbc.queryForObject("select count(*) from contact_inquiries where status = 'NEW'", Long.class);
    }

    @Transactional(readOnly = true)
    public Optional<Detail> find(long id) {
        return jdbc.query("""
                select c.*, a.username assignee, b.username updated_by,
                       c.order_number is not null and exists(select 1 from orders o where o.id = c.order_number::bigint) order_exists
                from contact_inquiries c
                left join admin_accounts a on a.id = c.assignee_admin_account_id
                left join admin_accounts b on b.id = c.updated_by_admin_account_id
                where c.id = ?
                """, (rs, n) -> new Detail(rs.getLong("id"), (Long) rs.getObject("user_id"), rs.getString("name"),
                        rs.getString("email"), ContactCategory.valueOf(rs.getString("category")), rs.getString("order_number"),
                        rs.getBoolean("order_exists"), rs.getString("body"), rs.getTimestamp("received_at").toLocalDateTime(),
                        ContactStatus.valueOf(rs.getString("status")), (Long) rs.getObject("assignee_admin_account_id"),
                        rs.getString("assignee"), rs.getString("staff_memo"), rs.getInt("version"),
                        rs.getTimestamp("updated_at").toLocalDateTime(), rs.getString("updated_by"),
                        rs.getString("notification_state"),
                        rs.getTimestamp("notified_at") == null ? null : rs.getTimestamp("notified_at").toLocalDateTime()),
                id).stream().findFirst();
    }

    /** Admin accounts that can be chosen as the assignee: not deleted and enabled. */
    @Transactional(readOnly = true)
    public List<Admin> assignableAdmins() {
        return jdbc.query("select id, username from admin_accounts where deleted_at is null and enabled order by id",
                (rs, n) -> new Admin(rs.getLong("id"), rs.getString("username")));
    }

    /** @return false when the inquiry does not exist */
    @Transactional
    public boolean update(long id, AdminContactUpdateForm form, long adminAccountId) {
        Long assignee = form.getAssigneeAdminAccountId();
        if (assignee != null) {
            Integer active = jdbc.queryForObject(
                    "select count(*) from admin_accounts where id = ? and deleted_at is null and enabled", Integer.class, assignee);
            if (active == null || active == 0) throw new UnknownAssigneeException();
        }
        String memo = form.getStaffMemo() == null || form.getStaffMemo().isBlank() ? null : form.getStaffMemo().strip();
        int updated = jdbc.update("""
                update contact_inquiries
                set status = ?, assignee_admin_account_id = ?, staff_memo = ?, version = version + 1,
                    updated_at = ?, updated_by_admin_account_id = ?
                where id = ? and version = ?
                """, form.getStatus().name(), assignee, memo, LocalDateTime.now(clock), adminAccountId, id, form.getVersion());
        if (updated == 1) {
            log.info("CONTACT_UPDATED id={} status={} assigneeAdminAccountId={} by adminAccountId={}",
                    id, form.getStatus(), assignee, adminAccountId);
            return true;
        }
        Integer exists = jdbc.queryForObject("select count(*) from contact_inquiries where id = ?", Integer.class, id);
        if (exists != null && exists > 0) throw new StaleVersionException();
        return false;
    }
}
