package com.example.ecsite.repository;

import com.example.ecsite.support.TestOrders;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;

import com.example.ecsite.entity.AdminAccount;
import com.example.ecsite.entity.Category;
import com.example.ecsite.entity.Order;
import com.example.ecsite.entity.OrderCharge;
import com.example.ecsite.entity.OrderChargeType;
import com.example.ecsite.entity.OrderHandlingStatus;
import com.example.ecsite.entity.OrderHandlingStatusHistory;
import com.example.ecsite.entity.OrderItem;
import com.example.ecsite.entity.OrderStatus;
import com.example.ecsite.entity.Product;
import com.example.ecsite.entity.TaxCategory;
import com.example.ecsite.entity.User;
import com.example.ecsite.repository.projection.ActionRequiredAgingSummaryProjection;
import com.example.ecsite.repository.projection.AdminActionRequiredOrderSearchProjection;
import com.example.ecsite.repository.projection.AdminAssigneeActionRequiredCountProjection;
import com.example.ecsite.repository.projection.AdminCustomerPurchaseSummaryProjection;
import com.example.ecsite.repository.projection.CategorySalesRankingProjection;
import com.example.ecsite.repository.projection.CustomerSalesRankingProjection;
import com.example.ecsite.repository.projection.DailySalesProjection;
import com.example.ecsite.repository.projection.ProductSalesRankingProjection;

import jakarta.persistence.EntityManager;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class OrderRepositoryTest {

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AdminAccountRepository adminAccountRepository;

    @Autowired
    private TaxCategoryRepository taxCategoryRepository;

    private static final LocalDateTime SEARCH_FROM = LocalDateTime.of(1970, 1, 1, 0, 0);

    private static final LocalDateTime SEARCH_TO = LocalDateTime.of(9999, 12, 31, 0, 0);

    private static final List<OrderHandlingStatus> ALL_HANDLING_STATUSES = List.of(OrderHandlingStatus.values());

    @Test
    void searchFiltersByUserId() {

        User firstUser = createUser("order-search-user-1");
        User secondUser = createUser("order-search-user-2");

        createOrder(
                firstUser.getId(),
                LocalDateTime.of(2026, 8, 10, 10, 0));

        Order target = createOrder(
                secondUser.getId(),
                LocalDateTime.of(2026, 8, 11, 10, 0));

        Page<Order> result = orderRepository.search(
                null,
                secondUser.getId(),
                SEARCH_FROM,
                SEARCH_TO,
                null,
                ALL_HANDLING_STATUSES,
                "ALL",
                null,
                PageRequest.of(0, 20));

        assertEquals(1, result.getTotalElements());
        assertEquals(target.getId(), result.getContent().get(0).getId());
    }

    @Test
    void searchFiltersByOrderId() {

        User user = createUser("order-search-user-3");

        Order target = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 11, 10, 0));

        Page<Order> result = orderRepository.search(
                target.getId(),
                null,
                SEARCH_FROM,
                SEARCH_TO,
                null,
                ALL_HANDLING_STATUSES,
                "ALL",
                null,
                PageRequest.of(0, 20));

        assertEquals(1, result.getTotalElements());
        assertEquals(target.getId(), result.getContent().get(0).getId());
    }

    @Test
    void searchFiltersByOrderedAtRange() {

        User user = createUser("order-search-range-user");

        createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 9, 23, 59));

        Order firstInRange = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 10, 0, 0));

        Order lastInRange = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 20, 23, 59));

        createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 21, 0, 0));

        Page<Order> result = orderRepository.search(
                null,
                user.getId(),
                LocalDateTime.of(2026, 8, 10, 0, 0),
                LocalDateTime.of(2026, 8, 21, 0, 0),
                null,
                ALL_HANDLING_STATUSES,
                "ALL",
                null,
                PageRequest.of(0, 20));

        assertEquals(2, result.getTotalElements());
        assertEquals(lastInRange.getId(), result.getContent().get(0).getId());
        assertEquals(firstInRange.getId(), result.getContent().get(1).getId());
    }

    @Test
    void searchFiltersByStatus() {

        User user = createUser("order-search-user-5");

        Order paidOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 11, 10, 0));

        com.example.ecsite.support.TestOrders.markPaid(paidOrder);
        entityManager.flush();

        Page<Order> result = orderRepository.search(
                null,
                user.getId(),
                SEARCH_FROM,
                SEARCH_TO,
                OrderStatus.PAID,
                ALL_HANDLING_STATUSES,
                "ALL",
                null,
                PageRequest.of(0, 20));

        assertEquals(1, result.getTotalElements());
        assertEquals(paidOrder.getId(), result.getContent().get(0).getId());
    }

    @Test
    void searchCombinesConditionsWithAnd() {

        User targetUser = createUser("order-search-target");
        User otherUser = createUser("order-search-other");

        Order target = createOrder(
                targetUser.getId(),
                LocalDateTime.of(2026, 8, 15, 11, 0));

        Order paidOtherUser = createOrder(
                otherUser.getId(),
                LocalDateTime.of(2026, 8, 15, 12, 0));

        com.example.ecsite.support.TestOrders.markPaid(target);
        com.example.ecsite.support.TestOrders.markPaid(paidOtherUser);
        entityManager.flush();

        Page<Order> result = orderRepository.search(
                null,
                targetUser.getId(),
                LocalDateTime.of(2026, 8, 15, 0, 0),
                LocalDateTime.of(2026, 8, 16, 0, 0),
                OrderStatus.PAID,
                ALL_HANDLING_STATUSES,
                "ALL",
                null,
                PageRequest.of(0, 20));

        assertEquals(1, result.getTotalElements());
        assertEquals(target.getId(), result.getContent().get(0).getId());
    }

    @Test
    void searchFiltersByUnassignedAssignee() {

        User user = createUser("order-search-unassigned-user");

        Order unassignedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        8,
                        10,
                        10,
                        0));

        AdminAccount admin = createAdminAccount(
                "order-search-assigned-admin",
                true);

        Order assignedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        8,
                        11,
                        10,
                        0));

        assignedOrder.changeAssignedAdminAccount(admin);

        entityManager.flush();
        entityManager.clear();

        Page<Order> result = orderRepository.search(
                null,
                user.getId(),
                SEARCH_FROM,
                SEARCH_TO,
                null,
                ALL_HANDLING_STATUSES,
                "UNASSIGNED",
                null,
                PageRequest.of(0, 20));

        assertEquals(
                1,
                result.getTotalElements());

        assertEquals(
                unassignedOrder.getId(),
                result.getContent().get(0).getId());
    }

    @Test
    void searchFiltersBySpecifiedAdminAssignee() {

        User user = createUser("order-search-specific-admin-user");

        AdminAccount firstAdmin = createAdminAccount(
                "order-search-admin-1",
                true);

        AdminAccount secondAdmin = createAdminAccount(
                "order-search-admin-2",
                true);

        Order firstOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        8,
                        10,
                        10,
                        0));

        firstOrder.changeAssignedAdminAccount(
                firstAdmin);

        Order secondOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        8,
                        11,
                        10,
                        0));

        secondOrder.changeAssignedAdminAccount(
                secondAdmin);

        entityManager.flush();
        entityManager.clear();

        Page<Order> result = orderRepository.search(
                null,
                user.getId(),
                SEARCH_FROM,
                SEARCH_TO,
                null,
                ALL_HANDLING_STATUSES,
                "SPECIFIC",
                secondAdmin.getId(),
                PageRequest.of(0, 20));

        assertEquals(
                1,
                result.getTotalElements());

        assertEquals(
                secondOrder.getId(),
                result.getContent().get(0).getId());
    }

    @Test
    void searchFetchesAssignedAdminAccount() {

        User user = createUser("order-search-assignee-fetch-user");

        AdminAccount admin = createAdminAccount(
                "order-search-fetch-admin",
                true);

        Order order = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        8,
                        10,
                        10,
                        0));

        order.changeAssignedAdminAccount(admin);

        entityManager.flush();
        entityManager.clear();

        Page<Order> result = orderRepository.search(
                order.getId(),
                null,
                SEARCH_FROM,
                SEARCH_TO,
                null,
                ALL_HANDLING_STATUSES,
                "ALL",
                null,
                PageRequest.of(0, 20));

        Order actual = result.getContent().get(0);

        /*
         * Repositoryのトランザクション管理から切り離した後でも
         * 担当管理者を参照できることを確認する。
         */
        entityManager.clear();

        assertEquals(
                admin.getId(),
                actual.getAssignedAdminAccount().getId());

        assertEquals(
                "order-search-fetch-admin",
                actual.getAssignedAdminAccount().getUsername());
    }

    @Test
    void countSalesOrdersCountsOnlyPaidAndShippedWithinRange() {

        User user = createUser("sales-dashboard-user");

        createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 9, 23, 59));

        createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 10, 10, 0));

        Order paidOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 11, 10, 0));

        Order shippedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 12, 10, 0));

        Order cancelledOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 13, 10, 0));

        createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 14, 0, 0));

        com.example.ecsite.support.TestOrders.markPaid(paidOrder);

        com.example.ecsite.support.TestOrders.markPaid(shippedOrder);
        com.example.ecsite.support.TestOrders.markShipped(shippedOrder);

        cancelledOrder.cancel(cancelledOrder.getOrderedAt().plusMinutes(1));

        entityManager.flush();

        long result = orderRepository.countSalesOrders(
                LocalDateTime.of(2026, 8, 10, 0, 0),
                LocalDateTime.of(2026, 8, 14, 0, 0));

        assertEquals(2, result);
    }

    @Test
    void sumSalesAmountSumsOnlyPaidAndShippedWithinRange() {

        User user = createUser("sales-amount-user");

        createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 10, 10, 0),
                1000);

        Order paidOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 11, 10, 0),
                2000);

        Order shippedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 12, 10, 0),
                3000);

        Order cancelledOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 13, 10, 0),
                4000);

        com.example.ecsite.support.TestOrders.markPaid(paidOrder);

        com.example.ecsite.support.TestOrders.markPaid(shippedOrder);
        com.example.ecsite.support.TestOrders.markShipped(shippedOrder);

        cancelledOrder.cancel(cancelledOrder.getOrderedAt().plusMinutes(1));

        entityManager.flush();

        long result = orderRepository.sumSalesAmount(
                LocalDateTime.of(2026, 8, 10, 0, 0),
                LocalDateTime.of(2026, 8, 14, 0, 0));

        assertEquals(5000, result);
    }

    @Test
    void countByStatusWithinRangeCountsOnlyMatchingStatusAndPeriod() {

        User user = createUser("sales-status-count-user");

        createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 9, 23, 59));

        createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 10, 10, 0));

        Order firstPaidOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 11, 10, 0));

        Order secondPaidOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 12, 10, 0));

        Order shippedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 13, 10, 0));

        Order outsideRangeOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 14, 0, 0));

        com.example.ecsite.support.TestOrders.markPaid(firstPaidOrder);
        com.example.ecsite.support.TestOrders.markPaid(secondPaidOrder);

        com.example.ecsite.support.TestOrders.markPaid(shippedOrder);
        com.example.ecsite.support.TestOrders.markShipped(shippedOrder);

        com.example.ecsite.support.TestOrders.markPaid(outsideRangeOrder);

        entityManager.flush();

        long result = orderRepository.countByStatusAndOrderedAtRange(
                OrderStatus.PAID,
                LocalDateTime.of(2026, 8, 10, 0, 0),
                LocalDateTime.of(2026, 8, 14, 0, 0));

        assertEquals(2, result);
    }

    @Test
    void findDailySalesAggregatesOrdersByDate() {

        User user = createUser("daily-sales-user");

        Order paidOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 10, 10, 0),
                2000);

        createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 10, 15, 0),
                1000);

        Order shippedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 11, 9, 0),
                3000);

        Order cancelledOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 11, 18, 0),
                4000);

        com.example.ecsite.support.TestOrders.markPaid(paidOrder);

        com.example.ecsite.support.TestOrders.markPaid(shippedOrder);
        com.example.ecsite.support.TestOrders.markShipped(shippedOrder);

        cancelledOrder.cancel(cancelledOrder.getOrderedAt().plusMinutes(1));

        entityManager.flush();

        List<DailySalesProjection> result = orderRepository.findDailySales(
                LocalDateTime.of(2026, 8, 10, 0, 0),
                LocalDateTime.of(2026, 8, 12, 0, 0));

        assertEquals(2, result.size());

        DailySalesProjection firstDay = result.get(0);

        assertEquals(LocalDate.of(2026, 8, 10), firstDay.getDate());
        assertEquals(2, firstDay.getOrderCount());
        assertEquals(1, firstDay.getSalesOrderCount());
        assertEquals(2000, firstDay.getSalesAmount());

        DailySalesProjection secondDay = result.get(1);

        assertEquals(LocalDate.of(2026, 8, 11), secondDay.getDate());
        assertEquals(2, secondDay.getOrderCount());
        assertEquals(1, secondDay.getSalesOrderCount());
        assertEquals(3000, secondDay.getSalesAmount());
    }

    @Test
    void findProductSalesRankingAggregatesOnlyPaidAndShippedOrders() {

        User user = createUser("product-sales-ranking-user");

        Product product = createProduct(
                "現在の商品名",
                9999);

        Order firstPaidOrder = createOrderWithItem(
                user.getId(),
                LocalDateTime.of(2026, 8, 10, 10, 0),
                product,
                "注文時の商品名",
                1000,
                2);

        Order secondPaidOrder = createOrderWithItem(
                user.getId(),
                LocalDateTime.of(2026, 8, 11, 10, 0),
                product,
                "注文時の商品名",
                1000,
                3);

        Order shippedOrder = createOrderWithItem(
                user.getId(),
                LocalDateTime.of(2026, 8, 12, 10, 0),
                product,
                "注文時の商品名",
                1200,
                1);

        Order cancelledOrder = createOrderWithItem(
                user.getId(),
                LocalDateTime.of(2026, 8, 14, 10, 0),
                product,
                "注文時の商品名",
                1000,
                20);

        com.example.ecsite.support.TestOrders.markPaid(firstPaidOrder);
        com.example.ecsite.support.TestOrders.markPaid(secondPaidOrder);

        com.example.ecsite.support.TestOrders.markPaid(shippedOrder);
        com.example.ecsite.support.TestOrders.markShipped(shippedOrder);

        cancelledOrder.cancel(cancelledOrder.getOrderedAt().plusMinutes(1));

        entityManager.flush();

        List<ProductSalesRankingProjection> result = orderRepository.findProductSalesRanking(
                LocalDateTime.of(2026, 8, 10, 0, 0),
                LocalDateTime.of(2026, 8, 15, 0, 0),
                PageRequest.of(0, 10));

        assertEquals(1, result.size());

        ProductSalesRankingProjection ranking = result.get(0);

        assertEquals(product.getId(), ranking.getProductId());
        assertEquals("注文時の商品名", ranking.getProductName());
        assertEquals(6, ranking.getQuantity());
        assertEquals(3, ranking.getOrderCount());
        assertEquals(6200, ranking.getSalesAmount());
    }

    private Order createOrder(
            Long userId,
            LocalDateTime orderedAt) {

        return createOrder(userId, orderedAt, 1000);
    }

    @Test
    void findCustomerSalesRankingAggregatesOnlyPaidAndShippedOrders() {

        User firstUser = createUser(
                "customer-sales-ranking-user-1");

        User secondUser = createUser(
                "customer-sales-ranking-user-2");

        Product product = createProduct(
                "顧客ランキング商品",
                1000);

        Order firstPaidOrder = createOrderWithItem(
                firstUser.getId(),
                LocalDateTime.of(2026, 8, 10, 10, 0),
                product,
                "顧客ランキング商品",
                1000,
                2);

        Order shippedOrder = createOrderWithItem(
                firstUser.getId(),
                LocalDateTime.of(2026, 8, 11, 10, 0),
                product,
                "顧客ランキング商品",
                1000,
                3);

        Order secondUserPaidOrder = createOrderWithItem(
                secondUser.getId(),
                LocalDateTime.of(2026, 8, 12, 10, 0),
                product,
                "顧客ランキング商品",
                1000,
                3);

        createOrderWithItem(
                firstUser.getId(),
                LocalDateTime.of(2026, 8, 13, 10, 0),
                product,
                "顧客ランキング商品",
                1000,
                10);

        Order cancelledOrder = createOrderWithItem(
                firstUser.getId(),
                LocalDateTime.of(2026, 8, 14, 10, 0),
                product,
                "顧客ランキング商品",
                1000,
                20);

        com.example.ecsite.support.TestOrders.markPaid(firstPaidOrder);

        com.example.ecsite.support.TestOrders.markPaid(shippedOrder);
        com.example.ecsite.support.TestOrders.markShipped(shippedOrder);

        com.example.ecsite.support.TestOrders.markPaid(secondUserPaidOrder);

        cancelledOrder.cancel(cancelledOrder.getOrderedAt().plusMinutes(1));

        entityManager.flush();

        List<CustomerSalesRankingProjection> result = orderRepository.findCustomerSalesRanking(
                LocalDateTime.of(
                        2026, 8, 10, 0, 0),
                LocalDateTime.of(
                        2026, 8, 15, 0, 0),
                PageRequest.of(0, 10));

        assertEquals(2, result.size());

        CustomerSalesRankingProjection first = result.get(0);

        assertEquals(
                firstUser.getId(),
                first.getUserId());

        assertEquals(
                "customer-sales-ranking-user-1",
                first.getUsername());

        assertEquals(
                2,
                first.getOrderCount());

        assertEquals(
                5,
                first.getQuantity());

        assertEquals(
                5000,
                first.getSalesAmount());

        CustomerSalesRankingProjection second = result.get(1);

        assertEquals(
                secondUser.getId(),
                second.getUserId());

        assertEquals(
                "customer-sales-ranking-user-2",
                second.getUsername());

        assertEquals(
                1,
                second.getOrderCount());

        assertEquals(
                3,
                second.getQuantity());

        assertEquals(
                3000,
                second.getSalesAmount());
    }

    @Test
    void findCategorySalesRankingUsesOrderTimeCategorySnapshot() {

        User user = createUser(
                "category-sales-ranking-user");

        Product firstProduct = createProduct(
                "カテゴリランキング商品1",
                1000);

        Category orderTimeCategory = firstProduct.getCategory();

        Product secondProduct = createProduct(
                "カテゴリランキング商品2",
                2000);

        secondProduct.setCategory(orderTimeCategory);
        entityManager.flush();

        Order firstPaidOrder = createOrderWithItem(
                user.getId(),
                LocalDateTime.of(2026, 8, 10, 10, 0),
                firstProduct,
                "カテゴリランキング商品1",
                1000,
                2);

        Order shippedOrder = createOrderWithItem(
                user.getId(),
                LocalDateTime.of(2026, 8, 11, 10, 0),
                secondProduct,
                "カテゴリランキング商品2",
                2000,
                3);

        createOrderWithItem(
                user.getId(),
                LocalDateTime.of(2026, 8, 12, 10, 0),
                firstProduct,
                "カテゴリランキング商品1",
                1000,
                10);

        Order cancelledOrder = createOrderWithItem(
                user.getId(),
                LocalDateTime.of(2026, 8, 13, 10, 0),
                firstProduct,
                "カテゴリランキング商品1",
                1000,
                20);

        com.example.ecsite.support.TestOrders.markPaid(firstPaidOrder);

        com.example.ecsite.support.TestOrders.markPaid(shippedOrder);
        com.example.ecsite.support.TestOrders.markShipped(shippedOrder);

        cancelledOrder.cancel(cancelledOrder.getOrderedAt().plusMinutes(1));

        Category changedCategory = new Category(
                "changed-category-" + System.nanoTime());

        entityManager.persist(changedCategory);

        firstProduct.setCategory(changedCategory);
        secondProduct.setCategory(changedCategory);

        entityManager.flush();

        List<CategorySalesRankingProjection> result = orderRepository.findCategorySalesRanking(
                LocalDateTime.of(2026, 8, 10, 0, 0),
                LocalDateTime.of(2026, 8, 14, 0, 0),
                PageRequest.of(0, 10));

        assertEquals(1, result.size());

        CategorySalesRankingProjection ranking = result.get(0);

        assertEquals(
                orderTimeCategory.getId(),
                ranking.getCategoryId());

        assertEquals(
                orderTimeCategory.getName(),
                ranking.getCategoryName());

        assertEquals(
                5,
                ranking.getQuantity());

        assertEquals(
                2,
                ranking.getOrderCount());

        assertEquals(
                8000,
                ranking.getSalesAmount());
    }

    @Test
    void searchFiltersByHandlingStatus() {

        User user = createUser("order-handling-status-user");

        Order needsActionOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 11, 10, 0));

        createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 12, 10, 0));

        needsActionOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        entityManager.flush();

        Page<Order> result = orderRepository.search(
                null,
                user.getId(),
                SEARCH_FROM,
                SEARCH_TO,
                null,
                List.of(OrderHandlingStatus.NEEDS_ACTION),
                "ALL",
                null,
                PageRequest.of(0, 20));

        assertEquals(1, result.getTotalElements());
        assertEquals(
                needsActionOrder.getId(),
                result.getContent().get(0).getId());
    }

    @Test
    void countByHandlingStatusCountsOnlyMatchingOrders() {

        User user = createUser("handling-status-summary-user");

        createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 1, 10, 0));

        Order needsActionOrder1 = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 2, 10, 0));

        Order needsActionOrder2 = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 3, 10, 0));

        Order inProgressOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 4, 10, 0));

        Order resolvedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 5, 10, 0));

        needsActionOrder1.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        needsActionOrder2.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        inProgressOrder.changeHandlingStatus(
                OrderHandlingStatus.IN_PROGRESS);

        resolvedOrder.changeHandlingStatus(
                OrderHandlingStatus.RESOLVED);

        entityManager.flush();

        assertEquals(
                1,
                orderRepository.countByHandlingStatus(
                        OrderHandlingStatus.NONE));

        assertEquals(
                2,
                orderRepository.countByHandlingStatus(
                        OrderHandlingStatus.NEEDS_ACTION));

        assertEquals(
                1,
                orderRepository.countByHandlingStatus(
                        OrderHandlingStatus.IN_PROGRESS));

        assertEquals(
                1,
                orderRepository.countByHandlingStatus(
                        OrderHandlingStatus.RESOLVED));
    }

    @Test
    void searchFiltersByMultipleHandlingStatuses() {

        User user = createUser("order-search-handling-status-user");

        createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 1, 10, 0));

        Order needsActionOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 2, 10, 0));

        Order inProgressOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 3, 10, 0));

        Order resolvedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 4, 10, 0));

        needsActionOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        inProgressOrder.changeHandlingStatus(
                OrderHandlingStatus.IN_PROGRESS);

        resolvedOrder.changeHandlingStatus(
                OrderHandlingStatus.RESOLVED);

        entityManager.flush();

        Page<Order> result = orderRepository.search(
                null,
                user.getId(),
                SEARCH_FROM,
                SEARCH_TO,
                null,
                List.of(
                        OrderHandlingStatus.NEEDS_ACTION,
                        OrderHandlingStatus.IN_PROGRESS),
                "ALL",
                null,
                PageRequest.of(0, 20));

        assertEquals(2, result.getTotalElements());

        assertEquals(
                inProgressOrder.getId(),
                result.getContent().get(0).getId());

        assertEquals(
                needsActionOrder.getId(),
                result.getContent().get(1).getId());
    }

    @Test
    void searchActionRequiredOrdersSortsOldestFirstAndNullLast() {

        User user = createUser("action-required-oldest-user");

        Order oldest = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 1, 10, 0));

        Order newest = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 2, 10, 0));

        Order noHistory = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 3, 10, 0));

        oldest.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);
        newest.changeHandlingStatus(OrderHandlingStatus.IN_PROGRESS);
        noHistory.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);

        createHandlingStatusHistory(
                oldest,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 8, 10, 10, 0));

        createHandlingStatusHistory(
                newest,
                OrderHandlingStatus.NEEDS_ACTION,
                OrderHandlingStatus.IN_PROGRESS,
                LocalDateTime.of(2026, 8, 20, 10, 0));

        entityManager.flush();

        Page<AdminActionRequiredOrderSearchProjection> result = orderRepository.searchActionRequiredOrders(
                null,
                user.getId(),
                SEARCH_FROM,
                SEARCH_TO,
                null,
                List.of("NEEDS_ACTION", "IN_PROGRESS"),
                null,
                "ALL",
                null,
                "OLDEST",
                PageRequest.of(0, 20));

        assertEquals(3, result.getTotalElements());

        assertEquals(
                List.of(
                        oldest.getId(),
                        newest.getId(),
                        noHistory.getId()),
                result.getContent()
                        .stream()
                        .map(AdminActionRequiredOrderSearchProjection::getOrderId)
                        .toList());
    }

    @Test
    void searchActionRequiredOrdersSortsNewestFirstAndNullLast() {

        User user = createUser("action-required-newest-user");

        Order oldest = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 1, 10, 0));

        Order newest = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 2, 10, 0));

        Order noHistory = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 3, 10, 0));

        oldest.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);
        newest.changeHandlingStatus(OrderHandlingStatus.IN_PROGRESS);
        noHistory.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);

        createHandlingStatusHistory(
                oldest,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 8, 10, 10, 0));

        createHandlingStatusHistory(
                newest,
                OrderHandlingStatus.NEEDS_ACTION,
                OrderHandlingStatus.IN_PROGRESS,
                LocalDateTime.of(2026, 8, 20, 10, 0));

        entityManager.flush();

        Page<AdminActionRequiredOrderSearchProjection> result = orderRepository.searchActionRequiredOrders(
                null,
                user.getId(),
                SEARCH_FROM,
                SEARCH_TO,
                null,
                List.of("NEEDS_ACTION", "IN_PROGRESS"),
                null,
                "ALL",
                null,
                "NEWEST",
                PageRequest.of(0, 20));

        assertEquals(
                List.of(
                        newest.getId(),
                        oldest.getId(),
                        noHistory.getId()),
                result.getContent()
                        .stream()
                        .map(AdminActionRequiredOrderSearchProjection::getOrderId)
                        .toList());
    }

    @Test
    void searchActionRequiredOrdersFiltersByElapsedCutoff() {

        User user = createUser("action-required-cutoff-user");

        Order oldOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 1, 10, 0));

        Order recentOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 2, 10, 0));

        Order noHistory = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 3, 10, 0));

        oldOrder.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);
        recentOrder.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);
        noHistory.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);

        createHandlingStatusHistory(
                oldOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 8, 10, 23, 59));

        createHandlingStatusHistory(
                recentOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 8, 11, 0, 0));

        entityManager.flush();

        Page<AdminActionRequiredOrderSearchProjection> result = orderRepository.searchActionRequiredOrders(
                null,
                user.getId(),
                SEARCH_FROM,
                SEARCH_TO,
                null,
                List.of("NEEDS_ACTION", "IN_PROGRESS"),
                LocalDateTime.of(2026, 8, 11, 0, 0),
                "ALL",
                null,
                "OLDEST",
                PageRequest.of(0, 20));

        assertEquals(1, result.getTotalElements());
        assertEquals(
                oldOrder.getId(),
                result.getContent().get(0).getOrderId());
    }

    @Test
    void searchActionRequiredOrdersPagesAfterAgingSort() {

        User user = createUser("action-required-page-user");

        Order first = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 3, 10, 0));

        Order second = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 2, 10, 0));

        Order third = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 1, 10, 0));

        first.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);
        second.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);
        third.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);

        createHandlingStatusHistory(
                first,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 8, 10, 10, 0));

        createHandlingStatusHistory(
                second,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 8, 20, 10, 0));

        createHandlingStatusHistory(
                third,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 8, 30, 10, 0));

        entityManager.flush();

        Page<AdminActionRequiredOrderSearchProjection> result = orderRepository.searchActionRequiredOrders(
                null,
                user.getId(),
                SEARCH_FROM,
                SEARCH_TO,
                null,
                List.of("NEEDS_ACTION", "IN_PROGRESS"),
                null,
                "ALL",
                null,
                "OLDEST",
                PageRequest.of(1, 1));

        assertEquals(3, result.getTotalElements());
        assertEquals(3, result.getTotalPages());
        assertEquals(1, result.getContent().size());

        assertEquals(
                second.getId(),
                result.getContent().get(0).getOrderId());
    }

    @Test
    void searchActionRequiredOrdersDoesNotFilterAssigneeWhenFilterIsAll() {

        User user = createUser("action-required-assignee-all-user");

        AdminAccount admin = createAdminAccount(
                "action-required-assignee-all-admin",
                true);

        Order assignedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 1, 10, 0));

        Order unassignedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 2, 10, 0));

        assignedOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        unassignedOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        assignedOrder.changeAssignedAdminAccount(admin);

        entityManager.flush();

        Page<AdminActionRequiredOrderSearchProjection> result = orderRepository.searchActionRequiredOrders(
                null,
                user.getId(),
                SEARCH_FROM,
                SEARCH_TO,
                null,
                List.of("NEEDS_ACTION", "IN_PROGRESS"),
                null,
                "ALL",
                null,
                "OLDEST",
                PageRequest.of(0, 20));

        assertEquals(2, result.getTotalElements());
    }

    @Test
    void searchActionRequiredOrdersFiltersUnassignedOrders() {

        User user = createUser("action-required-unassigned-user");

        AdminAccount admin = createAdminAccount(
                "action-required-unassigned-admin",
                true);

        Order assignedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 1, 10, 0));

        Order unassignedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 2, 10, 0));

        assignedOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        unassignedOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        assignedOrder.changeAssignedAdminAccount(admin);

        entityManager.flush();

        Page<AdminActionRequiredOrderSearchProjection> result = orderRepository.searchActionRequiredOrders(
                null,
                user.getId(),
                SEARCH_FROM,
                SEARCH_TO,
                null,
                List.of("NEEDS_ACTION", "IN_PROGRESS"),
                null,
                "UNASSIGNED",
                null,
                "OLDEST",
                PageRequest.of(0, 20));

        assertEquals(1, result.getTotalElements());

        assertEquals(
                unassignedOrder.getId(),
                result.getContent()
                        .get(0)
                        .getOrderId());
    }

    @Test
    void searchActionRequiredOrdersFiltersByAssignedAdminAccountId() {

        User user = createUser("action-required-specific-user");

        AdminAccount firstAdmin = createAdminAccount(
                "action-required-specific-admin-1",
                true);

        AdminAccount secondAdmin = createAdminAccount(
                "action-required-specific-admin-2",
                true);

        Order firstOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 1, 10, 0));

        Order secondOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 2, 10, 0));

        firstOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        secondOrder.changeHandlingStatus(
                OrderHandlingStatus.IN_PROGRESS);

        firstOrder.changeAssignedAdminAccount(firstAdmin);
        secondOrder.changeAssignedAdminAccount(secondAdmin);

        entityManager.flush();

        Page<AdminActionRequiredOrderSearchProjection> result = orderRepository.searchActionRequiredOrders(
                null,
                user.getId(),
                SEARCH_FROM,
                SEARCH_TO,
                null,
                List.of("NEEDS_ACTION", "IN_PROGRESS"),
                null,
                "SPECIFIC",
                secondAdmin.getId(),
                "OLDEST",
                PageRequest.of(0, 20));

        assertEquals(1, result.getTotalElements());

        assertEquals(
                secondOrder.getId(),
                result.getContent()
                        .get(0)
                        .getOrderId());
    }

    @Test
    void countByAssignedAdminAccountIdAndHandlingStatusInCountsOnlyMyActionRequiredOrders() {

        User user = createUser(
                "my-assigned-count-user");

        AdminAccount loginAdmin = createAdminAccount(
                "my-assigned-count-admin",
                true);

        AdminAccount otherAdmin = createAdminAccount(
                "my-assigned-count-other-admin",
                true);

        Order needsActionOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        1,
                        10,
                        0));

        needsActionOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        needsActionOrder.changeAssignedAdminAccount(
                loginAdmin);

        Order inProgressOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        2,
                        10,
                        0));

        inProgressOrder.changeHandlingStatus(
                OrderHandlingStatus.IN_PROGRESS);

        inProgressOrder.changeAssignedAdminAccount(
                loginAdmin);

        Order resolvedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        3,
                        10,
                        0));

        resolvedOrder.changeHandlingStatus(
                OrderHandlingStatus.RESOLVED);

        resolvedOrder.changeAssignedAdminAccount(
                loginAdmin);

        Order otherAdminsOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        4,
                        10,
                        0));

        otherAdminsOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        otherAdminsOrder.changeAssignedAdminAccount(
                otherAdmin);

        Order unassignedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        5,
                        10,
                        0));

        unassignedOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        entityManager.flush();
        entityManager.clear();

        long result = orderRepository
                .countByAssignedAdminAccount_IdAndHandlingStatusIn(
                        loginAdmin.getId(),
                        List.of(
                                OrderHandlingStatus.NEEDS_ACTION,
                                OrderHandlingStatus.IN_PROGRESS));

        assertEquals(2L, result);
    }

    @Test
    void findAllWithAssignedAdminByIdInFetchesAssignedAdminAccount() {

        User user = createUser("assigned-admin-fetch-user");

        AdminAccount admin = createAdminAccount(
                "assigned-admin-fetch-admin",
                true);

        Order order = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 1, 10, 0));

        order.changeAssignedAdminAccount(admin);

        entityManager.flush();
        entityManager.clear();

        List<Order> result = orderRepository.findAllWithAssignedAdminByIdIn(
                List.of(order.getId()));

        entityManager.clear();

        assertEquals(1, result.size());

        Order loadedOrder = result.get(0);

        assertEquals(
                admin.getId(),
                loadedOrder.getAssignedAdminAccount().getId());

        assertEquals(
                "assigned-admin-fetch-admin",
                loadedOrder.getAssignedAdminAccount().getUsername());
    }

    @Test
    void findActionRequiredAgingSummaryCountsThreeAndSevenDaysOrMore() {

        User user = createUser("action-required-aging-summary-user");

        Order threeDaysOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 1, 10, 0));

        Order sevenDaysOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 2, 10, 0));

        Order recentOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 3, 10, 0));

        threeDaysOrder.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);
        sevenDaysOrder.changeHandlingStatus(OrderHandlingStatus.IN_PROGRESS);
        recentOrder.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);

        createHandlingStatusHistory(
                threeDaysOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 9, 7, 23, 59));

        createHandlingStatusHistory(
                sevenDaysOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.IN_PROGRESS,
                LocalDateTime.of(2026, 9, 3, 23, 59));

        createHandlingStatusHistory(
                recentOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 9, 8, 0, 0));

        ActionRequiredAgingSummaryProjection result = orderRepository.findActionRequiredAgingSummary(
                LocalDateTime.of(2026, 9, 8, 0, 0),
                LocalDateTime.of(2026, 9, 4, 0, 0),
                "ALL",
                null);

        assertEquals(2, result.getThreeDaysOrMoreCount());
        assertEquals(1, result.getSevenDaysOrMoreCount());
    }

    @Test
    void findActionRequiredAgingSummaryUsesLatestHandlingStatusHistory() {

        User user = createUser("action-required-aging-latest-user");

        Order order = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 1, 10, 0));

        order.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);

        createHandlingStatusHistory(
                order,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 9, 1, 10, 0));

        createHandlingStatusHistory(
                order,
                OrderHandlingStatus.NEEDS_ACTION,
                OrderHandlingStatus.IN_PROGRESS,
                LocalDateTime.of(2026, 9, 9, 10, 0));

        order.changeHandlingStatus(OrderHandlingStatus.IN_PROGRESS);

        entityManager.flush();

        ActionRequiredAgingSummaryProjection result = orderRepository.findActionRequiredAgingSummary(
                LocalDateTime.of(2026, 9, 8, 0, 0),
                LocalDateTime.of(2026, 9, 4, 0, 0),
                "ALL",
                null);

        assertEquals(0, result.getThreeDaysOrMoreCount());
        assertEquals(0, result.getSevenDaysOrMoreCount());
    }

    @Test
    void findActionRequiredAgingSummaryExcludesOrdersWithoutHistory() {

        User user = createUser("action-required-aging-no-history-user");

        Order order = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 1, 10, 0));

        order.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);

        entityManager.flush();

        ActionRequiredAgingSummaryProjection result = orderRepository.findActionRequiredAgingSummary(
                LocalDateTime.of(2026, 9, 8, 0, 0),
                LocalDateTime.of(2026, 9, 4, 0, 0),
                "ALL",
                null);

        assertEquals(0, result.getThreeDaysOrMoreCount());
        assertEquals(0, result.getSevenDaysOrMoreCount());
    }

    @Test
    void findActionRequiredAgingSummaryExcludesNonActionRequiredStatuses() {

        User user = createUser("action-required-aging-status-user");

        Order resolvedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 1, 10, 0));

        resolvedOrder.changeHandlingStatus(OrderHandlingStatus.NEEDS_ACTION);

        createHandlingStatusHistory(
                resolvedOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 9, 1, 10, 0));

        resolvedOrder.changeHandlingStatus(OrderHandlingStatus.RESOLVED);

        entityManager.flush();

        ActionRequiredAgingSummaryProjection result = orderRepository.findActionRequiredAgingSummary(
                LocalDateTime.of(2026, 9, 8, 0, 0),
                LocalDateTime.of(2026, 9, 4, 0, 0),
                "ALL",
                null);

        assertEquals(0, result.getThreeDaysOrMoreCount());
        assertEquals(0, result.getSevenDaysOrMoreCount());
    }

    @Test
    void findActionRequiredAgingSummaryFiltersByAssignedAdminAccountId() {

        User user = createUser(
                "my-assigned-aging-summary-user");

        AdminAccount loginAdmin = createAdminAccount(
                "my-assigned-aging-summary-admin",
                true);

        AdminAccount otherAdmin = createAdminAccount(
                "my-assigned-aging-summary-other-admin",
                true);

        Order myThreeDaysOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 1, 10, 0));

        myThreeDaysOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        myThreeDaysOrder.changeAssignedAdminAccount(
                loginAdmin);

        createHandlingStatusHistory(
                myThreeDaysOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 9, 7, 23, 59));

        Order mySevenDaysOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 2, 10, 0));

        mySevenDaysOrder.changeHandlingStatus(
                OrderHandlingStatus.IN_PROGRESS);

        mySevenDaysOrder.changeAssignedAdminAccount(
                loginAdmin);

        createHandlingStatusHistory(
                mySevenDaysOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.IN_PROGRESS,
                LocalDateTime.of(2026, 9, 3, 23, 59));

        Order otherAdminsOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 3, 10, 0));

        otherAdminsOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        otherAdminsOrder.changeAssignedAdminAccount(
                otherAdmin);

        createHandlingStatusHistory(
                otherAdminsOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 9, 1, 10, 0));

        Order unassignedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 4, 10, 0));

        unassignedOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        createHandlingStatusHistory(
                unassignedOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 9, 1, 10, 0));

        entityManager.flush();
        entityManager.clear();

        ActionRequiredAgingSummaryProjection result = orderRepository.findActionRequiredAgingSummary(
                LocalDateTime.of(2026, 9, 8, 0, 0),
                LocalDateTime.of(2026, 9, 4, 0, 0),
                "ME",
                loginAdmin.getId());

        assertEquals(
                2L,
                result.getThreeDaysOrMoreCount());

        assertEquals(
                1L,
                result.getSevenDaysOrMoreCount());
    }

    @Test
    void findActionRequiredAgingSummaryFiltersUnassignedOrders() {

        User user = createUser(
                "unassigned-aging-summary-user");

        AdminAccount admin = createAdminAccount(
                "unassigned-aging-summary-admin",
                true);

        Order unassignedThreeDaysOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 1, 10, 0));

        unassignedThreeDaysOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        createHandlingStatusHistory(
                unassignedThreeDaysOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 9, 7, 23, 59));

        Order unassignedSevenDaysOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 2, 10, 0));

        unassignedSevenDaysOrder.changeHandlingStatus(
                OrderHandlingStatus.IN_PROGRESS);

        createHandlingStatusHistory(
                unassignedSevenDaysOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.IN_PROGRESS,
                LocalDateTime.of(2026, 9, 3, 23, 59));

        Order assignedOldOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 3, 10, 0));

        assignedOldOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        assignedOldOrder.changeAssignedAdminAccount(
                admin);

        createHandlingStatusHistory(
                assignedOldOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 9, 1, 10, 0));

        Order unassignedRecentOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 8, 4, 10, 0));

        unassignedRecentOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        createHandlingStatusHistory(
                unassignedRecentOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 9, 8, 0, 0));

        entityManager.flush();
        entityManager.clear();

        ActionRequiredAgingSummaryProjection result = orderRepository.findActionRequiredAgingSummary(
                LocalDateTime.of(2026, 9, 8, 0, 0),
                LocalDateTime.of(2026, 9, 4, 0, 0),
                "UNASSIGNED",
                null);

        assertEquals(
                2,
                result.getThreeDaysOrMoreCount());

        assertEquals(
                1,
                result.getSevenDaysOrMoreCount());
    }

    @Test
    void findActionRequiredOrderCountsByAssigneeGroupsAndCountsActionRequiredOrders() {

        User user = createUser(
                "assignee-summary-user");

        AdminAccount firstAdmin = createAdminAccount(
                "assignee-summary-admin-1",
                true);

        AdminAccount secondAdmin = createAdminAccount(
                "assignee-summary-admin-2",
                true);

        Order needsActionOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        1,
                        10,
                        0));

        needsActionOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        needsActionOrder.changeAssignedAdminAccount(
                firstAdmin);

        Order inProgressOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        2,
                        10,
                        0));

        inProgressOrder.changeHandlingStatus(
                OrderHandlingStatus.IN_PROGRESS);

        inProgressOrder.changeAssignedAdminAccount(
                firstAdmin);

        Order secondAdminsOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        3,
                        10,
                        0));

        secondAdminsOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        secondAdminsOrder.changeAssignedAdminAccount(
                secondAdmin);

        Order resolvedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        4,
                        10,
                        0));

        resolvedOrder.changeHandlingStatus(
                OrderHandlingStatus.RESOLVED);

        resolvedOrder.changeAssignedAdminAccount(
                firstAdmin);

        entityManager.flush();
        entityManager.clear();

        List<AdminAssigneeActionRequiredCountProjection> result = orderRepository
                .findActionRequiredOrderCountsByAssignee(
                        LocalDateTime.of(2026, 9, 8, 0, 0),
                        LocalDateTime.of(2026, 9, 4, 0, 0));

        assertEquals(2, result.size());

        assertEquals(
                firstAdmin.getId(),
                result.get(0).getAdminAccountId());

        assertEquals(
                "assignee-summary-admin-1",
                result.get(0).getUsername());

        assertEquals(
                2L,
                result.get(0).getOrderCount());

        assertEquals(
                secondAdmin.getId(),
                result.get(1).getAdminAccountId());

        assertEquals(
                1L,
                result.get(1).getOrderCount());
    }

    @Test
    void findActionRequiredOrderCountsByAssigneeExcludesUnassignedAndZeroCountAdmins() {

        User user = createUser(
                "assignee-summary-exclude-user");

        AdminAccount assignedAdmin = createAdminAccount(
                "assignee-summary-assigned-admin",
                true);

        createAdminAccount(
                "assignee-summary-zero-admin",
                true);

        Order assignedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        1,
                        10,
                        0));

        assignedOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        assignedOrder.changeAssignedAdminAccount(
                assignedAdmin);

        Order unassignedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        2,
                        10,
                        0));

        unassignedOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        entityManager.flush();
        entityManager.clear();

        List<AdminAssigneeActionRequiredCountProjection> result = orderRepository
                .findActionRequiredOrderCountsByAssignee(
                        LocalDateTime.of(2026, 9, 8, 0, 0),
                        LocalDateTime.of(2026, 9, 4, 0, 0));

        assertEquals(1, result.size());

        assertEquals(
                assignedAdmin.getId(),
                result.get(0).getAdminAccountId());

        assertEquals(
                1L,
                result.get(0).getOrderCount());
    }

    @Test
    void findActionRequiredOrderCountsByAssigneeIncludesDisabledAdminWithActionRequiredOrders() {

        User user = createUser(
                "assignee-summary-disabled-user");

        AdminAccount disabledAdmin = createAdminAccount(
                "assignee-summary-disabled-admin",
                false);

        createAdminAccount(
                "assignee-summary-disabled-zero-admin",
                false);

        Order order = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        1,
                        10,
                        0));

        order.changeHandlingStatus(
                OrderHandlingStatus.IN_PROGRESS);

        order.changeAssignedAdminAccount(
                disabledAdmin);

        entityManager.flush();
        entityManager.clear();

        List<AdminAssigneeActionRequiredCountProjection> result = orderRepository
                .findActionRequiredOrderCountsByAssignee(
                        LocalDateTime.of(2026, 9, 8, 0, 0),
                        LocalDateTime.of(2026, 9, 4, 0, 0));

        assertEquals(1, result.size());

        assertEquals(
                disabledAdmin.getId(),
                result.get(0).getAdminAccountId());

        assertEquals(
                "assignee-summary-disabled-admin",
                result.get(0).getUsername());

        assertEquals(
                false,
                result.get(0).getEnabled());

        assertEquals(
                1L,
                result.get(0).getOrderCount());
    }

    @Test
    void findActionRequiredOrderCountsByAssigneeCountsAgingByLatestHandlingStatusHistory() {

        User user = createUser(
                "assignee-aging-summary-user");

        AdminAccount firstAdmin = createAdminAccount(
                "assignee-aging-summary-admin-1",
                true);

        AdminAccount secondAdmin = createAdminAccount(
                "assignee-aging-summary-admin-2",
                true);

        // firstAdmin: 7日以上
        Order sevenDaysOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 1, 10, 0));

        sevenDaysOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        sevenDaysOrder.changeAssignedAdminAccount(
                firstAdmin);

        createHandlingStatusHistory(
                sevenDaysOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 9, 3, 23, 59));

        // firstAdmin: 古い履歴はあるが、最新履歴が3日未満
        Order latestHistoryRecentOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 2, 10, 0));

        latestHistoryRecentOrder.changeHandlingStatus(
                OrderHandlingStatus.IN_PROGRESS);

        latestHistoryRecentOrder.changeAssignedAdminAccount(
                firstAdmin);

        createHandlingStatusHistory(
                latestHistoryRecentOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 9, 1, 10, 0));

        createHandlingStatusHistory(
                latestHistoryRecentOrder,
                OrderHandlingStatus.NEEDS_ACTION,
                OrderHandlingStatus.IN_PROGRESS,
                LocalDateTime.of(2026, 9, 9, 10, 0));

        // firstAdmin: 履歴なし → 総件数のみ
        Order noHistoryOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 3, 10, 0));

        noHistoryOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        noHistoryOrder.changeAssignedAdminAccount(
                firstAdmin);

        // secondAdmin: 3日以上だが7日未満
        Order threeDaysOrder = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 4, 10, 0));

        threeDaysOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        threeDaysOrder.changeAssignedAdminAccount(
                secondAdmin);

        createHandlingStatusHistory(
                threeDaysOrder,
                OrderHandlingStatus.NONE,
                OrderHandlingStatus.NEEDS_ACTION,
                LocalDateTime.of(2026, 9, 7, 23, 59));

        entityManager.flush();
        entityManager.clear();

        List<AdminAssigneeActionRequiredCountProjection> result = orderRepository
                .findActionRequiredOrderCountsByAssignee(
                        LocalDateTime.of(2026, 9, 8, 0, 0),
                        LocalDateTime.of(2026, 9, 4, 0, 0));

        assertEquals(2, result.size());

        assertEquals(
                firstAdmin.getId(),
                result.get(0).getAdminAccountId());

        assertEquals(
                3L,
                result.get(0).getOrderCount());

        assertEquals(
                1L,
                result.get(0).getThreeDaysOrMoreCount());

        assertEquals(
                1L,
                result.get(0).getSevenDaysOrMoreCount());

        assertEquals(
                secondAdmin.getId(),
                result.get(1).getAdminAccountId());

        assertEquals(
                1L,
                result.get(1).getOrderCount());

        assertEquals(
                1L,
                result.get(1).getThreeDaysOrMoreCount());

        assertEquals(
                0L,
                result.get(1).getSevenDaysOrMoreCount());
    }

    @Test
    void countByAssignedAdminAccountIsNullAndHandlingStatusInCountsOnlyUnassignedActionRequiredOrders() {

        User user = createUser(
                "unassigned-action-required-count-user");

        AdminAccount admin = createAdminAccount(
                "unassigned-action-required-count-admin",
                true);

        Order needsActionOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        1,
                        10,
                        0));

        needsActionOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        Order inProgressOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        2,
                        10,
                        0));

        inProgressOrder.changeHandlingStatus(
                OrderHandlingStatus.IN_PROGRESS);

        Order resolvedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        3,
                        10,
                        0));

        resolvedOrder.changeHandlingStatus(
                OrderHandlingStatus.RESOLVED);

        Order assignedOrder = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        4,
                        10,
                        0));

        assignedOrder.changeHandlingStatus(
                OrderHandlingStatus.NEEDS_ACTION);

        assignedOrder.changeAssignedAdminAccount(
                admin);

        entityManager.flush();
        entityManager.clear();

        long result = orderRepository
                .countByAssignedAdminAccountIsNullAndHandlingStatusIn(
                        List.of(
                                OrderHandlingStatus.NEEDS_ACTION,
                                OrderHandlingStatus.IN_PROGRESS));

        assertEquals(
                2L,
                result);
    }

    @Test
    void findByIdWithItemsFetchesAssignedAdminAccount() {

        User user = createUser("assignee-fetch-user");

        AdminAccount admin = createAdminAccount(
                "assigned-admin",
                true);

        Order order = createOrder(
                user.getId(),
                LocalDateTime.of(
                        2026,
                        9,
                        11,
                        10,
                        0),
                1000);

        order.changeAssignedAdminAccount(admin);

        entityManager.flush();
        entityManager.clear();

        Order actual = orderRepository.findByIdWithItems(
                order.getId())
                .orElseThrow();

        entityManager.clear();

        assertEquals(
                admin.getId(),
                actual.getAssignedAdminAccount().getId());

        assertEquals(
                "assigned-admin",
                actual.getAssignedAdminAccount().getUsername());
    }

    @Test
    void findCustomerPurchaseSummaryAggregatesOrdersForCustomer() {

        User user = createUser("purchase-summary-user");

        Order ordered = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 1, 10, 0),
                1000);

        Order paid = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 2, 11, 0),
                2000);

        com.example.ecsite.support.TestOrders.markPaid(paid);

        Order shipped = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 3, 12, 0),
                3000);

        com.example.ecsite.support.TestOrders.markPaid(shipped);
        com.example.ecsite.support.TestOrders.markShipped(shipped);

        Order cancelled = createOrder(
                user.getId(),
                LocalDateTime.of(2026, 9, 4, 13, 0),
                4000);

        cancelled.cancel(cancelled.getOrderedAt().plusMinutes(1));

        orderRepository.saveAll(List.of(
                ordered,
                paid,
                shipped,
                cancelled));

        AdminCustomerPurchaseSummaryProjection summary = orderRepository.findCustomerPurchaseSummary(user.getId());

        assertThat(summary.getOrderCount()).isEqualTo(4L);
        assertThat(summary.getPurchaseAmount()).isEqualTo(5000L);
        assertThat(summary.getLastOrderedAt())
                .isEqualTo(LocalDateTime.of(2026, 9, 4, 13, 0));
    }

    @Test
    void findCustomerPurchaseSummaryReturnsZeroValuesWhenCustomerHasNoOrders() {

        User user = createUser("purchase-summary-return-zero-user");

        AdminCustomerPurchaseSummaryProjection summary = orderRepository.findCustomerPurchaseSummary(user.getId());

        assertThat(summary.getOrderCount()).isZero();
        assertThat(summary.getPurchaseAmount()).isZero();
        assertThat(summary.getLastOrderedAt()).isNull();
    }

    @Test
    void savePersistsOrderCharge() {

        User user = createUser("order-charge-user");
        TaxCategory taxCategory = getStandardTaxCategory();

        Order order = TestOrders.legacy(
                user.getId(),
                1550,
                LocalDateTime.of(2026, 9, 29, 10, 0),
                LocalDateTime.of(2026, 9, 29, 14, 0));

        OrderCharge charge = new OrderCharge(
                OrderChargeType.SHIPPING,
                "送料・梱包料",
                550,
                taxCategory.getId(),
                taxCategory.getCode(),
                taxCategory.getName(),
                taxCategory.getTaxRate(),
                10);

        order.addCharge(charge);

        Order saved = orderRepository.save(order);

        entityManager.flush();
        entityManager.clear();

        Order found = orderRepository
                .findById(saved.getId())
                .orElseThrow();

        assertEquals(1, found.getCharges().size());

        OrderCharge savedCharge = found.getCharges().get(0);

        assertEquals(OrderChargeType.SHIPPING, savedCharge.getChargeType());
        assertEquals("送料・梱包料", savedCharge.getName());
        assertEquals(550, savedCharge.getAmount());
        assertEquals(taxCategory.getId(), savedCharge.getTaxCategoryId());
        assertEquals("STANDARD", savedCharge.getTaxCategoryCode());
        assertEquals("標準税率", savedCharge.getTaxCategoryName());
        assertEquals(0, new BigDecimal("10.00").compareTo(savedCharge.getTaxRate()));
        assertEquals(10, savedCharge.getDisplayOrder());
    }

    @Test
    void findByIdWithChargesFetchesCharges() {

        User user = createUser(
                "admin-order-charge-fetch-user");

        TaxCategory taxCategory = getStandardTaxCategory();

        Order order = TestOrders.legacy(
                user.getId(),
                1550,
                LocalDateTime.of(
                        2026, 9, 29, 10, 0),
                LocalDateTime.of(
                        2026, 9, 29, 14, 0));

        OrderCharge charge = new OrderCharge(
                OrderChargeType.SHIPPING,
                "送料・梱包料",
                550,
                taxCategory.getId(),
                taxCategory.getCode(),
                taxCategory.getName(),
                taxCategory.getTaxRate(),
                10);

        order.addCharge(charge);

        Order saved = orderRepository.save(order);

        entityManager.flush();
        entityManager.clear();

        Order found = orderRepository
                .findByIdWithCharges(
                        saved.getId())
                .orElseThrow();

        /*
         * Repositoryのトランザクション管理から
         * 切り離した後でも付帯料金を参照できることを確認する。
         */
        entityManager.clear();

        assertEquals(
                1,
                found.getCharges().size());

        OrderCharge foundCharge = found.getCharges().get(0);

        assertEquals(
                OrderChargeType.SHIPPING,
                foundCharge.getChargeType());

        assertEquals(
                "送料・梱包料",
                foundCharge.getName());

        assertEquals(
                550,
                foundCharge.getAmount());
    }

    private Order createOrder(
            Long userId,
            LocalDateTime orderedAt,
            int totalAmount) {

        LocalDateTime changeDeadlineAt = orderedAt.toLocalTime().isBefore(LocalTime.of(14, 0))
                ? orderedAt.toLocalDate()
                        .atTime(14, 0)
                : orderedAt.toLocalDate()
                        .plusDays(1)
                        .atTime(14, 0);

        Order order = TestOrders.legacy(
                userId,
                totalAmount,
                orderedAt,
                changeDeadlineAt);

        Order saved = orderRepository.save(order);
        entityManager.flush();

        return saved;
    }

    @Test
    void findByIdAndUserIdWithChargesFetchesCharges() {

        User user = createUser(
                "order-charge-fetch-user");

        TaxCategory taxCategory = getStandardTaxCategory();

        Order order = TestOrders.legacy(
                user.getId(),
                1550,
                LocalDateTime.of(
                        2026, 9, 29, 10, 0),
                LocalDateTime.of(
                        2026, 9, 29, 14, 0));

        OrderCharge charge = new OrderCharge(
                OrderChargeType.SHIPPING,
                "送料・梱包料",
                550,
                taxCategory.getId(),
                taxCategory.getCode(),
                taxCategory.getName(),
                taxCategory.getTaxRate(),
                10);

        order.addCharge(charge);

        Order saved = orderRepository.save(order);

        entityManager.flush();
        entityManager.clear();

        Order found = orderRepository
                .findByIdAndUserIdWithCharges(
                        saved.getId(),
                        user.getId())
                .orElseThrow();

        /*
         * Repositoryのトランザクション管理から
         * 切り離した後でも付帯料金を参照できることを確認する。
         */
        entityManager.clear();

        assertEquals(
                1,
                found.getCharges().size());

        OrderCharge foundCharge = found.getCharges().get(0);

        assertEquals(
                OrderChargeType.SHIPPING,
                foundCharge.getChargeType());

        assertEquals(
                "送料・梱包料",
                foundCharge.getName());

        assertEquals(
                550,
                foundCharge.getAmount());
    }

    private Order createOrderWithItem(
            Long userId,
            LocalDateTime orderedAt,
            Product product,
            String productName,
            int price,
            int quantity) {

        OrderItem item = new OrderItem(
                product.getId(),
                productName,
                product.getCategory().getId(),
                product.getCategory().getName(),
                product.getTaxCategory().getId(),
                product.getTaxCategory().getCode(),
                product.getTaxCategory().getName(),
                product.getTaxCategory().getTaxRate(),
                price,
                quantity);

        LocalDateTime changeDeadlineAt = orderedAt.toLocalTime()
                .isBefore(LocalTime.of(14, 0))
                        ? orderedAt.toLocalDate()
                                .atTime(14, 0)
                        : orderedAt.toLocalDate()
                                .plusDays(1)
                                .atTime(14, 0);

        Order order = TestOrders.legacy(
                userId,
                item.getSubtotal(),
                orderedAt,
                changeDeadlineAt);

        order.addItem(item);

        Order saved = orderRepository.save(order);
        entityManager.flush();

        return saved;
    }

    private Product createProduct(
            String name,
            int price) {

        Category category = new Category(
                "ranking-category-" + System.nanoTime());

        entityManager.persist(category);

        Product product = new Product();
        product.setName(name);
        product.setPrice(price);
        product.setTaxCategory(getStandardTaxCategory());
        product.setStock(100);
        product.setCategory(category);

        entityManager.persist(product);
        entityManager.flush();

        return product;
    }

    private TaxCategory getStandardTaxCategory() {
        return taxCategoryRepository
                .findByCode("STANDARD")
                .orElseThrow();
    }

    private User createUser(String username) {

        User user = new User();
        user.setUsername(username);
        user.setPassword("password");
        user.setEnabled(true);

        LocalDateTime now = LocalDateTime.now();

        user.setCreatedAt(now);
        user.setUpdatedAt(now);

        User saved = userRepository.save(user);
        entityManager.flush();

        return saved;
    }

    private void createHandlingStatusHistory(
            Order order,
            OrderHandlingStatus fromStatus,
            OrderHandlingStatus toStatus,
            LocalDateTime changedAt) {

        OrderHandlingStatusHistory history = OrderHandlingStatusHistory.create(
                order,
                fromStatus,
                toStatus,
                1L,
                "admin",
                null);

        entityManager.persist(history);
        entityManager.flush();

        entityManager.createNativeQuery("""
                UPDATE order_handling_status_histories
                SET changed_at = :changedAt
                WHERE id = :id
                """)
                .setParameter("changedAt", changedAt)
                .setParameter("id", history.getId())
                .executeUpdate();

        entityManager.flush();
    }

    private AdminAccount createAdminAccount(
            String username,
            boolean enabled) {

        AdminAccount adminAccount = new AdminAccount();
        adminAccount.setUsername(username);
        adminAccount.setPassword("password");
        adminAccount.setEnabled(enabled);

        LocalDateTime now = LocalDateTime.now();

        adminAccount.setCreatedAt(now);
        adminAccount.setUpdatedAt(now);

        AdminAccount saved = adminAccountRepository.save(adminAccount);

        entityManager.flush();

        return saved;
    }

}
