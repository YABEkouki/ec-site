package com.example.ecsite.service.payment;

import com.example.ecsite.support.TestPostgres;
import com.example.ecsite.support.TestOrders;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import javax.sql.DataSource;

import com.example.ecsite.entity.*;
import com.example.ecsite.entity.Order;
import com.example.ecsite.exception.InvalidOrderStatusException;
import com.example.ecsite.payment.*;
import com.example.ecsite.repository.*;
import com.example.ecsite.service.OrderService;
import com.example.ecsite.service.pricing.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {"logging.level.root=WARN", "spring.jpa.show-sql=false"})
@ActiveProfiles("test")
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@com.example.ecsite.support.CaptureConnectionTest
@org.springframework.context.annotation.Import(com.example.ecsite.support.ShiftableClockConfiguration.class)
class OrderPaymentGuardPostgresTest {
    /** Feature157-E4b: card orders are accepted as in production; this database's clock is first moved so the
     * deadline is ten minutes ahead (AcceptedOrders.openFor), and past it where a test needs an expired order. */
    static PostgreSQLContainer POSTGRES;
    @DynamicPropertySource static void database(DynamicPropertyRegistry r) {
        POSTGRES = com.example.ecsite.support.ShiftableClockPostgres.register(r, "payment_guard", c -> c.withCommand("postgres", "-c", "lock_timeout=10000", "-c", "statement_timeout=15000"));
    }
    @org.junit.jupiter.api.AfterAll static void stopDatabase() { if (POSTGRES != null) POSTGRES.stop(); }
    @Autowired OrderService orderService;
    @Autowired PaymentAuthorizationStartService authorizationStart;
    @Autowired PaymentCaptureStartService captureStart;
    @Autowired PaymentCancellationStartService userCancelStart;
    @Autowired AdminPaymentCancellationService adminCancel;
    @Autowired PaymentCancellationService userCancel;
    @Autowired OrderRepository orders;
    @Autowired UserRepository users;
    @Autowired ProductRepository products;
    @Autowired CategoryRepository categories;
    @Autowired TaxCategoryRepository taxCategories;
    @Autowired PaymentRepository payments;
    @Autowired PaymentTransactionRepository transactions;
    @Autowired PlatformTransactionManager manager;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.context.ApplicationContext context;
    @Autowired DataSource dataSource;
    @MockitoBean PaymentGateway gateway;
    @MockitoBean OrderAmountCalculator calculator;
    ExecutorService workers;
    CountDownLatch entered, release;
    @BeforeEach void setup() {
        workers = Executors.newFixedThreadPool(2); entered = new CountDownLatch(1); release = new CountDownLatch(1);
    }
    @AfterEach void cleanup() throws Exception {
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
        release.countDown(); workers.shutdownNow(); assertThat(workers.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
    }
    @ParameterizedTest @EnumSource(value = PaymentTransactionType.class, names = {"AUTHORIZE", "CAPTURE", "CANCEL"})
    void pendingOperationRejectsManualShipping(PaymentTransactionType type) {
        Fixture f = pending(type);
        // Feature157-A: the application no longer makes a PAID order; V97 still reads PAID.
        tx(() -> { com.example.ecsite.support.TestOrders.markPaid(orders.findByIdForUpdate(f.orderId).orElseThrow()); return null; });
        Map<String,Object> before = state(f);
        // Feature136 (V97): pending payment work blocks the (emergency) preparation itself.
        assertThatThrownBy(() -> prepareManualShipment(f)).hasMessageContaining("Unresolved order change or payment work");
        assertThat(state(f)).isEqualTo(before);
    }
    @ParameterizedTest @EnumSource(value = PaymentTransactionType.class, names = {"AUTHORIZE", "CAPTURE", "CANCEL"})
    void pendingOperationRejectsDbOnlyCancellation(PaymentTransactionType type) {
        Fixture f = pending(type); Map<String,Object> before = state(f);
        assertThatThrownBy(() -> orderService.cancelOrder(f.orderId, 1L, "admin", null)).isInstanceOf(RuntimeException.class);
        assertThat(state(f)).isEqualTo(before);
    }
    @Test void decreasedContentWithoutEvidenceAllowsDecreasedCapture() {
        Fixture f = fixture(true); price(f, 1000);
        change(f);
        assertThat(jdbc.queryForMap("select total_amount, content_revision from orders where id=?", f.orderId))
                .containsEntry("total_amount",1000).containsEntry("content_revision",1);
        assertThat(jdbc.queryForList("select quantity from order_items where order_id=?", Integer.class, f.orderId)).containsExactly(1);
        PaymentCaptureStart start = preparedCapture(f);
        assertThat(start.amount()).isEqualTo(1000);
        assertThat(jdbc.queryForObject("select order_content_revision from payment_transactions where id=?", Integer.class,start.transactionId())).isEqualTo(1);
    }
    @Test void localAdminCancellationRestoresStockOnceWithoutGateway() {
        Fixture f = fixture(false);
        assertThat(adminCancel.cancel(f.orderId,1L,"admin","local").status()).isEqualTo(CancellationResultStatus.CANCELLED);
        assertThat(stock(f)).containsExactly(12,12);
        assertThat(number("order_status_histories",f)).isEqualTo(1);
        assertThat(number("stock_movements",f)).isEqualTo(2);
        assertThatThrownBy(() -> adminCancel.cancel(f.orderId,1L,"admin","again")).isInstanceOf(RuntimeException.class);
        assertThat(number("order_status_histories",f)).isEqualTo(1); verifyNoInteractions(gateway);
    }
    @ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void customerAndAdminCancellationKeepOriginalActorAndRestoreOnce(boolean adminFirst) throws Exception {
        Fixture f = fixture(true);
        when(gateway.cancelAuthorization(any())).thenAnswer(call -> {
            assertApiBoundary(f); entered.countDown(); await(release);
            return new CancellationResult(CancellationResultStatus.CANCELLED,f.providerId);
        });
        when(gateway.retrievePaymentFlow(f.providerId)).thenAnswer(call -> {
            assertApiBoundary(f); return new PaymentFlowState(f.providerId,PaymentFlowStatus.CANCELED,null,null);
        });
        Future<?> first = workers.submit(() -> {
            if(adminFirst) adminCancel.cancel(f.orderId,1L,"original-admin","original-note");
            else userCancel.cancelForUser(f.orderId,f.userId,"original-user");
        });
        await(entered);
        CancellationResult result = adminFirst ? userCancel.cancelForUser(f.orderId,f.userId,"other-user")
                : adminCancel.cancel(f.orderId,1L,"other-admin","other-note");
        assertThat(result.status()).isEqualTo(CancellationResultStatus.CANCELLED);
        release.countDown(); first.get(20,TimeUnit.SECONDS);
        assertThat(jdbc.queryForMap("select changed_by_type, changed_by_account_id, changed_by_username, internal_note from order_status_histories where order_id=?",f.orderId))
                .containsEntry("changed_by_type",adminFirst?"ADMIN":"USER")
                .containsEntry("changed_by_account_id",adminFirst?1L:f.userId)
                .containsEntry("changed_by_username",adminFirst?"original-admin":"original-user")
                .containsEntry("internal_note",adminFirst?"original-note":null);
        assertThat(stock(f)).containsExactly(12,12); assertThat(number("stock_movements",f)).isEqualTo(2);
        verify(gateway).cancelAuthorization(any()); verify(gateway).retrievePaymentFlow(f.providerId);
    }
    @Test void decreaseCommittedBeforePreparationIsSeenAfterTheOrderLockWait() throws Exception {
        Fixture f = fixture(true); price(f,1000); CompletableFuture<Integer> blocker = new CompletableFuture<>();
        when(calculator.calculate(any(),any(ChargeTaxSnapshot.class))).thenAnswer(call -> {
            blocker.complete(jdbc.queryForObject("select pg_backend_pid()",Integer.class));
            entered.countDown(); await(release); return amount(f,1000);
        });
        Future<?> changing = workers.submit(() -> change(f)); await(entered);
        Future<PaymentCaptureStart> starting = workers.submit(() -> preparedCapture(f));
        assertWait(blocker.get(20,TimeUnit.SECONDS)); release.countDown(); changing.get(20,TimeUnit.SECONDS);
        PaymentCaptureStart result = starting.get(20,TimeUnit.SECONDS);
        assertThat(result.amount()).isEqualTo(1000);
        assertThat(jdbc.queryForObject("select order_content_revision from payment_transactions where id=?",Integer.class,result.transactionId())).isEqualTo(1);
    }
    @Test void adminCancellationRechecksPaymentCreatedWhileWaitingForOrder() throws Exception {
        Fixture f = fixture(false); CompletableFuture<Integer> blocker = new CompletableFuture<>();
        Future<?> creating = workers.submit(() -> tx(() -> {
            Order o=orders.findByIdForUpdate(f.orderId).orElseThrow(); createAuthorized(o,f.providerId);
            blocker.complete(jdbc.queryForObject("select pg_backend_pid()",Integer.class)); awaitUnchecked(release); return null;
        }));
        int pid=blocker.get(20,TimeUnit.SECONDS);
        when(gateway.cancelAuthorization(any())).thenAnswer(call -> { assertApiBoundary(f); return new CancellationResult(CancellationResultStatus.CANCELLED,f.providerId); });
        Future<?> cancelling = workers.submit(() -> adminCancel.cancel(f.orderId,1L,"admin",null));
        assertWait(pid); release.countDown(); creating.get(20,TimeUnit.SECONDS); cancelling.get(20,TimeUnit.SECONDS);
        verify(gateway).cancelAuthorization(any()); assertThat(number("order_status_histories",f)).isEqualTo(1);
        assertThat(stock(f)).containsExactly(12,12);
    }
    @Test void capturePendingRejectsAdminCancellationWithoutChangingAnything() {
        Fixture f=pending(PaymentTransactionType.CAPTURE);Map<String,Object> before=state(f);
        assertThatThrownBy(() -> adminCancel.cancel(f.orderId,1L,"admin",null)).isInstanceOf(RuntimeException.class);
        assertThat(state(f)).isEqualTo(before);verifyNoInteractions(gateway);
    }

    private Fixture pending(PaymentTransactionType type) {
        Fixture f=fixture(type!=PaymentTransactionType.AUTHORIZE);
        switch(type) {
            case AUTHORIZE -> authorizationStart.start(f.orderId);
            // Keep an ORDERED + PENDING legacy fixture: guards must still reject its mutations.
            case CAPTURE -> tx(() -> { pendingCaptureUnderOrderLock(f); return null; });
            case CANCEL -> userCancelStart.start(f.orderId,f.userId,"user");
            default -> throw new AssertionError(type);
        }
        return f;
    }
    private PaymentCaptureStart preparedCapture(Fixture f) {
        // Preparation follows any completed item change, then the capture service starts a clean TX.
        prepareManualShipment(f);authenticateShipmentAdmin();
        try{return captureStart.start(f.orderId,1L,"admin",null);}
        finally{org.springframework.security.core.context.SecurityContextHolder.clearContext();}
    }
    private void pendingCaptureUnderOrderLock(Fixture f) {
        orders.findByIdForUpdate(f.orderId).orElseThrow();
        Payment payment=payments.findByOrderIdForUpdate(f.orderId).getFirst();
        transactions.saveAndFlush(new PaymentTransaction(payment,PaymentTransactionType.CAPTURE,
                payment.getAmount(),0,UUID.randomUUID().toString(),orders.findCurrentTimeInTokyo(),
                new PaymentTransactionInitiator(PaymentTransactionInitiatorType.ADMIN,1L,"admin",null)));
    }
    private void change(Fixture f) { com.example.ecsite.support.LegacyItemDecreaseFixture.decreaseContentOnly(context,f.orderId,f.userId,Map.of(f.itemIds.get(0),1,f.itemIds.get(1),0)); }
    private void price(Fixture f,int amount) { when(calculator.calculate(any(),any(ChargeTaxSnapshot.class))).thenReturn(amount(f,amount)); }
    private OrderAmount amount(Fixture f,int total) { return new OrderAmount(total,List.of(new OrderChargeAmount(OrderChargeType.SHIPPING,"shipping",0,f.taxId,"test","test",BigDecimal.ZERO,1)),0,0,total); }
    private List<Integer> stock(Fixture f) { return jdbc.queryForList("select stock from products where id in (?,?) order by id",Integer.class,f.productIds.get(0),f.productIds.get(1)); }
    private int number(String table,Fixture f) { return jdbc.queryForObject("select count(*) from "+table+" where order_id=?",Integer.class,f.orderId); }
    private Map<String,Object> state(Fixture f) {
        Map<String,Object> state=new LinkedHashMap<>();
        state.put("order",jdbc.queryForMap("select * from orders where id=?",f.orderId));
        state.put("items",jdbc.queryForList("select * from order_items where order_id=? order by id",f.orderId));
        state.put("products",jdbc.queryForList("select * from products where id in (?,?) order by id",f.productIds.get(0),f.productIds.get(1)));
        state.put("charges",jdbc.queryForList("select * from order_charges where order_id=? order by id",f.orderId));
        for(String table:List.of("order_content_change_histories","stock_movements","order_status_histories")) {
            state.put(table,jdbc.queryForList("select * from "+table+" where order_id=? order by id",f.orderId));
        }
        return state;
    }
    private void assertApiBoundary(Fixture f) {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(TransactionSynchronizationManager.hasResource(dataSource)).isFalse();
        tx(() -> { jdbc.execute("set local lock_timeout='2s'");orders.findByIdForUpdate(f.orderId).orElseThrow();return null; });
        assertThat(jdbc.queryForObject("select count(*) from payment_transactions t join payments p on p.id=t.payment_id where p.order_id=? and t.transaction_type='CANCEL'",Integer.class,f.orderId)).isEqualTo(1);
    }
    private void assertWait(int blocker) throws InterruptedException {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(System.nanoTime()<deadline) {
            var pids=jdbc.queryForList("select pid from pg_stat_activity where datname=current_database() and ?=any(pg_blocking_pids(pid))",Integer.class,blocker);
            if(!pids.isEmpty()) { assertThat(pids.getFirst()).isNotEqualTo(blocker);return; }
            new CountDownLatch(1).await(25,TimeUnit.MILLISECONDS);
        }
        fail("Expected independent DB connection waiting for Order lock");
    }
    private void authenticateShipmentAdmin() {
        var actor=new com.example.ecsite.security.AdminUserDetails(1L,"admin","password",true,
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN")));
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(actor,"password",actor.getAuthorities()));
    }
    private void prepareManualShipment(Fixture f) {
        // Feature157-E4b: an accepted deadline cannot move, so the database clock moves past it; a pre-V81 order's deadline is moved back.
        boolean legacy="LEGACY".equals(jdbc.queryForObject("select acceptance_mode from orders where id=?",String.class,f.orderId));
        LocalDateTime deadline=legacy?null:com.example.ecsite.support.AcceptedOrders.pastDeadline(POSTGRES,jdbc,f.orderId,java.time.Duration.ofMinutes(1));
        tx(() -> {
            Order order=orders.findByIdForUpdate(f.orderId).orElseThrow();
            if(legacy) {
                var now=LocalDateTime.now(); order.setOrderedAt(now.minusDays(2));
                org.springframework.test.util.ReflectionTestUtils.setField(order,"changeDeadlineAt",now.minusDays(1));
                com.example.ecsite.support.EmergencyShippingFixtures.begin(jdbc,order,com.example.ecsite.support.EmergencyShippingFixtures.PREPARER,now.minusHours(1));
            } else com.example.ecsite.support.EmergencyShippingFixtures.begin(jdbc,order,com.example.ecsite.support.EmergencyShippingFixtures.PREPARER,deadline);
            return null;
        });
    }
    private Fixture fixture(boolean authorized) {
        if(authorized) com.example.ecsite.support.AcceptedOrders.openFor(POSTGRES,jdbc,java.time.Duration.ofMinutes(10));
        return tx(() -> {
            String unique=UUID.randomUUID().toString();LocalDateTime now=orders.findCurrentTimeInTokyo();
            User u=new User();u.setUsername("f120-"+unique);u.setPassword("password");u.setEnabled(true);u.setCreatedAt(now);u.setUpdatedAt(now);users.saveAndFlush(u);
            Category c=categories.saveAndFlush(new Category("f120-"+unique));TaxCategory tax=taxCategories.findAll().getFirst();
            // Feature157-E4b: an order without a card payment can only be the pre-V81 shape (kept by decision 18.4-2).
            Order o=authorized?TestOrders.awaiting(u.getId(),3000,now):TestOrders.legacy(u.getId(),3000,now,now.plusDays(1));List<Long> productIds=new ArrayList<>();
            for(int price:List.of(1000,500)) {
                Product p=new Product();p.setName("fixture");p.setPrice(price);p.setStock(10);p.setCategory(c);p.setTaxCategory(tax);products.saveAndFlush(p);productIds.add(p.getId());
                o.addItem(new OrderItem(p.getId(),p.getName(),c.getId(),c.getName(),tax.getId(),tax.getCode(),tax.getName(),tax.getTaxRate(),price,2));
            }
            o.addCharge(new OrderCharge(OrderChargeType.SHIPPING,"shipping",0,tax.getId(),tax.getCode(),tax.getName(),tax.getTaxRate(),1));
            o.applyAmount(amount(new Fixture(null,null,null,null,null,tax.getId()),3000));
            orders.saveAndFlush(o);String provider="pfw_"+unique;
            if(authorized) createAuthorized(o,provider);
            return new Fixture(o.getId(),u.getId(),provider,productIds,o.getItems().stream().map(OrderItem::getId).toList(),tax.getId());
        });
    }
    private void createAuthorized(Order o,String provider) {
        LocalDateTime now=orders.findCurrentTimeInTokyo();Payment p=new Payment(o,PaymentProvider.PAYJP,PaymentMethod.CARD,3000,now);p.setProviderPaymentId(provider,now);p.markAuthorized(now);payments.saveAndFlush(p);
        // Feature147: checkout binds the authorization as the order's active payment at once.
        o.bindActivePayment(p);orders.saveAndFlush(o);
        PaymentTransaction t=new PaymentTransaction(p,PaymentTransactionType.AUTHORIZE,3000,0,UUID.randomUUID().toString(),now,
                PaymentTransactionPurpose.INITIAL_ORDER_AUTHORIZATION);t.markSucceeded(provider,now);transactions.saveAndFlush(t);
        // Feature157-E4b: production accepts the order with its successful initial authorization (a pre-V81 order is not accepted).
        if(o.isAwaitingAcceptance()) com.example.ecsite.support.AcceptedOrders.accept(context,o,p,t);
    }
    private <T>T tx(Supplier<T> action) { return new TransactionTemplate(manager).execute(s -> action.get()); }
    private static void await(CountDownLatch latch)throws InterruptedException { assertThat(latch.await(20,TimeUnit.SECONDS)).as("controlled interleaving").isTrue(); }
    private static void awaitUnchecked(CountDownLatch latch) { try { await(latch); }catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);} }
    private record Fixture(Long orderId,Long userId,String providerId,List<Long> productIds,List<Long> itemIds,Long taxId) {}
}
