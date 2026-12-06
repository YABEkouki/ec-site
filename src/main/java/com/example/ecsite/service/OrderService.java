package com.example.ecsite.service;

import com.example.ecsite.cart.Cart;
import com.example.ecsite.cart.CartItem;
import com.example.ecsite.entity.AdminAccount;
import com.example.ecsite.entity.Order;
import com.example.ecsite.entity.OrderCharge;
import com.example.ecsite.entity.OrderHandlingStatus;
import com.example.ecsite.entity.OrderItem;
import com.example.ecsite.entity.OrderShippingAddressHistoryActorType;
import com.example.ecsite.entity.OrderStatus;
import com.example.ecsite.entity.OrderStatusHistoryActorType;
import com.example.ecsite.entity.Product;
import com.example.ecsite.entity.TaxCategory;
import com.example.ecsite.exception.InvalidOrderStatusException;
import com.example.ecsite.exception.OrderNotFoundException;
import com.example.ecsite.exception.OrderValidationException;
import com.example.ecsite.exception.ProductNotFoundException;
import com.example.ecsite.form.CheckoutForm;
import com.example.ecsite.form.OrderShippingAddressForm;
import com.example.ecsite.repository.OrderRepository;
import com.example.ecsite.service.payment.OrderPaymentGuard;
import com.example.ecsite.service.pricing.OrderAmount;
import com.example.ecsite.service.pricing.OrderAmountCalculator;
import com.example.ecsite.service.pricing.OrderChargeAmount;
import com.example.ecsite.service.pricing.OrderPricingContext;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final ProductService productService;
    private final InventoryService inventoryService;
    private final OrderStatusHistoryService orderStatusHistoryService;
    private final OrderHandlingStatusHistoryService orderHandlingStatusHistoryService;
    private final OrderShippingAddressHistoryService orderShippingAddressHistoryService;
    private final OrderAssigneeHistoryService orderAssigneeHistoryService;
    private final AdminAccountService adminAccountService;
    private final OrderDeadlineCalculator orderDeadlineCalculator;
    private final TaxCategoryService taxCategoryService;
    private final OrderAmountCalculator orderAmountCalculator;
    private final OrderPaymentGuard orderPaymentGuard;
    private final OrderModificationGuard orderModificationGuard;
    private final Clock clock;

    @Autowired
    public OrderService(
            OrderRepository orderRepository,
            ProductService productService,
            InventoryService inventoryService,
            OrderStatusHistoryService orderStatusHistoryService,
            OrderHandlingStatusHistoryService orderHandlingStatusHistoryService,
            OrderShippingAddressHistoryService orderShippingAddressHistoryService,
            OrderAssigneeHistoryService orderAssigneeHistoryService,
            AdminAccountService adminAccountService,
            OrderDeadlineCalculator orderDeadlineCalculator,
            TaxCategoryService taxCategoryService,
            OrderAmountCalculator orderAmountCalculator,
            OrderPaymentGuard orderPaymentGuard,
            OrderModificationGuard orderModificationGuard) {

        this(
                orderRepository,
                productService,
                inventoryService,
                orderStatusHistoryService,
                orderHandlingStatusHistoryService,
                orderShippingAddressHistoryService,
                orderAssigneeHistoryService,
                adminAccountService,
                orderDeadlineCalculator,
                taxCategoryService,
                orderAmountCalculator,
                orderPaymentGuard,
                orderModificationGuard,
                Clock.system(ZoneId.of("Asia/Tokyo")));
    }

    OrderService(
            OrderRepository orderRepository,
            ProductService productService,
            InventoryService inventoryService,
            OrderStatusHistoryService orderStatusHistoryService,
            OrderHandlingStatusHistoryService orderHandlingStatusHistoryService,
            OrderShippingAddressHistoryService orderShippingAddressHistoryService,
            OrderAssigneeHistoryService orderAssigneeHistoryService,
            AdminAccountService adminAccountService,
            OrderDeadlineCalculator orderDeadlineCalculator,
            TaxCategoryService taxCategoryService,
            OrderAmountCalculator orderAmountCalculator,
            OrderPaymentGuard orderPaymentGuard,
            OrderModificationGuard orderModificationGuard,
            Clock clock) {

        this.orderRepository = orderRepository;
        this.productService = productService;
        this.inventoryService = inventoryService;
        this.orderStatusHistoryService = orderStatusHistoryService;
        this.orderHandlingStatusHistoryService = orderHandlingStatusHistoryService;
        this.orderShippingAddressHistoryService = orderShippingAddressHistoryService;
        this.orderAssigneeHistoryService = orderAssigneeHistoryService;
        this.adminAccountService = adminAccountService;
        this.orderDeadlineCalculator = orderDeadlineCalculator;
        this.taxCategoryService = taxCategoryService;
        this.orderAmountCalculator = orderAmountCalculator;
        this.orderPaymentGuard = orderPaymentGuard;
        this.orderModificationGuard = orderModificationGuard;
        this.clock = clock;
    }

    @Transactional
    public Order createOrder(
            Long userId,
            String username,
            Cart cart,
            CheckoutForm checkoutForm) {

        if (cart.getItems().isEmpty()) {
            throw new OrderValidationException(
                    "カートに商品がありません。");
        }

        LocalDateTime orderedAt = LocalDateTime.now(clock);

        // Feature127: the change deadline is fixed only at formal acceptance
        // (initial authorization success, including 3-D Secure), not at checkout.
        Order order = Order.awaitingAcceptance(userId, orderedAt);

        OrderPricingContext pricingContext = new OrderPricingContext();

        order.setShippingAddress(
                checkoutForm.getShippingName().trim(),
                checkoutForm.getShippingPostalCode().trim(),
                checkoutForm.getShippingPrefecture().trim(),
                checkoutForm.getShippingCity().trim(),
                checkoutForm.getShippingAddressLine().trim(),
                checkoutForm.getShippingPhone().trim());

        for (CartItem cartItem : cart.getItems().stream()
                .sorted(Comparator.comparing(CartItem::getProductId)).toList()) {

            Product product;

            try {
                product = productService.findByIdForUpdate(
                        cartItem.getProductId());

            } catch (ProductNotFoundException e) {
                throw new OrderValidationException(
                        cartItem.getProductName()
                                + "は現在購入できません。",
                        e);
            }

            if (product.getPrice() != cartItem.getPrice()) {

                int oldPrice = cartItem.getPrice();
                int newPrice = product.getPrice();

                cart.refreshPrice(
                        cartItem.getProductId(),
                        newPrice);

                throw new OrderValidationException(
                        product.getName()
                                + "の価格が"
                                + oldPrice
                                + "円から"
                                + newPrice
                                + "円に変更されました。"
                                + "カートを確認してください。");
            }

            if (product.getStock() < cartItem.getQuantity()) {
                throw new OrderValidationException(
                        product.getName()
                                + "の在庫が不足しています。");
            }

            TaxCategory taxCategory = product.getTaxCategory();

            OrderItem orderItem = new OrderItem(
                    product.getId(),
                    product.getName(),
                    product.getCategory().getId(),
                    product.getCategory().getName(),
                    taxCategory.getId(),
                    taxCategory.getCode(),
                    taxCategory.getName(),
                    taxCategory.getTaxRate(),
                    product.getPrice(),
                    cartItem.getQuantity());

            order.addItem(orderItem);

            pricingContext.addItem(
                    product.getPrice(),
                    cartItem.getQuantity(),
                    taxCategory.getId(),
                    taxCategory.getCode(),
                    taxCategory.getName(),
                    taxCategory.getTaxRate());
        }

        TaxCategory shippingTaxCategory = taxCategoryService.findStandardTaxCategory();

        OrderAmount orderAmount = orderAmountCalculator.calculate(
                pricingContext,
                shippingTaxCategory);

        order.applyAmount(orderAmount);

        for (OrderChargeAmount chargeAmount : orderAmount.charges()) {

            OrderCharge orderCharge = new OrderCharge(
                    chargeAmount.chargeType(),
                    chargeAmount.name(),
                    chargeAmount.amount(),
                    chargeAmount.taxCategoryId(),
                    chargeAmount.taxCategoryCode(),
                    chargeAmount.taxCategoryName(),
                    chargeAmount.taxRate(),
                    chargeAmount.displayOrder());

            order.addCharge(orderCharge);
        }

        Order savedOrder = orderRepository.save(order);

        orderStatusHistoryService.record(
                savedOrder,
                null,
                OrderStatus.ORDERED,
                OrderStatusHistoryActorType.USER,
                userId,
                username);

        for (OrderItem item : savedOrder.getItems().stream().sorted(Comparator.comparing(OrderItem::getProductId)).toList()) {

            inventoryService.decreaseForOrder(
                    item.getProductId(),
                    item.getQuantity(),
                    savedOrder.getId());
        }

        return savedOrder;
    }

    @Transactional(readOnly = true)
    public Page<Order> findOrdersByUserId(Long userId, int page, int size) {

        Pageable pageable = PageRequest.of(page, size);

        return orderRepository.findByUserIdOrderByOrderedAtDesc(userId, pageable);
    }

    @Transactional(readOnly = true)
    public void validateCart(Cart cart) {

        if (cart.getItems().isEmpty()) {
            throw new OrderValidationException(
                    "カートに商品がありません。");
        }

        List<String> messages = new ArrayList<>();

        for (CartItem cartItem : cart.getItems()) {

            Product product;

            try {
                product = productService.findById(
                        cartItem.getProductId());

            } catch (ProductNotFoundException e) {
                messages.add(
                        cartItem.getProductName()
                                + "は現在購入できません。");
                continue;
            }

            if (product.getPrice() != cartItem.getPrice()) {

                int oldPrice = cartItem.getPrice();
                int newPrice = product.getPrice();

                cart.refreshPrice(
                        cartItem.getProductId(),
                        newPrice);

                messages.add(
                        product.getName()
                                + "の価格が"
                                + oldPrice
                                + "円から"
                                + newPrice
                                + "円に変更されました。");
            }

            if (product.getStock() < cartItem.getQuantity()) {

                messages.add(
                        product.getName()
                                + "の在庫が不足しています。");
            }
        }

        if (!messages.isEmpty()) {
            throw new OrderValidationException(
                    String.join(" ", messages));
        }
    }

    @Transactional(readOnly = true)
    public OrderAmount calculateOrderAmount(Cart cart) {

        OrderPricingContext pricingContext = new OrderPricingContext();

        for (CartItem cartItem : cart.getItems()) {

            Product product = productService.findById(
                    cartItem.getProductId());

            TaxCategory taxCategory = product.getTaxCategory();

            pricingContext.addItem(
                    product.getPrice(),
                    cartItem.getQuantity(),
                    taxCategory.getId(),
                    taxCategory.getCode(),
                    taxCategory.getName(),
                    taxCategory.getTaxRate());
        }

        TaxCategory shippingTaxCategory = taxCategoryService.findStandardTaxCategory();

        return orderAmountCalculator.calculate(
                pricingContext,
                shippingTaxCategory);
    }

    @Transactional(readOnly = true)
    public Order findOrderWithItems(Long id) {

        Order order = orderRepository
                .findByIdWithItems(id)
                .orElseThrow(() -> new OrderNotFoundException(id));

        orderRepository
                .findByIdWithCharges(id)
                .orElseThrow(() -> new OrderNotFoundException(id));

        return order;
    }

    public void cancelOrderAfterPaymentCancellation(
            Order order,
            Long accountId,
            String username,
            String internalNote) {

        cancelAndRestoreStock(
                order,
                OrderStatusHistoryActorType.ADMIN,
                accountId,
                username,
                internalNote,
                LocalDateTime.now(clock));
    }

    /** Feature146: cancels a prepared order whose shipping stop the caller records in this transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelOrderForShippingStop(
            Order order,
            Long accountId,
            String username,
            String internalNote) {

        cancelAndRestoreStock(
                order,
                OrderStatusHistoryActorType.ADMIN,
                accountId,
                username,
                internalNote,
                LocalDateTime.now(clock),
                true);
    }

    @Transactional
    public void cancelOrder(
            Long id,
            Long accountId,
            String username,
            String internalNote) {

        Order order = findOrderForUpdate(id);
        orderPaymentGuard.validateLocalCancellation(order);
        LocalDateTime now = orderModificationGuard.requireAllowed(order);

        cancelAndRestoreStock(
                order,
                OrderStatusHistoryActorType.ADMIN,
                accountId,
                username,
                internalNote,
                now);
    }

    @Transactional
    public boolean changeHandlingStatus(
            Long id,
            OrderHandlingStatus handlingStatus,
            Long assignedAdminAccountId,
            Long changedByAccountId,
            String changedByUsername) {

        Order order = findOrderForUpdate(id);

        OrderHandlingStatus fromStatus = order.getHandlingStatus();

        AdminAccount currentAssignedAdmin = order.getAssignedAdminAccount();

        Long currentAssignedAdminId = currentAssignedAdmin == null
                ? null
                : currentAssignedAdmin.getId();

        boolean handlingStatusChanged = fromStatus != handlingStatus;

        boolean assignedAdminChanged = !Objects.equals(
                currentAssignedAdminId,
                assignedAdminAccountId);

        if (!handlingStatusChanged
                && !assignedAdminChanged) {
            return false;
        }

        AdminAccount newAssignedAdmin = currentAssignedAdmin;

        if (assignedAdminChanged) {

            newAssignedAdmin = null;

            if (assignedAdminAccountId != null) {

                if (handlingStatus != OrderHandlingStatus.NEEDS_ACTION
                        && handlingStatus != OrderHandlingStatus.IN_PROGRESS) {

                    throw new IllegalArgumentException(
                            "担当管理者を設定できるのは要対応または対応中の注文のみです。");
                }

                newAssignedAdmin = adminAccountService.findById(
                        assignedAdminAccountId);

                if (!newAssignedAdmin.isEnabled()) {
                    throw new IllegalArgumentException(
                            "無効な管理者アカウントを担当者に設定することはできません。");
                }
            }
        }

        UUID changeEventId = UUID.randomUUID();

        if (assignedAdminChanged) {

            order.changeAssignedAdminAccount(
                    newAssignedAdmin);

            orderAssigneeHistoryService.record(
                    order,
                    currentAssignedAdmin == null
                            ? null
                            : currentAssignedAdmin.getId(),
                    currentAssignedAdmin == null
                            ? null
                            : currentAssignedAdmin.getUsername(),
                    newAssignedAdmin == null
                            ? null
                            : newAssignedAdmin.getId(),
                    newAssignedAdmin == null
                            ? null
                            : newAssignedAdmin.getUsername(),
                    changedByAccountId,
                    changedByUsername,
                    changeEventId);
        }

        if (handlingStatusChanged) {

            order.changeHandlingStatus(
                    handlingStatus);

            orderHandlingStatusHistoryService.record(
                    order,
                    fromStatus,
                    handlingStatus,
                    changedByAccountId,
                    changedByUsername,
                    changeEventId);
        }

        return true;
    }

    private void cancelAndRestoreStock(
            Order order,
            OrderStatusHistoryActorType changedByType,
            Long accountId,
            String username,
            String internalNote,
            LocalDateTime cancelledAt) {
        cancelAndRestoreStock(order, changedByType, accountId, username, internalNote, cancelledAt, false);
    }

    private void cancelAndRestoreStock(
            Order order,
            OrderStatusHistoryActorType changedByType,
            Long accountId,
            String username,
            String internalNote,
            LocalDateTime cancelledAt,
            boolean shippingStop) {

        OrderStatus fromStatus = order.getStatus();

        // 不正な状態なら、在庫を変更する前に例外になる
        if (shippingStop) {
            order.cancelStoppedShipment(cancelledAt);
        } else {
            order.cancel(cancelledAt);
        }

        orderStatusHistoryService.record(
                order,
                fromStatus,
                order.getStatus(),
                changedByType,
                accountId,
                username,
                internalNote);

        for (OrderItem item : order.getItems().stream().sorted(Comparator.comparing(OrderItem::getProductId)).toList()) {

            inventoryService.restoreForOrderCancellation(
                    item.getProductId(),
                    item.getQuantity(),
                    order.getId());
        }
    }

    private Order findOrderForUpdate(Long id) {

        return orderRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new OrderNotFoundException(id));
    }

    @Transactional(readOnly = true)
    public Order findOrderByIdAndUserId(
            Long orderId,
            Long userId) {

        Order order = orderRepository
                .findByIdAndUserIdWithItems(
                        orderId,
                        userId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));

        orderRepository
                .findByIdAndUserIdWithCharges(
                        orderId,
                        userId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));

        return order;
    }

    @Transactional
    public void cancelOrderForUserAfterPaymentCancellation(
            Long orderId,
            Long userId,
            String username) {

        Order order = orderRepository
                .findByIdAndUserIdForUpdate(
                        orderId,
                        userId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));

        if (!order.canCancel()) {
            throw new InvalidOrderStatusException(
                    "注文受付中の注文だけをキャンセルできます。");
        }

        cancelAndRestoreStock(
                order,
                OrderStatusHistoryActorType.USER,
                userId,
                username,
                null,
                LocalDateTime.now(clock));
    }

    @Transactional
    public boolean changeShippingAddressForUser(
            Long orderId,
            Long userId,
            String username,
            OrderShippingAddressForm form) {

        Order order = orderRepository
                .findByIdAndUserIdForUpdate(
                        orderId,
                        userId)
                .orElseThrow(() -> new OrderNotFoundException(
                        orderId));

        if (order.getStatus() != OrderStatus.ORDERED
                && order.getStatus() != OrderStatus.PAID) {

            throw new InvalidOrderStatusException(
                    "現在の注文状態では配送先を変更できません。");
        }

        orderPaymentGuard.requireNoOrderChange(order);
        orderModificationGuard.requireAllowed(order);

        String newShippingName = form.getShippingName().trim();
        String newShippingPostalCode = form.getShippingPostalCode().trim();
        String newShippingPrefecture = form.getShippingPrefecture().trim();
        String newShippingCity = form.getShippingCity().trim();
        String newShippingAddressLine = form.getShippingAddressLine().trim();
        String newShippingPhone = form.getShippingPhone().trim();

        boolean changed = !Objects.equals(
                order.getShippingName(),
                newShippingName)
                || !Objects.equals(
                        order.getShippingPostalCode(),
                        newShippingPostalCode)
                || !Objects.equals(
                        order.getShippingPrefecture(),
                        newShippingPrefecture)
                || !Objects.equals(
                        order.getShippingCity(),
                        newShippingCity)
                || !Objects.equals(
                        order.getShippingAddressLine(),
                        newShippingAddressLine)
                || !Objects.equals(
                        order.getShippingPhone(),
                        newShippingPhone);

        if (!changed) {
            return false;
        }

        orderShippingAddressHistoryService.record(
                order,
                OrderShippingAddressHistoryActorType.USER,
                userId,
                username,
                order.getShippingName(),
                order.getShippingPostalCode(),
                order.getShippingPrefecture(),
                order.getShippingCity(),
                order.getShippingAddressLine(),
                order.getShippingPhone(),
                newShippingName,
                newShippingPostalCode,
                newShippingPrefecture,
                newShippingCity,
                newShippingAddressLine,
                newShippingPhone);

        order.setShippingAddress(
                newShippingName,
                newShippingPostalCode,
                newShippingPrefecture,
                newShippingCity,
                newShippingAddressLine,
                newShippingPhone);

        return true;
    }

    @Transactional
    public void cancelOrderForPaymentFailure(
            Long orderId) {

        cancelOrderBeforeAcceptance(orderId, "カード与信失敗による注文キャンセル");
    }

    /** Feature142-A: the canceled Payment Flow of an order being closed as unpaid. */
    @Transactional
    public void cancelUnpaidOrder(Long orderId) {
        cancelOrderBeforeAcceptance(orderId, "決済未完了のため注文を終了");
    }

    private void cancelOrderBeforeAcceptance(Long orderId, String note) {

        Order order = findOrderForUpdate(orderId);

        if (order.getStatus() == OrderStatus.CANCELLED) {
            return;
        }

        LocalDateTime now = LocalDateTime.now(clock);

        cancelAndRestoreStock(
                order,
                OrderStatusHistoryActorType.SYSTEM,
                null,
                "SYSTEM",
                note,
                now);
    }

    // Feature136-C3: a prepared order (emergency shipping, including same-day shipping before the deadline, or the
    // warehouse export) is frozen (V98), so the customer is offered no change or cancellation.
    public boolean isWithinModificationPeriod(Order order) {
        return isShippingPreparationUnstarted(order) && order.isWithinModificationPeriod(
                LocalDateTime.now(clock));
    }

    public boolean canCancelByUser(Order order) {
        return isShippingPreparationUnstarted(order) && order.canCancelByUser(
                LocalDateTime.now(clock));
    }

    public boolean canChangeShippingAddress(Order order) {
        return isShippingPreparationUnstarted(order) && order.canChangeShippingAddress(
                LocalDateTime.now(clock));
    }

    /** Feature136-C3: shown to the customer instead of the change/cancel actions. */
    public boolean isFrozenForShippingPreparation(Order order) {
        return !isShippingPreparationUnstarted(order)
                && (order.getStatus() == OrderStatus.ORDERED || order.getStatus() == OrderStatus.PAID);
    }

    private static boolean isShippingPreparationUnstarted(Order order) {
        return order.getShippingPreparationStartedAt() == null;
    }

}
