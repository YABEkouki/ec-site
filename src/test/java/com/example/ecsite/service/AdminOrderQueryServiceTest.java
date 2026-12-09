package com.example.ecsite.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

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
import com.example.ecsite.repository.projection.AdminAssigneeActionRequiredCountProjection;

/**
 * Feature157-E3: the admin searches and counts of {@link AdminOrderQueryService}, moved here from
 * OrderServiceTest.
 */
@ExtendWith(MockitoExtension.class)
class AdminOrderQueryServiceTest {

    private static final List<OrderHandlingStatus> ALL_HANDLING_STATUSES = List.of(OrderHandlingStatus.values());

    @Mock
    private OrderRepository orderRepository;

    private AdminOrderQueryService queries() {
        return new AdminOrderQueryService(orderRepository, java.time.Clock.system(com.example.ecsite.config.TokyoTime.ZONE));
    }

    private Order createOrder(Long userId, int totalAmount) {
        LocalDateTime orderedAt = LocalDateTime.of(2026, 9, 28, 10, 0);
        LocalDateTime changeDeadlineAt =
                new OrderDeadlineCalculator(LocalTime.of(14, 0)).calculate(orderedAt);
        return com.example.ecsite.support.TestOrders.accepted(
                userId, totalAmount, orderedAt, changeDeadlineAt);
    }

    @Test
    void countOrdersByStatusReturnsRepositoryCount() {

        OrderStatus status = OrderStatus.ORDERED;

        when(orderRepository.countByStatus(status))
                .thenReturn(5L);

        long actualCount = queries().countOrdersByStatus(status);

        assertEquals(5L, actualCount);

        verify(orderRepository)
                .countByStatus(status);
    }

    @Test
    void countOrdersByHandlingStatusReturnsRepositoryCount() {

        when(orderRepository.countByHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION))
                .thenReturn(3L);

        long result = queries().countOrdersByHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        assertEquals(3L, result);
    }

    @Test
    void searchOrdersConvertsDateRangeAndCallsRepository() {

        AdminOrderSearchForm searchForm = new AdminOrderSearchForm();
        searchForm.setOrderId(123L);
        searchForm.setUserId(456L);
        searchForm.setFrom(LocalDate.of(2026, 8, 10));
        searchForm.setTo(LocalDate.of(2026, 8, 20));
        searchForm.setStatus(OrderStatus.PAID);

        Page<Order> expected = new PageImpl<>(List.of());

        when(orderRepository.search(
                123L,
                456L,
                LocalDateTime.of(2026, 8, 10, 0, 0),
                LocalDateTime.of(2026, 8, 21, 0, 0),
                OrderStatus.PAID,
                ALL_HANDLING_STATUSES,
                "ALL",
                null,
                PageRequest.of(2, 20)))
                .thenReturn(expected);

        Page<Order> actual = queries().searchOrders(
                searchForm,
                1L,
                2,
                20);

        assertSame(expected, actual);

        verify(orderRepository).search(
                123L,
                456L,
                LocalDateTime.of(2026, 8, 10, 0, 0),
                LocalDateTime.of(2026, 8, 21, 0, 0),
                OrderStatus.PAID,
                ALL_HANDLING_STATUSES,
                "ALL",
                null,
                PageRequest.of(2, 20));
    }

    @Test
    void searchOrdersUsesDefaultDateRangeWhenDatesAreNotSpecified() {

        AdminOrderSearchForm searchForm = new AdminOrderSearchForm();

        Page<Order> expected = new PageImpl<>(List.of());

        when(orderRepository.search(
                null,
                null,
                LocalDateTime.of(1970, 1, 1, 0, 0),
                LocalDateTime.of(9999, 12, 31, 0, 0),
                null,
                ALL_HANDLING_STATUSES,
                "ALL",
                null,
                PageRequest.of(0, 10)))
                .thenReturn(expected);

        Page<Order> actual = queries().searchOrders(
                searchForm,
                1L,
                0,
                10);

        assertSame(expected, actual);

        verify(orderRepository).search(
                null,
                null,
                LocalDateTime.of(1970, 1, 1, 0, 0),
                LocalDateTime.of(9999, 12, 31, 0, 0),
                null,
                ALL_HANDLING_STATUSES,
                "ALL",
                null,
                PageRequest.of(0, 10));
    }

    @Test
    void searchOrdersFiltersByUnassignedAssignee() {

        AdminOrderSearchForm searchForm = new AdminOrderSearchForm();
        searchForm.setAssigneeFilter(
                AdminOrderAssigneeFilter.UNASSIGNED);

        Page<Order> expected = new PageImpl<>(List.of());

        when(orderRepository.search(
                null,
                null,
                LocalDateTime.of(1970, 1, 1, 0, 0),
                LocalDateTime.of(9999, 12, 31, 0, 0),
                null,
                ALL_HANDLING_STATUSES,
                "UNASSIGNED",
                null,
                PageRequest.of(0, 10)))
                .thenReturn(expected);

        Page<Order> actual = queries().searchOrders(
                searchForm,
                20L,
                0,
                10);

        assertSame(expected, actual);

        verify(orderRepository).search(
                null,
                null,
                LocalDateTime.of(1970, 1, 1, 0, 0),
                LocalDateTime.of(9999, 12, 31, 0, 0),
                null,
                ALL_HANDLING_STATUSES,
                "UNASSIGNED",
                null,
                PageRequest.of(0, 10));
    }

    @Test
    void searchOrdersFiltersByLoginAdminAssignee() {

        AdminOrderSearchForm searchForm = new AdminOrderSearchForm();
        searchForm.setAssigneeFilter(
                AdminOrderAssigneeFilter.ME);

        Page<Order> expected = new PageImpl<>(List.of());

        when(orderRepository.search(
                null,
                null,
                LocalDateTime.of(1970, 1, 1, 0, 0),
                LocalDateTime.of(9999, 12, 31, 0, 0),
                null,
                ALL_HANDLING_STATUSES,
                "ME",
                20L,
                PageRequest.of(0, 10)))
                .thenReturn(expected);

        Page<Order> actual = queries().searchOrders(
                searchForm,
                20L,
                0,
                10);

        assertSame(expected, actual);

        verify(orderRepository).search(
                null,
                null,
                LocalDateTime.of(1970, 1, 1, 0, 0),
                LocalDateTime.of(9999, 12, 31, 0, 0),
                null,
                ALL_HANDLING_STATUSES,
                "ME",
                20L,
                PageRequest.of(0, 10));
    }

    @Test
    void searchOrdersFiltersBySpecifiedAdminAssignee() {

        AdminOrderSearchForm searchForm = new AdminOrderSearchForm();
        searchForm.setAssigneeFilter(
                AdminOrderAssigneeFilter.SPECIFIC);
        searchForm.setAssignedAdminAccountId(30L);

        Page<Order> expected = new PageImpl<>(List.of());

        when(orderRepository.search(
                null,
                null,
                LocalDateTime.of(1970, 1, 1, 0, 0),
                LocalDateTime.of(9999, 12, 31, 0, 0),
                null,
                ALL_HANDLING_STATUSES,
                "SPECIFIC",
                30L,
                PageRequest.of(0, 10)))
                .thenReturn(expected);

        Page<Order> actual = queries().searchOrders(
                searchForm,
                20L,
                0,
                10);

        assertSame(expected, actual);

        verify(orderRepository).search(
                null,
                null,
                LocalDateTime.of(1970, 1, 1, 0, 0),
                LocalDateTime.of(9999, 12, 31, 0, 0),
                null,
                ALL_HANDLING_STATUSES,
                "SPECIFIC",
                30L,
                PageRequest.of(0, 10));
    }

    @Test
    void searchAllOrdersUsesUnpagedSearch() {

        AdminOrderSearchForm searchForm = new AdminOrderSearchForm();
        searchForm.setOrderId(100L);
        searchForm.setUserId(10L);
        searchForm.setFrom(LocalDate.of(2026, 8, 1));
        searchForm.setTo(LocalDate.of(2026, 8, 31));
        searchForm.setStatus(OrderStatus.PAID);

        Order firstOrder = createOrder(10L, 1000);
        Order secondOrder = createOrder(10L, 2000);

        Page<Order> expectedPage = new PageImpl<>(
                List.of(firstOrder, secondOrder));

        when(orderRepository.search(
                100L,
                10L,
                LocalDateTime.of(2026, 8, 1, 0, 0),
                LocalDateTime.of(2026, 9, 1, 0, 0),
                OrderStatus.PAID,
                ALL_HANDLING_STATUSES,
                "ALL",
                null,
                Pageable.unpaged()))
                .thenReturn(expectedPage);

        List<Order> result = queries().searchAllOrders(
                searchForm,
                1L);

        assertEquals(
                List.of(firstOrder, secondOrder),
                result);

        verify(orderRepository).search(
                100L,
                10L,
                LocalDateTime.of(2026, 8, 1, 0, 0),
                LocalDateTime.of(2026, 9, 1, 0, 0),
                OrderStatus.PAID,
                ALL_HANDLING_STATUSES,
                "ALL",
                null,
                Pageable.unpaged());
    }

    @Test
    void searchAllOrdersFiltersBySpecifiedAdminAssignee() {

        AdminOrderSearchForm searchForm = new AdminOrderSearchForm();

        searchForm.setAssigneeFilter(
                AdminOrderAssigneeFilter.SPECIFIC);

        searchForm.setAssignedAdminAccountId(30L);

        Page<Order> expectedPage = new PageImpl<>(List.of());

        when(orderRepository.search(
                null,
                null,
                LocalDateTime.of(1970, 1, 1, 0, 0),
                LocalDateTime.of(9999, 12, 31, 0, 0),
                null,
                ALL_HANDLING_STATUSES,
                "SPECIFIC",
                30L,
                Pageable.unpaged()))
                .thenReturn(expectedPage);

        List<Order> actual = queries().searchAllOrders(
                searchForm,
                20L);

        assertEquals(
                List.of(),
                actual);

        verify(orderRepository).search(
                null,
                null,
                LocalDateTime.of(1970, 1, 1, 0, 0),
                LocalDateTime.of(9999, 12, 31, 0, 0),
                null,
                ALL_HANDLING_STATUSES,
                "SPECIFIC",
                30L,
                Pageable.unpaged());
    }

    @Test
    void searchActionRequiredOrderDetailsSearchesNeedsActionAndInProgress() {

        Long loginAdminAccountId = 20L;

        AdminActionRequiredOrderSearchForm searchForm = new AdminActionRequiredOrderSearchForm();

        AdminActionRequiredOrderSearchProjection projection = mock(AdminActionRequiredOrderSearchProjection.class);

        when(projection.getOrderId()).thenReturn(1L);
        when(projection.getHandlingStatusUpdatedAt())
                .thenReturn(LocalDateTime.now().minusDays(5));

        Pageable pageable = PageRequest.of(0, 10);

        Page<AdminActionRequiredOrderSearchProjection> projectionPage = new PageImpl<>(
                List.of(projection),
                pageable,
                1);

        when(orderRepository.searchActionRequiredOrders(
                eq(null),
                eq(null),
                any(LocalDateTime.class),
                any(LocalDateTime.class),
                eq(null),
                eq(List.of("NEEDS_ACTION", "IN_PROGRESS")),
                eq(null),
                eq("ALL"),
                eq(null),
                eq("OLDEST"),
                eq(pageable)))
                .thenReturn(projectionPage);

        Order order = createOrder(10L, 1000);

        org.springframework.test.util.ReflectionTestUtils
                .setField(order, "id", 1L);

        when(orderRepository.findAllWithAssignedAdminByIdIn(
                List.of(1L)))
                .thenReturn(List.of(order));

        Page<AdminActionRequiredOrderDto> result = queries().searchActionRequiredOrderDetails(
                searchForm,
                loginAdminAccountId,
                0,
                10);

        assertEquals(1, result.getTotalElements());
        assertSame(order, result.getContent().get(0).order());
        assertEquals(
                projection.getHandlingStatusUpdatedAt(),
                result.getContent().get(0).handlingStatusUpdatedAt());

        verify(orderRepository).searchActionRequiredOrders(
                eq(null),
                eq(null),
                any(LocalDateTime.class),
                any(LocalDateTime.class),
                eq(null),
                eq(List.of("NEEDS_ACTION", "IN_PROGRESS")),
                eq(null),
                eq("ALL"),
                eq(null),
                eq("OLDEST"),
                eq(pageable));

        verify(orderRepository)
                .findAllWithAssignedAdminByIdIn(
                        List.of(1L));
    }

    @Test
    void searchActionRequiredOrderDetailsPassesFilterAndSortConditions() {

        Long loginAdminAccountId = 20L;

        AdminActionRequiredOrderSearchForm searchForm = new AdminActionRequiredOrderSearchForm();

        searchForm.setHandlingStatus(OrderHandlingStatus.IN_PROGRESS);
        searchForm.setMinElapsedDays(7);
        searchForm.setSort(ActionRequiredOrderSort.NEWEST);

        Pageable pageable = PageRequest.of(1, 20);

        Page<AdminActionRequiredOrderSearchProjection> projectionPage = new PageImpl<>(
                List.of(),
                pageable,
                0);

        when(orderRepository.searchActionRequiredOrders(
                eq(null),
                eq(null),
                any(LocalDateTime.class),
                any(LocalDateTime.class),
                eq(null),
                eq(List.of("IN_PROGRESS")),
                any(LocalDateTime.class),
                eq("ALL"),
                eq(null),
                eq("NEWEST"),
                eq(pageable)))
                .thenReturn(projectionPage);

        Page<AdminActionRequiredOrderDto> result = queries().searchActionRequiredOrderDetails(
                searchForm,
                loginAdminAccountId,
                1,
                20);

        assertEquals(0, result.getTotalElements());

        verify(orderRepository).searchActionRequiredOrders(
                eq(null),
                eq(null),
                any(LocalDateTime.class),
                any(LocalDateTime.class),
                eq(null),
                eq(List.of("IN_PROGRESS")),
                any(LocalDateTime.class),
                eq("ALL"),
                eq(null),
                eq("NEWEST"),
                eq(pageable));
    }

    @Test
    void searchActionRequiredOrderDetailsKeepsNullUpdatedAtAsNull() {

        Long loginAdminAccountId = 20L;

        AdminActionRequiredOrderSearchForm searchForm = new AdminActionRequiredOrderSearchForm();

        AdminActionRequiredOrderSearchProjection projection = mock(AdminActionRequiredOrderSearchProjection.class);

        when(projection.getOrderId()).thenReturn(1L);
        when(projection.getHandlingStatusUpdatedAt()).thenReturn(null);

        Pageable pageable = PageRequest.of(0, 10);

        Page<AdminActionRequiredOrderSearchProjection> projectionPage = new PageImpl<>(
                List.of(projection),
                pageable,
                1);

        when(orderRepository.searchActionRequiredOrders(
                eq(null),
                eq(null),
                any(LocalDateTime.class),
                any(LocalDateTime.class),
                eq(null),
                eq(List.of("NEEDS_ACTION", "IN_PROGRESS")),
                eq(null),
                eq("ALL"),
                eq(null),
                eq("OLDEST"),
                eq(pageable)))
                .thenReturn(projectionPage);

        Order order = createOrder(10L, 1000);

        org.springframework.test.util.ReflectionTestUtils
                .setField(order, "id", 1L);

        when(orderRepository.findAllWithAssignedAdminByIdIn(List.of(1L)))
                .thenReturn(List.of(order));

        Page<AdminActionRequiredOrderDto> result = queries().searchActionRequiredOrderDetails(
                searchForm,
                loginAdminAccountId,
                0,
                10);

        AdminActionRequiredOrderDto dto = result.getContent().get(0);

        assertSame(order, dto.order());
        assertEquals(null, dto.handlingStatusUpdatedAt());
        assertEquals(null, dto.elapsedDays());
    }

    @Test
    void getActionRequiredAgingSummaryReturnsRepositoryCounts() {

        ActionRequiredAgingSummaryProjection projection = mock(ActionRequiredAgingSummaryProjection.class);

        when(projection.getThreeDaysOrMoreCount())
                .thenReturn(5L);

        when(projection.getSevenDaysOrMoreCount())
                .thenReturn(2L);

        when(orderRepository.findActionRequiredAgingSummary(
                any(LocalDateTime.class),
                any(LocalDateTime.class),
                eq("ALL"),
                isNull()))
                .thenReturn(projection);

        ActionRequiredAgingSummary result = queries().getActionRequiredAgingSummary();

        assertEquals(5L, result.threeDaysOrMoreCount());
        assertEquals(2L, result.sevenDaysOrMoreCount());

        verify(orderRepository)
                .findActionRequiredAgingSummary(
                        any(LocalDateTime.class),
                        any(LocalDateTime.class),
                        eq("ALL"),
                        isNull());
    }

    @Test
    void getMyAssignedActionRequiredAgingSummaryReturnsRepositoryCounts() {

        Long loginAdminAccountId = 20L;

        ActionRequiredAgingSummaryProjection projection = mock(ActionRequiredAgingSummaryProjection.class);

        when(projection.getThreeDaysOrMoreCount())
                .thenReturn(5L);

        when(projection.getSevenDaysOrMoreCount())
                .thenReturn(2L);

        when(orderRepository.findActionRequiredAgingSummary(
                any(LocalDateTime.class),
                any(LocalDateTime.class),
                eq("ME"),
                eq(loginAdminAccountId)))
                .thenReturn(projection);

        ActionRequiredAgingSummary result = queries().getMyAssignedActionRequiredAgingSummary(
                loginAdminAccountId);

        assertEquals(
                5L,
                result.threeDaysOrMoreCount());

        assertEquals(
                2L,
                result.sevenDaysOrMoreCount());

        verify(orderRepository).findActionRequiredAgingSummary(
                any(LocalDateTime.class),
                any(LocalDateTime.class),
                eq("ME"),
                eq(loginAdminAccountId));
    }

    @Test
    void searchActionRequiredOrderDetailsUsesLoginAdminIdForMeFilter() {

        AdminActionRequiredOrderSearchForm searchForm = new AdminActionRequiredOrderSearchForm();

        searchForm.setAssigneeFilter(
                AdminOrderAssigneeFilter.ME);

        Long loginAdminAccountId = 20L;

        Pageable pageable = PageRequest.of(0, 10);

        Page<AdminActionRequiredOrderSearchProjection> projectionPage = new PageImpl<>(
                List.of(),
                pageable,
                0);

        when(orderRepository.searchActionRequiredOrders(
                eq(null),
                eq(null),
                any(LocalDateTime.class),
                any(LocalDateTime.class),
                eq(null),
                eq(List.of("NEEDS_ACTION", "IN_PROGRESS")),
                eq(null),
                eq("ME"),
                eq(loginAdminAccountId),
                eq("OLDEST"),
                eq(pageable)))
                .thenReturn(projectionPage);

        Page<AdminActionRequiredOrderDto> result = queries().searchActionRequiredOrderDetails(
                searchForm,
                loginAdminAccountId,
                0,
                10);

        assertEquals(0, result.getTotalElements());

        verify(orderRepository)
                .searchActionRequiredOrders(
                        eq(null),
                        eq(null),
                        any(LocalDateTime.class),
                        any(LocalDateTime.class),
                        eq(null),
                        eq(List.of(
                                "NEEDS_ACTION",
                                "IN_PROGRESS")),
                        eq(null),
                        eq("ME"),
                        eq(loginAdminAccountId),
                        eq("OLDEST"),
                        eq(pageable));
    }

    @Test
    void searchActionRequiredOrderDetailsUsesSelectedAdminIdForSpecificFilter() {

        AdminActionRequiredOrderSearchForm searchForm = new AdminActionRequiredOrderSearchForm();

        searchForm.setAssigneeFilter(
                AdminOrderAssigneeFilter.SPECIFIC);

        Long selectedAdminAccountId = 30L;

        searchForm.setAssignedAdminAccountId(
                selectedAdminAccountId);

        Long loginAdminAccountId = 20L;

        Pageable pageable = PageRequest.of(0, 10);

        Page<AdminActionRequiredOrderSearchProjection> projectionPage = new PageImpl<>(
                List.of(),
                pageable,
                0);

        when(orderRepository.searchActionRequiredOrders(
                eq(null),
                eq(null),
                any(LocalDateTime.class),
                any(LocalDateTime.class),
                eq(null),
                eq(List.of("NEEDS_ACTION", "IN_PROGRESS")),
                eq(null),
                eq("SPECIFIC"),
                eq(selectedAdminAccountId),
                eq("OLDEST"),
                eq(pageable)))
                .thenReturn(projectionPage);

        Page<AdminActionRequiredOrderDto> result = queries().searchActionRequiredOrderDetails(
                searchForm,
                loginAdminAccountId,
                0,
                10);

        assertEquals(0, result.getTotalElements());

        verify(orderRepository)
                .searchActionRequiredOrders(
                        eq(null),
                        eq(null),
                        any(LocalDateTime.class),
                        any(LocalDateTime.class),
                        eq(null),
                        eq(List.of(
                                "NEEDS_ACTION",
                                "IN_PROGRESS")),
                        eq(null),
                        eq("SPECIFIC"),
                        eq(selectedAdminAccountId),
                        eq("OLDEST"),
                        eq(pageable));
    }

    @Test
    void searchMyAssignedOrderDetailsForcesLoggedInAdmin() {

        Long loginAdminAccountId = 20L;

        AdminActionRequiredOrderSearchForm searchForm = new AdminActionRequiredOrderSearchForm();

        searchForm.setAssigneeFilter(
                AdminOrderAssigneeFilter.SPECIFIC);

        searchForm.setAssignedAdminAccountId(999L);

        Pageable pageable = PageRequest.of(0, 10);

        Page<AdminActionRequiredOrderSearchProjection> projectionPage = new PageImpl<>(
                List.of(),
                pageable,
                0);

        when(orderRepository.searchActionRequiredOrders(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                eq(AdminOrderAssigneeFilter.ME.name()),
                eq(loginAdminAccountId),
                eq(ActionRequiredOrderSort.OLDEST.name()),
                eq(pageable)))
                .thenReturn(projectionPage);

        Page<AdminActionRequiredOrderDto> result = queries().searchMyAssignedOrderDetails(
                searchForm,
                loginAdminAccountId,
                0,
                10);

        assertEquals(0, result.getTotalElements());

        verify(orderRepository).searchActionRequiredOrders(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                eq(AdminOrderAssigneeFilter.ME.name()),
                eq(loginAdminAccountId),
                eq(ActionRequiredOrderSort.OLDEST.name()),
                eq(pageable));
    }

    @Test
    void searchUnassignedOrderDetailsForcesUnassignedFilter() {

        AdminActionRequiredOrderSearchForm searchForm = new AdminActionRequiredOrderSearchForm();

        searchForm.setAssigneeFilter(
                AdminOrderAssigneeFilter.SPECIFIC);

        searchForm.setAssignedAdminAccountId(999L);

        Pageable pageable = PageRequest.of(0, 10);

        Page<AdminActionRequiredOrderSearchProjection> projectionPage = new PageImpl<>(
                List.of(),
                pageable,
                0);

        when(orderRepository.searchActionRequiredOrders(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                eq(AdminOrderAssigneeFilter.UNASSIGNED.name()),
                isNull(),
                eq(ActionRequiredOrderSort.OLDEST.name()),
                eq(pageable)))
                .thenReturn(projectionPage);

        Page<AdminActionRequiredOrderDto> result = queries().searchUnassignedOrderDetails(
                searchForm,
                0,
                10);

        assertEquals(
                0,
                result.getTotalElements());

        verify(orderRepository).searchActionRequiredOrders(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                eq(AdminOrderAssigneeFilter.UNASSIGNED.name()),
                isNull(),
                eq(ActionRequiredOrderSort.OLDEST.name()),
                eq(pageable));
    }

    @Test
    void countMyAssignedActionRequiredOrdersCountsNeedsActionAndInProgress() {

        Long loginAdminAccountId = 20L;

        when(orderRepository
                .countByAssignedAdminAccount_IdAndHandlingStatusIn(
                        loginAdminAccountId,
                        List.of(
                                OrderHandlingStatus.NEEDS_ACTION,
                                OrderHandlingStatus.IN_PROGRESS)))
                .thenReturn(3L);

        long result = queries().countMyAssignedActionRequiredOrders(
                loginAdminAccountId);

        assertEquals(3L, result);

        verify(orderRepository)
                .countByAssignedAdminAccount_IdAndHandlingStatusIn(
                        loginAdminAccountId,
                        List.of(
                                OrderHandlingStatus.NEEDS_ACTION,
                                OrderHandlingStatus.IN_PROGRESS));
    }

    @Test
    void countUnassignedActionRequiredOrdersCountsNeedsActionAndInProgress() {

        when(orderRepository
                .countByAssignedAdminAccountIsNullAndHandlingStatusIn(
                        List.of(
                                OrderHandlingStatus.NEEDS_ACTION,
                                OrderHandlingStatus.IN_PROGRESS)))
                .thenReturn(4L);

        long result = queries().countUnassignedActionRequiredOrders();

        assertEquals(
                4L,
                result);

        verify(orderRepository)
                .countByAssignedAdminAccountIsNullAndHandlingStatusIn(
                        List.of(
                                OrderHandlingStatus.NEEDS_ACTION,
                                OrderHandlingStatus.IN_PROGRESS));
    }

    @Test
    void getUnassignedActionRequiredAgingSummaryReturnsRepositoryCounts() {

        ActionRequiredAgingSummaryProjection projection = mock(ActionRequiredAgingSummaryProjection.class);

        when(projection.getThreeDaysOrMoreCount())
                .thenReturn(5L);

        when(projection.getSevenDaysOrMoreCount())
                .thenReturn(2L);

        when(orderRepository.findActionRequiredAgingSummary(
                any(LocalDateTime.class),
                any(LocalDateTime.class),
                eq("UNASSIGNED"),
                isNull()))
                .thenReturn(projection);

        ActionRequiredAgingSummary result = queries().getUnassignedActionRequiredAgingSummary();

        assertEquals(
                5L,
                result.threeDaysOrMoreCount());

        assertEquals(
                2L,
                result.sevenDaysOrMoreCount());

        verify(orderRepository).findActionRequiredAgingSummary(
                any(LocalDateTime.class),
                any(LocalDateTime.class),
                eq("UNASSIGNED"),
                isNull());
    }

    @Test
    void getActionRequiredOrderCountsByAssigneeMapsRepositoryProjectionsWithAgingCounts() {

        AdminAssigneeActionRequiredCountProjection first = mock(
                AdminAssigneeActionRequiredCountProjection.class);

        when(first.getAdminAccountId())
                .thenReturn(10L);

        when(first.getUsername())
                .thenReturn("admin01");

        when(first.getEnabled())
                .thenReturn(true);

        when(first.getOrderCount())
                .thenReturn(5L);

        when(first.getThreeDaysOrMoreCount())
                .thenReturn(3L);

        when(first.getSevenDaysOrMoreCount())
                .thenReturn(1L);

        AdminAssigneeActionRequiredCountProjection second = mock(
                AdminAssigneeActionRequiredCountProjection.class);

        when(second.getAdminAccountId())
                .thenReturn(20L);

        when(second.getUsername())
                .thenReturn("admin02");

        when(second.getEnabled())
                .thenReturn(false);

        when(second.getOrderCount())
                .thenReturn(2L);

        when(second.getThreeDaysOrMoreCount())
                .thenReturn(1L);

        when(second.getSevenDaysOrMoreCount())
                .thenReturn(0L);

        when(orderRepository.findActionRequiredOrderCountsByAssignee(
                any(LocalDateTime.class),
                any(LocalDateTime.class)))
                .thenReturn(List.of(first, second));

        List<AdminAssigneeActionRequiredSummary> result = queries()
                .getActionRequiredOrderCountsByAssignee();

        assertEquals(2, result.size());

        assertEquals(
                new AdminAssigneeActionRequiredSummary(
                        10L,
                        "admin01",
                        true,
                        5L,
                        3L,
                        1L),
                result.get(0));

        assertEquals(
                new AdminAssigneeActionRequiredSummary(
                        20L,
                        "admin02",
                        false,
                        2L,
                        1L,
                        0L),
                result.get(1));

        verify(orderRepository)
                .findActionRequiredOrderCountsByAssignee(
                        any(LocalDateTime.class),
                        any(LocalDateTime.class));
    }

    /** Feature160: "today" comes from the injected clock (Asia/Tokyo), whatever the JVM time zone is. */
    @Test
    void agingCutoffsUseTheTokyoDateOfTheInjectedClock() {
        // 2026-12-08 23:30 UTC is already 2026-12-09 08:30 in Tokyo.
        var clock = java.time.Clock.fixed(java.time.Instant.parse("2026-12-08T23:30:00Z"),
                com.example.ecsite.config.TokyoTime.ZONE);
        when(orderRepository.findActionRequiredOrderCountsByAssignee(any(), any())).thenReturn(List.of());

        new AdminOrderQueryService(orderRepository, clock).getActionRequiredOrderCountsByAssignee();

        verify(orderRepository).findActionRequiredOrderCountsByAssignee(
                LocalDate.of(2026, 12, 9).minusDays(3).plusDays(1).atStartOfDay(),
                LocalDate.of(2026, 12, 9).minusDays(7).plusDays(1).atStartOfDay());
    }
}
