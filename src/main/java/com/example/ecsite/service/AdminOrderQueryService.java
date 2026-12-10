package com.example.ecsite.service;

import java.time.Clock;

import com.example.ecsite.dto.ActionRequiredAgingSummary;
import com.example.ecsite.dto.AdminActionRequiredOrderDto;
import com.example.ecsite.dto.AdminAssigneeActionRequiredSummary;
import com.example.ecsite.entity.Order;
import com.example.ecsite.entity.OrderHandlingStatus;
import com.example.ecsite.entity.OrderStatus;
import com.example.ecsite.form.ActionRequiredOrderSort;
import com.example.ecsite.form.AdminActionRequiredOrderSearchForm;
import com.example.ecsite.form.AdminOrderAssigneeFilter;
import com.example.ecsite.form.AdminOrderSearchForm;
import com.example.ecsite.repository.OrderRepository;
import com.example.ecsite.repository.projection.ActionRequiredAgingSummaryProjection;
import com.example.ecsite.repository.projection.AdminActionRequiredOrderSearchProjection;
import com.example.ecsite.service.payment.AdminAuthorizationExpiryQueries;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Feature157-D: the admin screens' order searches and counts (the order list and its CSV, the
 * lists of orders that need action, and the dashboard counts). Moved out of {@link OrderService}
 * unchanged.
 */
@Service
public class AdminOrderQueryService {
    private final Clock clock;

    private final OrderRepository orderRepository;

    public AdminOrderQueryService(OrderRepository orderRepository, Clock clock) {
        this.clock = clock;
        this.orderRepository = orderRepository;
    }

    @Transactional(readOnly = true)
    public Page<Order> searchOrders(
            AdminOrderSearchForm searchForm,
            Long loginAdminAccountId,
            int page,
            int size) {

        List<OrderHandlingStatus> handlingStatuses = searchForm.getHandlingStatus() == null
                ? Arrays.asList(OrderHandlingStatus.values())
                : List.of(searchForm.getHandlingStatus());

        return searchOrders(
                searchForm,
                handlingStatuses,
                loginAdminAccountId,
                page,
                size);
    }

    @Transactional(readOnly = true)
    public Page<AdminActionRequiredOrderDto> searchActionRequiredOrderDetails(
            AdminActionRequiredOrderSearchForm searchForm,
            Long loginAdminAccountId,
            int page,
            int size) {

        AdminOrderAssigneeFilter assigneeFilter = searchForm.getAssigneeFilter();
        if (assigneeFilter == null) {
            assigneeFilter = AdminOrderAssigneeFilter.ALL;
        }

        Long assignedAdminAccountId = switch (assigneeFilter) {
            case ALL, UNASSIGNED -> null;
            case ME -> loginAdminAccountId;
            case SPECIFIC -> searchForm.getAssignedAdminAccountId();
        };

        return searchActionRequiredOrderDetails(
                searchForm,
                assigneeFilter,
                assignedAdminAccountId,
                page,
                size);
    }

    @Transactional(readOnly = true)
    public Page<AdminActionRequiredOrderDto> searchMyAssignedOrderDetails(
            AdminActionRequiredOrderSearchForm searchForm,
            Long loginAdminAccountId,
            int page,
            int size) {

        return searchActionRequiredOrderDetails(
                searchForm,
                AdminOrderAssigneeFilter.ME,
                loginAdminAccountId,
                page,
                size);
    }

    @Transactional(readOnly = true)
    public Page<AdminActionRequiredOrderDto> searchUnassignedOrderDetails(
            AdminActionRequiredOrderSearchForm searchForm,
            int page,
            int size) {

        return searchActionRequiredOrderDetails(
                searchForm,
                AdminOrderAssigneeFilter.UNASSIGNED,
                null,
                page,
                size);
    }

    private Page<AdminActionRequiredOrderDto> searchActionRequiredOrderDetails(
            AdminActionRequiredOrderSearchForm searchForm,
            AdminOrderAssigneeFilter assigneeFilter,
            Long assignedAdminAccountId,
            int page,
            int size) {

        LocalDateTime from = resolveFrom(searchForm.getFrom());
        LocalDateTime toExclusive = resolveToExclusive(searchForm.getTo());

        List<OrderHandlingStatus> handlingStatuses = resolveActionRequiredHandlingStatuses(
                searchForm.getHandlingStatus());

        LocalDate today = LocalDate.now(clock);

        LocalDateTime elapsedCutoffExclusive = resolveElapsedCutoffExclusive(
                searchForm.getMinElapsedDays(),
                today);

        ActionRequiredOrderSort sort = searchForm.getSort() == null
                ? ActionRequiredOrderSort.OLDEST
                : searchForm.getSort();

        Pageable pageable = PageRequest.of(page, size);

        Page<AdminActionRequiredOrderSearchProjection> projectionPage = orderRepository.searchActionRequiredOrders(
                searchForm.getOrderId(),
                searchForm.getUserId(),
                from,
                toExclusive,
                searchForm.getStatus() == null
                        ? null
                        : searchForm.getStatus().name(),
                handlingStatuses.stream()
                        .map(Enum::name)
                        .toList(),
                elapsedCutoffExclusive,
                assigneeFilter.name(),
                assignedAdminAccountId,
                sort.name(),
                pageable);

        List<Long> orderIds = projectionPage.getContent()
                .stream()
                .map(AdminActionRequiredOrderSearchProjection::getOrderId)
                .toList();

        Map<Long, Order> orderMap = orderIds.isEmpty()
                ? Map.of()
                : orderRepository
                        .findAllWithAssignedAdminByIdIn(orderIds)
                        .stream()
                        .collect(Collectors.toMap(
                                Order::getId,
                                Function.identity()));

        return projectionPage.map(projection -> {

            Order order = orderMap.get(projection.getOrderId());

            LocalDateTime updatedAt = projection.getHandlingStatusUpdatedAt();

            Long elapsedDays = updatedAt == null
                    ? null
                    : ChronoUnit.DAYS.between(
                            updatedAt.toLocalDate(),
                            today);

            return new AdminActionRequiredOrderDto(
                    order,
                    updatedAt,
                    elapsedDays);
        });
    }

    @Transactional(readOnly = true)
    public long countMyAssignedActionRequiredOrders(Long loginAdminAccountId) {
        return orderRepository.countByAssignedAdminAccount_IdAndHandlingStatusIn(
                loginAdminAccountId,
                List.of(
                        OrderHandlingStatus.NEEDS_ACTION,
                        OrderHandlingStatus.IN_PROGRESS));
    }

    @Transactional(readOnly = true)
    public long countUnassignedActionRequiredOrders() {

        return orderRepository
                .countByAssignedAdminAccountIsNullAndHandlingStatusIn(
                        List.of(
                                OrderHandlingStatus.NEEDS_ACTION,
                                OrderHandlingStatus.IN_PROGRESS));
    }

    @Transactional(readOnly = true)
    public ActionRequiredAgingSummary getActionRequiredAgingSummary() {
        return getActionRequiredAgingSummary(
                AdminOrderAssigneeFilter.ALL,
                null);
    }

    @Transactional(readOnly = true)
    public ActionRequiredAgingSummary getMyAssignedActionRequiredAgingSummary(
            Long loginAdminAccountId) {

        return getActionRequiredAgingSummary(
                AdminOrderAssigneeFilter.ME,
                loginAdminAccountId);
    }

    @Transactional(readOnly = true)
    public ActionRequiredAgingSummary getUnassignedActionRequiredAgingSummary() {
        return getActionRequiredAgingSummary(
                AdminOrderAssigneeFilter.UNASSIGNED,
                null);
    }

    private ActionRequiredAgingSummary getActionRequiredAgingSummary(
            AdminOrderAssigneeFilter assigneeFilter,
            Long assignedAdminAccountId) {

        LocalDate today = LocalDate.now(clock);

        LocalDateTime threeDaysCutoffExclusive = resolveElapsedCutoffExclusive(3, today);

        LocalDateTime sevenDaysCutoffExclusive = resolveElapsedCutoffExclusive(7, today);

        ActionRequiredAgingSummaryProjection projection = orderRepository.findActionRequiredAgingSummary(
                threeDaysCutoffExclusive,
                sevenDaysCutoffExclusive,
                assigneeFilter.name(),
                assignedAdminAccountId);

        return new ActionRequiredAgingSummary(
                projection.getThreeDaysOrMoreCount(),
                projection.getSevenDaysOrMoreCount());
    }

    private LocalDateTime resolveFrom(LocalDate from) {
        return from == null
                ? LocalDateTime.of(1970, 1, 1, 0, 0)
                : from.atStartOfDay();
    }

    private LocalDateTime resolveToExclusive(LocalDate to) {
        return to == null
                ? LocalDateTime.of(9999, 12, 31, 0, 0)
                : to.plusDays(1).atStartOfDay();
    }

    private List<OrderHandlingStatus> resolveActionRequiredHandlingStatuses(
            OrderHandlingStatus handlingStatus) {

        if (handlingStatus == OrderHandlingStatus.NEEDS_ACTION
                || handlingStatus == OrderHandlingStatus.IN_PROGRESS) {

            return List.of(handlingStatus);
        }

        return List.of(
                OrderHandlingStatus.NEEDS_ACTION,
                OrderHandlingStatus.IN_PROGRESS);
    }

    private LocalDateTime resolveElapsedCutoffExclusive(
            Integer minElapsedDays,
            LocalDate today) {

        if (minElapsedDays == null) {
            return null;
        }

        if (minElapsedDays != 3 && minElapsedDays != 7) {
            return null;
        }

        return today
                .minusDays(minElapsedDays - 1L)
                .atStartOfDay();
    }

    private AdminAuthorizationExpiryQueries authorizationExpiries;

    /** Feature135-A2. Spring always injects it; hand-built unit fixtures predate it and ignore the expiry filter. */
    @Autowired
    void setAuthorizationExpiries(AdminAuthorizationExpiryQueries authorizationExpiries) {
        this.authorizationExpiries = authorizationExpiries;
    }

    /** Unfiltered searches keep the original repository query; the expiry filter adds an ID restriction. */
    private Page<Order> search(AdminOrderSearchForm searchForm, Long orderId, Long userId, LocalDateTime from,
            LocalDateTime toExclusive, OrderStatus status, List<OrderHandlingStatus> handlingStatuses,
            String assigneeFilter, Long assignedAdminAccountId, Pageable pageable) {
        if (!expiryFiltered(searchForm) && searchForm.getShippingPreparation() == null) {
            return orderRepository.search(orderId, userId, from, toExclusive, status, handlingStatuses,
                    assigneeFilter, assignedAdminAccountId, pageable);
        }
        return orderRepository.search(orderId, userId, from, toExclusive, status, handlingStatuses,
                assigneeFilter, assignedAdminAccountId, expiryFiltered(searchForm), expiryOrderIds(searchForm),
                searchForm.getShippingPreparation() == null ? "ANY" : searchForm.getShippingPreparation().name(), pageable);
    }

    private boolean expiryFiltered(AdminOrderSearchForm searchForm) {
        return searchForm.getAuthorizationExpiry() != null && authorizationExpiries != null;
    }

    /** Never empty: JPQL "IN ()" is invalid, and no order has a negative ID. */
    private List<Long> expiryOrderIds(AdminOrderSearchForm searchForm) {
        if (!expiryFiltered(searchForm)) return List.of(-1L);
        var ids = authorizationExpiries.orderIds(searchForm.getAuthorizationExpiry());
        return ids.isEmpty() ? List.of(-1L) : ids;
    }

    private Page<Order> searchOrders(
            AdminOrderSearchForm searchForm,
            List<OrderHandlingStatus> handlingStatuses,
            Long loginAdminAccountId,
            int page,
            int size) {

        LocalDateTime from = resolveFrom(searchForm.getFrom());
        LocalDateTime toExclusive = resolveToExclusive(searchForm.getTo());

        AdminOrderAssigneeFilter assigneeFilter = searchForm.getAssigneeFilter();

        if (assigneeFilter == null) {
            assigneeFilter = AdminOrderAssigneeFilter.ALL;
        }

        Long assignedAdminAccountId = resolveAssignedAdminAccountId(
                assigneeFilter,
                searchForm.getAssignedAdminAccountId(),
                loginAdminAccountId);

        Pageable pageable = PageRequest.of(page, size);

        return search(searchForm,
                searchForm.getOrderId(),
                searchForm.getUserId(),
                from,
                toExclusive,
                searchForm.getStatus(),
                handlingStatuses,
                assigneeFilter.name(),
                assignedAdminAccountId,
                pageable);
    }

    @Transactional(readOnly = true)
    public List<Order> searchAllOrders(
            AdminOrderSearchForm searchForm,
            Long loginAdminAccountId) {

        LocalDateTime from = resolveFrom(searchForm.getFrom());
        LocalDateTime toExclusive = resolveToExclusive(searchForm.getTo());

        List<OrderHandlingStatus> handlingStatuses = searchForm.getHandlingStatus() == null
                ? Arrays.asList(OrderHandlingStatus.values())
                : List.of(searchForm.getHandlingStatus());

        AdminOrderAssigneeFilter assigneeFilter = searchForm.getAssigneeFilter();

        if (assigneeFilter == null) {
            assigneeFilter = AdminOrderAssigneeFilter.ALL;
        }

        Long assignedAdminAccountId = resolveAssignedAdminAccountId(
                assigneeFilter,
                searchForm.getAssignedAdminAccountId(),
                loginAdminAccountId);

        Page<Order> orderPage = search(searchForm,
                searchForm.getOrderId(),
                searchForm.getUserId(),
                from,
                toExclusive,
                searchForm.getStatus(),
                handlingStatuses,
                assigneeFilter.name(),
                assignedAdminAccountId,
                Pageable.unpaged());

        return orderPage.getContent();
    }

    @Transactional(readOnly = true)
    public long countOrdersByStatus(
            OrderStatus status) {

        return orderRepository.countByStatus(status);
    }

    @Transactional(readOnly = true)
    public long countOrdersByHandlingStatus(OrderHandlingStatus handlingStatus) {
        return orderRepository.countByHandlingStatus(handlingStatus);
    }

    public List<AdminAssigneeActionRequiredSummary> getActionRequiredOrderCountsByAssignee() {

        LocalDate today = LocalDate.now(clock);

        LocalDateTime threeDaysCutoffExclusive = resolveElapsedCutoffExclusive(3, today);

        LocalDateTime sevenDaysCutoffExclusive = resolveElapsedCutoffExclusive(7, today);

        return orderRepository
                .findActionRequiredOrderCountsByAssignee(
                        threeDaysCutoffExclusive,
                        sevenDaysCutoffExclusive)
                .stream()
                .map(projection -> new AdminAssigneeActionRequiredSummary(
                        projection.getAdminAccountId(),
                        projection.getUsername(),
                        projection.getEnabled(),
                        projection.getOrderCount(),
                        projection.getThreeDaysOrMoreCount(),
                        projection.getSevenDaysOrMoreCount()))
                .toList();
    }

    private Long resolveAssignedAdminAccountId(
            AdminOrderAssigneeFilter assigneeFilter,
            Long selectedAdminAccountId,
            Long loginAdminAccountId) {

        return switch (assigneeFilter) {
            case ALL, UNASSIGNED -> null;
            case ME -> loginAdminAccountId;
            case SPECIFIC -> selectedAdminAccountId;
        };
    }
}
