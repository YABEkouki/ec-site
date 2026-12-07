package com.example.ecsite.service.payment;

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
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;

@SpringBootTest(properties = {"logging.level.root=WARN", "spring.jpa.show-sql=false"})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@com.example.ecsite.support.CaptureConnectionTest
@org.springframework.context.annotation.Import(com.example.ecsite.support.ShiftableClockConfiguration.class)
class PaymentResultApplicationPostgresTest {
    /** Feature157-E4b: card orders are accepted as in production; this database's clock is first moved so the
     * deadline is ten minutes ahead (AcceptedOrders.openFor), and past it where a test needs an expired order. */
    static org.testcontainers.postgresql.PostgreSQLContainer POSTGRES;
    @org.springframework.test.context.DynamicPropertySource static void database(org.springframework.test.context.DynamicPropertyRegistry r) {
        POSTGRES = com.example.ecsite.support.ShiftableClockPostgres.register(r, "result_application");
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
    @MockitoSpyBean com.example.ecsite.service.InventoryService inventory;
    @MockitoBean PaymentGateway gateway;
    @MockitoBean OrderAmountCalculator calculator;
    ExecutorService workers;
    CountDownLatch entered, release;
    @BeforeEach void setup() {
        workers = Executors.newFixedThreadPool(2); entered = new CountDownLatch(1); release = new CountDownLatch(1);
    }
    @AfterEach void cleanup() throws Exception {
        release.countDown(); workers.shutdownNow(); assertThat(workers.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
    }
    @Autowired PaymentReconciliationItemService reconciliation;
    @Autowired PaymentCaptureResultService captureResult;
    @Autowired PaymentAuthorizationResultService authResult;
    @Autowired PaymentCancellationResultService cancelResult;
    @Autowired AdminPaymentCancellationResultService adminCancelResult;
    @Autowired PaymentOperationSnapshotService snapshots;
    @Test void reconciliationGetRunsWithoutTransactionAndCanAcquireOrderLock() {
        Fixture f=fixture(true); PaymentCaptureStart start=beginCapture(f.orderId,1L,"admin",null);
        when(gateway.retrievePaymentFlow(f.providerId)).thenAnswer(inv -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(TransactionSynchronizationManager.hasResource(dataSource)).isFalse();
            tx(() -> { jdbc.execute("set local lock_timeout='2s'"); orders.findByIdForUpdate(f.orderId).orElseThrow(); return null; });
            return new PaymentFlowState(f.providerId,PaymentFlowStatus.SUCCEEDED,null,null);
        });
        reconciliation.reconcile(start.transactionId());
        assertThat(jdbc.queryForObject("select status from orders where id=?",String.class,f.orderId)).isEqualTo("SHIPPED");
    }
    @Test void captureRevisionMismatchPreservesCommittedShipmentAndHistory() {
        Fixture f=fixture(true); PaymentCaptureStart start=beginCapture(f.orderId,1L,"admin",null);
        // Feature136-B (V98): the revision of a prepared order is frozen.
        assertThatThrownBy(()->jdbc.update("update orders set content_revision=content_revision+1 where id=?",f.orderId))
            .hasMessageContaining("frozen once shipping preparation has started");
        captureResult.apply(start.snapshot(),new CaptureResult(CaptureResultStatus.CAPTURED,f.providerId,null,null));
        assertThat(jdbc.queryForObject("select status from orders where id=?",String.class,f.orderId)).isEqualTo("SHIPPED");
        assertThat(number("order_status_histories",f)).isEqualTo(1);
    }
    @ParameterizedTest @ValueSource(strings={"orderId","paymentId","transactionId","type","idempotencyKey","amount","orderContentRevision","providerPaymentId"})
    void captureRejectsMismatchedIdentityAndRequestValues(String field) {
        Fixture f=fixture(true), other=fixture(true);
        PaymentCaptureStart start=beginCapture(f.orderId,1L,"admin",null);
        PaymentCaptureStart otherStart=beginCapture(other.orderId,1L,"other",null);
        var original=start.snapshot();
        Object value=switch(field) {
            case "orderId" -> other.orderId;
            case "paymentId" -> otherStart.paymentId();
            case "transactionId" -> otherStart.transactionId();
            case "type" -> PaymentTransactionType.CANCEL;
            case "amount" -> original.amount()+1;
            case "orderContentRevision" -> original.orderContentRevision()+1;
            default -> "different";
        };
        var before=state(f); var otherBefore=state(other);
        assertThat(captureResult.apply(replace(original,field,value),captured(f))).isEqualTo(PaymentResultApplication.CONFLICT);
        assertThat(state(f)).isEqualTo(before);assertThat(state(other)).isEqualTo(otherBefore);
        assertThat(txnStatus(start.transactionId())).isEqualTo("PENDING");
    }
    @Test void missingTransactionIsRejectedWithoutSideEffects() {
        Fixture f=fixture(true);var start=beginCapture(f.orderId,1L,"admin",null);var before=state(f);
        assertThat(captureResult.apply(replace(start.snapshot(),"transactionId",Long.MAX_VALUE),captured(f))).isEqualTo(PaymentResultApplication.CONFLICT);
        assertThat(state(f)).isEqualTo(before);
    }
    @Test void sameCaptureResultShipsOnlyOnce() {
        Fixture f=fixture(true);var start=beginCapture(f.orderId,1L,"saved-admin","memo");
        assertThat(captureResult.apply(start.snapshot(),captured(f))).isEqualTo(PaymentResultApplication.APPLIED);
        var after=state(f);
        assertThat(captureResult.apply(start.snapshot(),captured(f))).isEqualTo(PaymentResultApplication.ALREADY_APPLIED);
        assertThat(state(f)).isEqualTo(after);assertThat(number("order_status_histories",f)).isEqualTo(1);
        assertThat(number("stock_movements",f)).isZero();assertThat(stock(f)).containsExactly(10,10);
    }
    @Test void captureAmountMismatchDoesNotShip() {
        Fixture f=fixture(true);var start=beginCapture(f.orderId,1L,"admin",null);
        // Feature136-B (V98): the shipped (prepared) order's amount can no longer drift from the capture snapshot;
        // snapshot-side mismatches stay covered by captureRejectsMismatchedIdentityAndRequestValues.
        var before=state(f);
        assertThatThrownBy(()->jdbc.update("update orders set total_amount=total_amount-1 where id=?",f.orderId)).hasMessageContaining("frozen once shipping preparation has started");
        assertThat(state(f)).isEqualTo(before);
        assertThat(captureResult.apply(start.snapshot(),captured(f))).isEqualTo(PaymentResultApplication.APPLIED);
    }
    @Test void decreasedCaptureUsesCaptureRevisionAndAmount() {
        Fixture f=fixture(true); price(f,1000);change(f);var start=beginCapture(f.orderId,1L,"admin",null);
        assertThat(start.snapshot().amount()).isEqualTo(1000);assertThat(start.snapshot().orderContentRevision()).isEqualTo(1);
        assertThat(captureResult.apply(start.snapshot(),captured(f))).isEqualTo(PaymentResultApplication.APPLIED);
        assertThat(jdbc.queryForObject("select status from orders where id=?",String.class,f.orderId)).isEqualTo("SHIPPED");
    }
    @Test void sameUserCancelRestoresStockAndRecordsSavedActorOnlyOnce() {
        Fixture f=fixture(true);var start=userCancelStart.start(f.orderId,f.userId,"saved-user");
        var result=new CancellationResult(CancellationResultStatus.CANCELLED,f.providerId);
        assertThat(cancelResult.apply(start.snapshot(),result)).isEqualTo(PaymentResultApplication.APPLIED);var after=state(f);
        assertThat(cancelResult.apply(start.snapshot(),result)).isEqualTo(PaymentResultApplication.ALREADY_APPLIED);
        assertThat(state(f)).isEqualTo(after);assertThat(stock(f)).containsExactly(12,12);
        assertThat(number("order_status_histories",f)).isEqualTo(1);assertThat(number("stock_movements",f)).isEqualTo(2);
        assertThat(jdbc.queryForObject("select changed_by_username from order_status_histories where order_id=?",String.class,f.orderId)).isEqualTo("saved-user");
    }
    @Test void cancellationRejectsProviderConflictAndPreservesPending() {
        Fixture f=fixture(true);var start=userCancelStart.start(f.orderId,f.userId,"user");var before=state(f);
        assertThat(cancelResult.apply(start.snapshot(),new CancellationResult(CancellationResultStatus.CANCELLED,"different")))
                .isEqualTo(PaymentResultApplication.CONFLICT);
        assertThat(state(f)).isEqualTo(before);assertThat(txnStatus(start.transactionId())).isEqualTo("PENDING");
    }
    @ParameterizedTest @EnumSource(value=AuthorizationResultStatus.class,names={"AUTHORIZED","FAILED"})
    void authorizationTerminalResultIsAppliedExactlyOnce(AuthorizationResultStatus status) {
        Fixture f=fixture(false);var start=authorizationStart.start(f.orderId);
        assertThat(authResult.setProviderPaymentId(start.snapshot(),f.providerId)).isEqualTo(PaymentResultApplication.APPLIED);
        var snapshot=snapshots.find(start.transactionId()).orElseThrow();
        var result=new AuthorizationResult(status,null,"code","message");
        assertThat(authResult.apply(snapshot,result)).isEqualTo(PaymentResultApplication.APPLIED);var after=state(f);
        assertThat(authResult.apply(snapshot,result)).isEqualTo(PaymentResultApplication.ALREADY_APPLIED);
        assertThat(state(f)).isEqualTo(after);
        assertThat(number("order_status_histories",f)).isEqualTo(status==AuthorizationResultStatus.FAILED?1:0);
        assertThat(number("stock_movements",f)).isEqualTo(status==AuthorizationResultStatus.FAILED?2:0);
    }
    @Test void authorizedResultRecordsTheProviderExpiryOnce() {
        Fixture f=fixture(false);var start=authorizationStart.start(f.orderId);
        assertThat(authResult.setProviderPaymentId(start.snapshot(),f.providerId)).isEqualTo(PaymentResultApplication.APPLIED);
        var snapshot=snapshots.find(start.transactionId()).orElseThrow();
        // the database clock of this class moves forward, so the provider expiry follows it, not the real clock
        var expiry=jdbc.queryForObject("select clock_timestamp()",java.time.OffsetDateTime.class).toInstant()
                .plus(java.time.Duration.ofDays(7)).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        var result=new AuthorizationResult(AuthorizationResultStatus.AUTHORIZED,f.providerId,null,null,expiry);
        assertThat(authResult.apply(snapshot,result)).isEqualTo(PaymentResultApplication.APPLIED);
        var row=jdbc.queryForMap("select source,expires_at from payment_authorization_expiries where payment_id=?",start.paymentId());
        assertThat(row).containsEntry("source","PROVIDER");
        assertThat(((java.sql.Timestamp)row.get("expires_at")).toLocalDateTime())
                .isEqualTo(java.time.LocalDateTime.ofInstant(expiry,java.time.ZoneId.of("Asia/Tokyo")));
        assertThat(authResult.apply(snapshot,result)).isEqualTo(PaymentResultApplication.ALREADY_APPLIED);
        assertThat(jdbc.queryForObject("select count(*) from payment_authorization_expiries where payment_id=?",Integer.class,start.paymentId())).isEqualTo(1);
    }
    @Test void providerIdAssignmentIsIdempotentAndRejectsDifferentId() {
        Fixture f=fixture(false);var start=authorizationStart.start(f.orderId);
        assertThat(authResult.setProviderPaymentId(start.snapshot(),f.providerId)).isEqualTo(PaymentResultApplication.APPLIED);
        assertThat(authResult.setProviderPaymentId(start.snapshot(),f.providerId)).isEqualTo(PaymentResultApplication.ALREADY_APPLIED);
        assertThat(authResult.setProviderPaymentId(start.snapshot(),"different")).isEqualTo(PaymentResultApplication.CONFLICT);
        assertThat(jdbc.queryForObject("select provider_payment_id from payments where id=?",String.class,start.paymentId())).isEqualTo(f.providerId);
        assertThatThrownBy(()->authResult.setProviderPaymentId(start.snapshot()," ")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void failedCaptureCannotCreateNewPendingOperationOrAcceptLateSuccess() {
        Fixture f=fixture(true);var old=beginCapture(f.orderId,1L,"old",null);
        assertThat(captureResult.apply(old.snapshot(),new CaptureResult(CaptureResultStatus.FAILED,f.providerId,"failed","failed"))).isEqualTo(PaymentResultApplication.APPLIED);
        var before=state(f);
        assertThatThrownBy(() -> beginCapture(f.orderId,2L,"new",null)).isInstanceOf(IllegalStateException.class);
        assertThat(captureResult.apply(old.snapshot(),captured(f))).isEqualTo(PaymentResultApplication.CONFLICT);
        assertThat(state(f)).isEqualTo(before);assertThat(txnStatus(old.transactionId())).isEqualTo("FAILED");
    }
    @Test void completedCaptureFailureRequiresRecoveryAndNeverCreatesAnotherOperation() {
        Fixture f=fixture(true);var old=beginCapture(f.orderId,1L,"old",null);
        var failure=new CaptureResult(CaptureResultStatus.FAILED,f.providerId,"failed","failed");captureResult.apply(old.snapshot(),failure);
        var before=state(f);assertThatThrownBy(() -> beginCapture(f.orderId,2L,"new",null)).isInstanceOf(IllegalStateException.class);
        assertThat(captureResult.apply(old.snapshot(),failure)).isEqualTo(PaymentResultApplication.CONFLICT);assertThat(state(f)).isEqualTo(before);
    }
    @Test void resultRollbackAndRetryAreAtomic() {
        Fixture f=fixture(true);var start=beginCapture(f.orderId,1L,"admin",null);var before=state(f);
        assertThatThrownBy(()->tx(()->{captureResult.apply(start.snapshot(),captured(f));throw new IllegalStateException("rollback");}))
                .isInstanceOf(IllegalStateException.class);
        assertThat(state(f)).isEqualTo(before);assertThat(txnStatus(start.transactionId())).isEqualTo("PENDING");
        assertThat(captureResult.apply(start.snapshot(),captured(f))).isEqualTo(PaymentResultApplication.APPLIED);
        assertThat(number("order_status_histories",f)).isEqualTo(1);
    }
    @Test void reconciliationWaitDoesNotApplyOldRevision() throws Exception {
        Fixture f=fixture(true);var start=beginCapture(f.orderId,1L,"admin",null);
        when(gateway.retrievePaymentFlow(f.providerId)).thenAnswer(inv->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();entered.countDown();await(release);
            return new PaymentFlowState(f.providerId,PaymentFlowStatus.SUCCEEDED,null,null);
        });
        Future<?> work=workers.submit(()->reconciliation.reconcile(start.transactionId()));await(entered);
        // Feature136-B (V98): a concurrent revision change of the prepared order is refused, so the result applies.
        assertThatThrownBy(()->tx(()->{jdbc.update("update orders set content_revision=content_revision+1 where id=?",f.orderId);return null;}))
            .hasMessageContaining("frozen once shipping preparation has started");
        release.countDown();assertThat(work.get(20,TimeUnit.SECONDS)).isEqualTo(PaymentSynchronizationOutcome.APPLIED);
    }
    @Test void duplicateResultsOnIndependentConnectionsSerializeAtOrderLock() throws Exception {
        Fixture f=fixture(true);var start=beginCapture(f.orderId,1L,"admin",null);
        Future<?> first=workers.submit(()->tx(()->{orders.findByIdForUpdate(f.orderId).orElseThrow();entered.countDown();awaitUnchecked(release);return captureResult.apply(start.snapshot(),captured(f));}));
        await(entered);
        Future<PaymentResultApplication> second=workers.submit(()->captureResult.apply(start.snapshot(),captured(f)));
        // The second connection must wait on the same order, while the first holds it.
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);boolean waiting=false;
        while(System.nanoTime()<deadline) {
            if(jdbc.queryForObject("select count(*) from pg_stat_activity where datname=current_database() and cardinality(pg_blocking_pids(pid))>0",Integer.class)>0){waiting=true;break;}
            new CountDownLatch(1).await(25,TimeUnit.MILLISECONDS);
        }
        assertThat(waiting).isTrue();release.countDown();first.get(20,TimeUnit.SECONDS);
        assertThat(second.get(20,TimeUnit.SECONDS)).isEqualTo(PaymentResultApplication.ALREADY_APPLIED);
        assertThat(number("order_status_histories",f)).isEqualTo(1);
    }
    @ParameterizedTest @EnumSource(value=PaymentTransactionType.class,names={"AUTHORIZE","CAPTURE","CANCEL"})
    void reconciliationNormalPathsCommitInFreshResultTransaction(PaymentTransactionType type) {
        Fixture f=fixture(type!=PaymentTransactionType.AUTHORIZE);Long id;
        if(type==PaymentTransactionType.AUTHORIZE){var start=authorizationStart.start(f.orderId);authResult.setProviderPaymentId(start.snapshot(),f.providerId);id=start.transactionId();}
        else if(type==PaymentTransactionType.CAPTURE)id=beginCapture(f.orderId,1L,"admin",null).transactionId();
        else id=userCancelStart.start(f.orderId,f.userId,"user").transactionId();
        when(gateway.retrieveAuthorization(f.providerId)).thenAnswer(inv->{assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();return new AuthorizationRecovery(new AuthorizationResult(AuthorizationResultStatus.AUTHORIZED,null,null,null),null);});
        when(gateway.retrievePaymentFlow(f.providerId)).thenAnswer(inv->{assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();return new PaymentFlowState(f.providerId,type==PaymentTransactionType.CAPTURE?PaymentFlowStatus.SUCCEEDED:PaymentFlowStatus.CANCELED,null,null);});
        reconciliation.reconcile(id);assertThat(txnStatus(id)).isEqualTo("SUCCEEDED");
    }
    @Test void sameProviderIdDoesNotAcceptObsoleteAuthorizationSnapshot() {
        Fixture f=fixture(false);var start=authorizationStart.start(f.orderId);
        authResult.setProviderPaymentId(start.snapshot(),f.providerId);
        jdbc.update("update orders set content_revision=content_revision+1 where id=?",f.orderId);
        assertThat(authResult.setProviderPaymentId(start.snapshot(),f.providerId)).isEqualTo(PaymentResultApplication.IGNORED_STALE);
    }
    @ParameterizedTest @ValueSource(strings={"provider","key","amount"})
    void immutableRequestRejectsIdentityChangesWhileReconciliationGets(String changed) {
        Fixture f=fixture(true);var start=beginCapture(f.orderId,1L,"admin",null);
        when(gateway.retrievePaymentFlow(f.providerId)).thenAnswer(inv->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThatThrownBy(()->tx(()->{
                if(changed.equals("provider"))jdbc.update("update payments set provider_payment_id=? where id=?","changed_"+f.providerId,start.paymentId());
                else if(changed.equals("key"))jdbc.update("update payment_transactions set idempotency_key=? where id=?",UUID.randomUUID().toString(),start.transactionId());
                else jdbc.update("update payment_transactions set amount=amount+1 where id=?",start.transactionId());
                return null;
            })).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            return new PaymentFlowState(f.providerId,PaymentFlowStatus.SUCCEEDED,null,null);
        });
        assertThat(reconciliation.reconcile(start.transactionId())).isEqualTo(PaymentSynchronizationOutcome.APPLIED);
        assertThat(jdbc.queryForObject("select status from orders where id=?",String.class,f.orderId)).isEqualTo("SHIPPED");
        assertThat(txnStatus(start.transactionId())).isEqualTo("SUCCEEDED");assertThat(number("order_status_histories",f)).isEqualTo(1);
    }
    @Test void failedShippedCaptureCannotBeCancelledOrHaveInventoryRestored() {
        Fixture f=fixture(true);var old=beginCapture(f.orderId,1L,"admin",null);
        captureResult.apply(old.snapshot(),new CaptureResult(CaptureResultStatus.FAILED,f.providerId,"failed","failed"));var before=state(f);
        assertThatThrownBy(() -> userCancelStart.start(f.orderId,f.userId,"user")).isInstanceOf(com.example.ecsite.exception.InvalidOrderStatusException.class);
        assertThat(captureResult.apply(old.snapshot(),captured(f))).isEqualTo(PaymentResultApplication.CONFLICT);
        assertThat(state(f)).isEqualTo(before);assertThat(number("stock_movements",f)).isZero();assertThat(stock(f)).containsExactly(10,10);
    }
    @Test void reconciliationRejectsOuterTransactionBeforeGet() {
        Fixture f=fixture(true);var start=beginCapture(f.orderId,1L,"admin",null);
        assertThatThrownBy(()->tx(()->{reconciliation.reconcile(start.transactionId());return null;}))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        verifyNoInteractions(gateway);
    }
    @Test void reconciliationResultRollbackRestoresAllSideEffectsAndRetryCommits() {
        Fixture f=fixture(true);var start=userCancelStart.start(f.orderId,f.userId,"saved-user");var before=state(f);
        when(gateway.retrievePaymentFlow(f.providerId)).thenAnswer(inv->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return new PaymentFlowState(f.providerId,PaymentFlowStatus.CANCELED,null,null);
        });
        doAnswer(inv->{inv.callRealMethod();throw new IllegalStateException("injected after stock write");})
                .when(inventory).restoreForOrderCancellation(anyLong(),anyInt(),eq(f.orderId));
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThatThrownBy(()->reconciliation.reconcile(start.transactionId())).isInstanceOf(IllegalStateException.class);
        assertThat(state(f)).isEqualTo(before);assertThat(txnStatus(start.transactionId())).isEqualTo("PENDING");
        doCallRealMethod().when(inventory).restoreForOrderCancellation(anyLong(),anyInt(),eq(f.orderId));
        reconciliation.reconcile(start.transactionId());
        assertThat(txnStatus(start.transactionId())).isEqualTo("SUCCEEDED");assertThat(number("order_status_histories",f)).isEqualTo(1);
        assertThat(number("stock_movements",f)).isEqualTo(2);assertThat(stock(f)).containsExactly(12,12);
        verify(gateway,times(2)).retrievePaymentFlow(f.providerId);verify(gateway,never()).cancelAuthorization(any());
    }
    @ParameterizedTest @ValueSource(strings={"paymentId","transactionId","idempotencyKey","amount","purpose"})
    void obsoleteAuthorizationStillRejectsInvalidIdentity(String field) {
        Fixture f=fixture(false);var start=authorizationStart.start(f.orderId);
        authResult.setProviderPaymentId(start.snapshot(),f.providerId);
        jdbc.update("update orders set content_revision=content_revision+1 where id=?",f.orderId);
        Object value=switch(field) {
            case "paymentId", "transactionId" -> Long.MAX_VALUE;
            case "amount" -> start.snapshot().amount()+1;
            case "purpose" -> PaymentTransactionPurpose.ORDER_CHANGE_AUTHORIZATION;
            default -> "wrong-key";
        };
        var before=state(f);
        assertThat(authResult.setProviderPaymentId(replace(start.snapshot(),field,value),f.providerId))
                .isEqualTo(PaymentResultApplication.CONFLICT);
        assertThat(state(f)).isEqualTo(before);
    }
    @ParameterizedTest @ValueSource(strings={"purpose","providerPaymentId","amount","orderContentRevision"})
    void terminalCancellationStillRejectsInvalidIdentity(String field) {
        Fixture f=fixture(true);var start=userCancelStart.start(f.orderId,f.userId,"user");
        tx(()->{transactions.findById(start.transactionId()).orElseThrow().markFailed(null,"failed","failed",LocalDateTime.now());return null;});
        Object value=switch(field) {
            case "purpose" -> PaymentTransactionPurpose.ORDER_CHANGE_OLD_AUTH_CANCEL;
            case "amount" -> start.snapshot().amount()+1;
            case "orderContentRevision" -> start.snapshot().orderContentRevision()+1;
            default -> "wrong-flow";
        };
        var before=state(f);
        assertThat(cancelResult.apply(replace(start.snapshot(),field,value),new CancellationResult(CancellationResultStatus.CANCELLED,f.providerId)))
                .isEqualTo(PaymentResultApplication.CONFLICT);
        assertThat(state(f)).isEqualTo(before);
    }
    @Test void terminalAuthorizationRejectsDifferentResultFlow() {
        Fixture f=fixture(false);var start=authorizationStart.start(f.orderId);
        authResult.setProviderPaymentId(start.snapshot(),f.providerId);
        var snapshot=snapshots.find(start.transactionId()).orElseThrow();
        assertThat(authResult.apply(snapshot,new AuthorizationResult(AuthorizationResultStatus.AUTHORIZED,f.providerId,null,null)))
                .isEqualTo(PaymentResultApplication.APPLIED);
        var before=state(f);
        assertThat(authResult.apply(snapshot,new AuthorizationResult(AuthorizationResultStatus.AUTHORIZED,"different-flow",null,null)))
                .isEqualTo(PaymentResultApplication.CONFLICT);
        assertThat(state(f)).isEqualTo(before);
    }
    @Test void oldCancellationWithContradictoryAuthorizationRemainsConflict() {
        Fixture f=fixture(true);var start=userCancelStart.start(f.orderId,f.userId,"user");
        tx(()->{transactions.findById(start.transactionId()).orElseThrow().markFailed(null,"failed","failed",LocalDateTime.now());return null;});
        jdbc.update("update payment_transactions set provider_transaction_id='wrong-flow' where payment_id=? and transaction_type='AUTHORIZE'",start.paymentId());
        var before=state(f);
        assertThat(cancelResult.apply(start.snapshot(),new CancellationResult(CancellationResultStatus.CANCELLED,f.providerId)))
                .isEqualTo(PaymentResultApplication.CONFLICT);
        assertThat(state(f)).isEqualTo(before);
    }
    @Test void oldCancelResultDoesNotOverwriteCurrentCapture() {
        Fixture f=fixture(true);var old=userCancelStart.start(f.orderId,f.userId,"old");
        tx(()->{transactions.findById(old.transactionId()).orElseThrow().markFailed(null,"failed","failed",LocalDateTime.now());return null;});
        var current=beginCapture(f.orderId,1L,"admin",null);
        assertThat(cancelResult.apply(old.snapshot(),new CancellationResult(CancellationResultStatus.CANCELLED,f.providerId)))
                .isEqualTo(PaymentResultApplication.IGNORED_STALE);
        assertThat(captureResult.apply(current.snapshot(),captured(f))).isEqualTo(PaymentResultApplication.APPLIED);
        assertThat(number("order_status_histories",f)).isEqualTo(1);assertThat(number("stock_movements",f)).isZero();
    }

    private PaymentCaptureStart beginCapture(Long id,Long actorId,String name,String note) {
        tx(() -> {var order=orders.findByIdForUpdate(id).orElseThrow();
            if(order.getStatus()==OrderStatus.ORDERED && order.getShippingPreparationStartedAt()==null)
                com.example.ecsite.support.EmergencyShippingFixtures.begin(jdbc,order,com.example.ecsite.support.EmergencyShippingFixtures.PREPARER,orders.findCurrentTimeInTokyo());return null;});
        var actor=new com.example.ecsite.security.AdminUserDetails(actorId,name,"password",true,java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN")));
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(actor,"",actor.getAuthorities()));
        try{return captureStart.start(id,actorId,name,note);}finally{org.springframework.security.core.context.SecurityContextHolder.clearContext();}
    }

    private CaptureResult captured(Fixture f){return new CaptureResult(CaptureResultStatus.CAPTURED,f.providerId,null,null);}
    private String txnStatus(Long id){return jdbc.queryForObject("select status from payment_transactions where id=?",String.class,id);}
    private PaymentOperationSnapshot replace(PaymentOperationSnapshot original,String field,Object value) {
        try {
            var fields=PaymentOperationSnapshot.class.getRecordComponents();Object[] values=new Object[fields.length];Class<?>[] types=new Class<?>[fields.length];
            for(int i=0;i<fields.length;i++){types[i]=fields[i].getType();values[i]=fields[i].getName().equals(field)?value:fields[i].getAccessor().invoke(original);}
            return PaymentOperationSnapshot.class.getDeclaredConstructor(types).newInstance(values);
        }catch(ReflectiveOperationException e){throw new AssertionError(e);}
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
        // Feature157-E4b: production accepts the order with its successful initial authorization.
        com.example.ecsite.support.AcceptedOrders.accept(context,o,p,t);
    }
    private <T>T tx(Supplier<T> action) { return new TransactionTemplate(manager).execute(s -> action.get()); }
    private static void await(CountDownLatch latch)throws InterruptedException { assertThat(latch.await(20,TimeUnit.SECONDS)).as("controlled interleaving").isTrue(); }
    private static void awaitUnchecked(CountDownLatch latch) { try { await(latch); }catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);} }
    private record Fixture(Long orderId,Long userId,String providerId,List<Long> productIds,List<Long> itemIds,Long taxId) {}
}
