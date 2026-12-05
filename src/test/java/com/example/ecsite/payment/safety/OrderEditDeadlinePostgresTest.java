package com.example.ecsite.payment.safety;

import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.example.ecsite.payment.*;
import com.example.ecsite.payment.orderchange.OrderChangeFinancialRequestStore;
import com.example.ecsite.service.order.evidence.*;
import com.example.ecsite.service.orderchange.*;
import com.example.ecsite.support.CaptureConnectionTest;
import com.example.ecsite.support.ShiftableClockPostgres;
import static com.example.ecsite.service.order.evidence.OrderEditCandidate.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/**
 * Feature154-D1: the 14:04 switch cutoff and the 14:05 final decision (Feature128 A-2, V83) for owned order edits
 * (Feature125), through the real database guards. An owned change keeps its 14:00 deadline two days ahead and the
 * deadline cannot be moved (V71), so this class runs on its own PostgreSQL whose server clock is moved forward
 * (ShiftableClockPostgres) instead of disabling a trigger or forging a decision. The clock only moves forward,
 * and every fixture takes its deadline from the current database day.
 */
@SpringBootTest(properties={"logging.level.root=WARN","spring.jpa.show-sql=false","logging.level.org.springframework=WARN","logging.level.org.hibernate=WARN"})
@CaptureConnectionTest
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
class OrderEditDeadlinePostgresTest {
    static PostgreSQLContainer database;
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties){
        // The owned-edit database functions accept only this name and commit timestamp tracking (V71, V76).
        database=ShiftableClockPostgres.start(c->c.withDatabaseName("isolated_f125_admission_"+UUID.randomUUID().toString().replace("-",""))
            .withUsername("admission_test").withPassword(UUID.randomUUID().toString())
            .withCommand("postgres","-c","track_commit_timestamp=on","-c","synchronous_commit=on","-c","fsync=on"));
        properties.add("spring.datasource.url",database::getJdbcUrl);
        properties.add("spring.datasource.username",database::getUsername);
        properties.add("spring.datasource.password",database::getPassword);
        properties.add("spring.flyway.url",database::getJdbcUrl);
        properties.add("spring.flyway.user",database::getUsername);
        properties.add("spring.flyway.password",database::getPassword);
    }
    @AfterAll static void stop(){if(database!=null)database.stop();}

    @Autowired Environment environment;
    @Autowired JdbcTemplate applicationJdbc;
    @Autowired OrderReauthorizationService finance;
    @Autowired OrderReauthorizationTransactions financeTransactions;
    @Autowired OrderChangeFinancialRequestStore requestStore;
    @Autowired org.springframework.transaction.PlatformTransactionManager manager;
    @Autowired OrderChangeFinalDecisionService decisions;
    @Autowired com.example.ecsite.service.warehouse.WarehouseExportService warehouse;
    @Autowired com.example.ecsite.service.warehouse.WarehouseExportBatchStore batches;
    @MockitoBean PaymentGateway gateway;
    /** The owned-edit fixtures, transport and assertions of the shared-database integration test, on this database. */
    OrderEditReauthorizationIntegrationTest it;
    JdbcTemplate jdbc;

    TestInfo info;
    @BeforeEach void fixtures(TestInfo info){this.info=info;
        it=new OrderEditReauthorizationIntegrationTest();
        it.environment=environment;it.applicationJdbc=applicationJdbc;it.finance=finance;it.financeTransactions=financeTransactions;
        it.requestStore=requestStore;it.manager=manager;it.gateway=gateway;
        it.fixtureDatabase(info);jdbc=it.db.jdbc;
    }
    @AfterEach void stopRuntime(){it.stopRuntime();}

    // ---- clock ----

    java.time.LocalDateTime dbNow(){return jdbc.queryForObject("select timezone('Asia/Tokyo',clock_timestamp())",java.time.LocalDateTime.class);}
    /** Moves the database clock to {@code seconds} after the order's change deadline (14:00 two days ahead). */
    void atDeadlinePlus(OrderEditAdmissionServicePostgresTest.Fixture f,int seconds){
        var target=jdbc.queryForObject("select change_deadline_at+make_interval(secs=>?) from orders where id=?",java.time.LocalDateTime.class,seconds,f.order());
        var now=dbNow();
        assertThat(target).as("the database clock never moves back").isAfter(now);
        ShiftableClockPostgres.advance(database,Duration.between(now,target));
        assertThat(dbNow()).isAfterOrEqualTo(target).isBefore(target.plusSeconds(30));
    }

    // ---- owned change fixtures ----

    /** An accepted owned reauthorization whose new authorization has not completed (PAY.JP still processing). */
    UUID authorizationIncomplete(OrderEditAdmissionServicePostgresTest.Fixture f){
        long added=it.helper().product(f,7000);
        UUID id=it.accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);transport(f);it.newStatus="processing";
        assertThat(it.service().execute(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);it.assertHeld(id);
        assertThat(it.operation).isNotNull();
        return id;
    }
    /** The shared transport, with the old authorization observed at the (moved) database time it is checked against. */
    void transport(OrderEditAdmissionServicePostgresTest.Fixture f){
        // Earlier tests leave their changes on this database (same runtime lineage), and the moved clock makes them
        // due too; their flows are unreadable here, so a scheduler pass cannot act on them.
        it.mockTransport(f);it.foreignFlowsUnreadable=true;
        doAnswer(call->com.example.ecsite.payment.payjp.MockOrderAuthorizationTransport.observe(
            call.getArgument(0),ShiftableClockPostgres.clock(database),System::nanoTime)).when(gateway).observeOrderAuthorization(any());
    }
    /** An owned reauthorization whose switch was decided (old authorization cancel sent) but whose cancel result is unknown. */
    UUID switchDecidedCancelUnknown(OrderEditAdmissionServicePostgresTest.Fixture f){
        long added=it.helper().product(f,7000);
        UUID id=it.accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);transport(f);it.oldCancelMode="unknown";
        assertThat(it.service().execute(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);
        assertThat(jdbc.queryForObject("select switch_decided_at is not null from order_change_operations where id=?",Boolean.class,it.operation)).isTrue();
        it.assertOriginalContent(f);it.assertHeld(id);
        return id;
    }
    /** A scheduler pass that sends nothing and reads none of this test's authorizations. */
    void assertQuietPass(OrderEditNotAdoptedReconciliationService reconciliation){
        clearInvocations(gateway);reconciliation.reconcileDue(100);
        verify(gateway,never()).sendOrderChangeRequest(any());verify(gateway,never()).observeOrderAuthorization(any());
        verify(gateway,never()).observeOrderChangeFlow(it.oldFlow);verify(gateway,never()).observeOrderChangeFlow(it.newFlow);
    }
    Map<String,Object> decision(UUID op){return jdbc.queryForMap("select * from order_change_final_decisions where operation_id=?",op);}
    int decisionCount(UUID op){return jdbc.queryForObject("select count(*) from order_change_final_decisions where operation_id=?",Integer.class,op);}
    Map<String,Object> notification(String type,UUID op){
        return jdbc.queryForMap("select order_id,status,payload->>'shippingDisposition' disposition,payload->>'reasonCode' reason from customer_order_notifications where event_type=? and source_key=?",type,op.toString());
    }
    List<String> notificationTypes(OrderEditAdmissionServicePostgresTest.Fixture f){
        return jdbc.queryForList("select event_type from customer_order_notifications where order_id=? and event_type<>'ORDER_ACCEPTED' order by id",String.class,f.order());
    }
    void assertDeadlineRejected(ThrowingCallable body){
        assertThatThrownBy(body).satisfies(e->assertThat(OrderChangeFinancialRequestStore.isDeadlineViolation(e)).as("SQLSTATE EC128: %s",e).isTrue());
    }
    interface ThrowingCallable extends org.assertj.core.api.ThrowableAssert.ThrowingCallable {}

    // ---- 14:05 final decision ----

    @Test void incompleteAuthorizationIsNotAdoptedAt1405AndALateSuccessIsCancelledAndClosed(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);UUID id=authorizationIncomplete(f);UUID op=it.operation;
        atDeadlinePlus(f,270);
        assertThat(financeTransactions.finalizeAtDeadline(f.order(),op)).isEqualTo(OrderReauthorizationTransactions.FinalDecisionResult.NOT_DUE);
        atDeadlinePlus(f,330);

        assertThat(decisions.finalizeDue(1000)).isPositive();
        assertThat(financeTransactions.finalizeAtDeadline(f.order(),op)).isEqualTo(OrderReauthorizationTransactions.FinalDecisionResult.ALREADY_DECIDED);
        assertThat(decision(op)).containsEntry("outcome","NOT_ADOPTED").containsEntry("shipping_disposition","HOLD")
            .containsEntry("reason_code","AUTHORIZATION_INCOMPLETE").containsEntry("operation_state","AUTHORIZING");
        var decided=decision(op);
        assertThat(((java.sql.Timestamp)decided.get("decided_at")).toLocalDateTime()).isAfterOrEqualTo(((java.sql.Timestamp)decided.get("final_at")).toLocalDateTime());
        assertThat(notification("CHANGE_NOT_ADOPTED",op)).containsEntry("order_id",f.order()).containsEntry("disposition","HOLD").containsEntry("reason","AUTHORIZATION_INCOMPLETE");

        // PAY.JP succeeds after 14:05 (Feature129-B/130-B): the late authorization is cancelled, never switched,
        // and the admission is closed so shipping/capture are released.
        it.newStatus="requires_capture";
        var reconciliation=new OrderEditNotAdoptedReconciliationService(jdbc,it.service());
        for(int i=0;i<10&&jdbc.queryForObject("select closed_at is null from order_edit_admissions where id=?",Boolean.class,id);i++){
            reconciliation.reconcileDue(100);it.waitForRetryWindow(id);
        }
        it.assertUnwound(f);
        assertThat(jdbc.queryForObject("select switch_decided_at from order_change_operations where id=?",java.time.LocalDateTime.class,op)).isNull();
        assertThat(jdbc.queryForList("select reservation_state from order_edit_inventory_plans where admission_id=? and reserve_quantity>0",String.class,id)).isNotEmpty().containsOnly("RELEASED");
        var admission=jdbc.queryForMap("select admission_state,execution_state,reason_code,closed_at,applied_operation_id from order_edit_admissions where id=?",id);
        assertThat(admission.get("admission_state")).isEqualTo("ACCEPTED");
        assertThat(admission.get("execution_state")).isEqualTo("CLOSED_UNAPPLIED");
        assertThat(admission.get("reason_code")).isEqualTo("CHANGE_NOT_ADOPTED");
        assertThat(admission.get("closed_at")).isNotNull();assertThat(admission.get("applied_operation_id")).isNull();
        assertThat(jdbc.queryForObject("select f125_not_adopted_closed(?)",Boolean.class,id)).isTrue();
        assertThat(jdbc.queryForObject("select new_payment_id from order_edit_not_adopted_closures where admission_id=?",Long.class,id))
            .isEqualTo(jdbc.queryForObject("select new_payment_id from order_change_operations where id=?",Long.class,op));
        // The shipping/capture gate and the administrator hold list agree that nothing is held any more.
        assertThat(it.admissionBlocks(id)).isFalse();
        var gateTx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(it.db.source));
        gateTx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        assertThatCode(()->gateTx.executeWithoutResult(s->new OrderEditAdmissionGuard(jdbc).requireClear(f.order()))).doesNotThrowAnyException();
        assertThat(new AdminOrderHoldViewService(jdbc,Duration.ofMinutes(30)).listForOrder(f.order())).isEmpty();
        // Nothing is left to do, and nothing contacts PAY.JP again.
        assertQuietPass(reconciliation);
        // Idempotent replay with the recorded version; any other version is a conflict.
        long recorded=jdbc.queryForObject("select expected_version from order_edit_not_adopted_closures where admission_id=?",Long.class,id);
        assertThat(it.closeNotAdopted(id,recorded)).isEqualTo(op);
        assertThatThrownBy(()->it.closeNotAdopted(id,recorded+1)).hasMessageContaining("replay conflict");
        assertThat(jdbc.queryForObject("select count(*) from order_edit_unapplied_evidences where admission_id=?",Integer.class,id)).isOne();
        // The generic closure still has no way in, and the proof is append-only.
        assertThatThrownBy(()->jdbc.update("update order_edit_not_adopted_closures set expected_version=expected_version where admission_id=?",id)).hasMessageContaining("append only");
        assertThatThrownBy(()->jdbc.update("delete from order_edit_not_adopted_closures where admission_id=?",id)).hasMessageContaining("append only");
        // The late success never switches the order, so no change notification follows.
        assertThat(notificationTypes(f)).containsExactly("CHANGE_NOT_ADOPTED");
        assertThat(decisionCount(op)).isOne();
    }

    @Test void notAdoptedClosureRefusesUnfinishedWorkStaleVersionsDetachedProofAndStoppedRuntime(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);UUID id=authorizationIncomplete(f);UUID op=it.operation;
        atDeadlinePlus(f,330);
        assertThat(financeTransactions.finalizeAtDeadline(f.order(),op)).isEqualTo(OrderReauthorizationTransactions.FinalDecisionResult.DECIDED);
        it.newStatus="requires_capture";
        // Not yet unwound: the operation still holds a live new authorization.
        assertThat(it.operationState(op)).isNotEqualTo("ABORTED");
        long early=it.controlVersion(id);
        assertThatThrownBy(()->it.closeNotAdopted(id,early)).hasMessageContaining("fully unwound");
        it.assertOpenReview(id);it.assertHeld(id);
        // Unwind through the real 129-B path only (no closure pass).
        var execution=it.service();
        for(int i=0;i<10&&!"ABORTED".equals(it.operationState(op));i++){execution.reconcile(id);it.waitForRetryWindow(id);}
        it.assertUnwound(f);
        assertThat(jdbc.queryForObject("select execution_state||':'||reason_code from order_edit_admissions where id=?",String.class,id)).isEqualTo("REVIEW_REQUIRED:REAUTHORIZATION_ABORTED");
        it.assertOpenReview(id);
        long version=it.controlVersion(id);
        // The generic V72 closure keeps refusing the uncertain state.
        var generic=new OrderEditExecutionCoordinator(it.db.source).closeUnapplied(new OrderUnappliedClosure.Command(id,UUID.randomUUID(),version,"CLOSED_UNAPPLIED","CHANGE_NOT_ADOPTED"));
        assertThat(generic.outcome()).isNotEqualTo(OrderEditExecution.Outcome.RECORDED);it.assertOpenReview(id);
        // Stale CAS version.
        assertThatThrownBy(()->it.closeNotAdopted(id,version-1)).hasMessageContaining("CAS conflict");it.assertOpenReview(id);
        // A proof row alone cannot commit without closing the admission in the same transaction.
        assertThatThrownBy(()->jdbc.update("""
            insert into order_edit_not_adopted_closures(admission_id,order_id,operation_id,new_payment_id,expected_version)
            select ?,o.order_id,o.id,o.new_payment_id,? from order_change_operations o where o.id=?
            """,id,version,op)).hasMessageContaining("Incomplete atomic not-adopted closure");
        it.assertOpenReview(id);
        // Runtime STOPPED: the scheduler pass writes nothing and contacts nobody.
        UUID generation=jdbc.queryForObject("select db_generation_id from order_edit_admissions where id=?",UUID.class,id);
        var reconciliation=new OrderEditNotAdoptedReconciliationService(jdbc,execution);
        jdbc.update("update order_edit_runtime_control set state='STOPPED',generation_id=null,version=version+1 where id=1");
        clearInvocations(gateway);
        assertThat(reconciliation.reconcileDue(100)).isZero();verifyNoInteractions(gateway);it.assertOpenReview(id);
        jdbc.update("update order_edit_runtime_control set state='ISOLATED_TEST',generation_id=?,version=version+1 where id=1",generation);
        // Back RUNNING: this admission is closed without any provider call (leftovers of earlier tests aside).
        assertQuietPass(reconciliation);
        assertThat(it.admissionBlocks(id)).isFalse();assertThat(jdbc.queryForObject("select f125_not_adopted_closed(?)",Boolean.class,id)).isTrue();
    }

    @Test void decidedButIncompleteSwitchIsALateAdoptionThatCanOnlyMoveForward(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);UUID id=switchDecidedCancelUnknown(f);UUID op=it.operation;
        String before=it.operationState(op);
        atDeadlinePlus(f,330);

        assertThat(financeTransactions.finalizeAtDeadline(f.order(),op)).isEqualTo(OrderReauthorizationTransactions.FinalDecisionResult.DECIDED);
        assertThat(decision(op)).containsEntry("outcome","LATE_ADOPTION").containsEntry("shipping_disposition","HOLD")
            .containsEntry("reason_code","SWITCH_INCOMPLETE").containsEntry("operation_state",before);
        assertThat(notification("CHANGE_LATE_ADOPTION",op)).containsEntry("disposition","HOLD").containsEntry("reason","SWITCH_INCOMPLETE");
        assertThat(it.admissionBlocks(id)).isTrue();

        // PAY.JP later shows the original authorization cancelled: the change completes after 14:05, forward only.
        it.oldCancelled.set(true);
        var execution=it.service();OrderEditExecutionService.Result result=null;
        for(int i=0;i<10&&!"COMPLETED".equals(it.operationState(op));i++){result=execution.reconcile(id);it.waitForRetryWindow(id);}
        assertThat(it.operationState(op)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select total_amount from orders where id=?",Integer.class,f.order())).isEqualTo(it.afterAmount);
        assertThat(jdbc.queryForObject("select status from payments where id=?",String.class,f.payment())).isEqualTo("CANCELLED");
        assertThat(decisionCount(op)).isOne();
        verify(gateway,times(2)).sendOrderChangeRequest(any()); // CREATE and the one OLD_CANCEL; nothing re-sent after 14:05
        assertThat(notificationTypes(f)).startsWith("CHANGE_LATE_ADOPTION");
    }

    @Test void unresolvedReviewIsHeldAndNotAdopted(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);authorizationIncomplete(f);UUID op=it.operation;
        // An authorization without this change's metadata is never trusted.
        var foreign=it.observation(it.newFlow,"requires_capture",it.afterAmount,Map.of());
        assertThat(financeTransactions.authorization(f.order(),op,foreign).state()).isEqualTo("MANUAL_REVIEW");
        atDeadlinePlus(f,330);

        assertThat(financeTransactions.finalizeAtDeadline(f.order(),op)).isEqualTo(OrderReauthorizationTransactions.FinalDecisionResult.DECIDED);
        assertThat(decision(op)).containsEntry("outcome","NOT_ADOPTED").containsEntry("shipping_disposition","HOLD")
            .containsEntry("reason_code","PAYMENT_STATE_UNRESOLVED").containsEntry("operation_state","MANUAL_REVIEW");
        assertThat(it.operationState(op)).isEqualTo("MANUAL_REVIEW");
        it.assertOriginalContent(f);
    }

    // ---- Feature154-D2: hold list (G5) ----

    AdminOrderHoldViewService.Item operationItem(AdminOrderHoldViewService holds,OrderEditAdmissionServicePostgresTest.Fixture f,UUID op){
        return holds.listForOrder(f.order()).stream().filter(i->i.referenceId().equals(op)).findFirst().orElseThrow();
    }
    @Test void holdListMarksManualReviewAndLateAdoptionAndStalledItems(){
        var holds=new AdminOrderHoldViewService(jdbc,Duration.ofMinutes(30));
        var manual=OrderEditAdmissionServicePostgresTest.fixture(false);authorizationIncomplete(manual);UUID manualOp=it.operation;
        var foreign=it.observation(it.newFlow,"requires_capture",it.afterAmount,Map.of());
        assertThat(financeTransactions.authorization(manual.order(),manualOp,foreign).state()).isEqualTo("MANUAL_REVIEW");
        assertThat(operationItem(holds,manual,manualOp)).as("manual review is listed even before the final decision").satisfies(item->{
            assertThat(item.category()).isEqualTo(AdminOrderHoldViewService.Category.CHANGE_MANUAL_REVIEW);
            assertThat(item.manual()).isTrue();assertThat(item.outcome()).isNull();
        });
        atDeadlinePlus(manual,330);
        assertThat(financeTransactions.finalizeAtDeadline(manual.order(),manualOp)).isEqualTo(OrderReauthorizationTransactions.FinalDecisionResult.DECIDED);
        assertThat(operationItem(holds,manual,manualOp)).satisfies(item->{
            assertThat(item.category()).isEqualTo(AdminOrderHoldViewService.Category.CHANGE_MANUAL_REVIEW);
            assertThat(item.outcome()).isEqualTo("NOT_ADOPTED");assertThat(item.decisionReason()).isEqualTo("PAYMENT_STATE_UNRESOLVED");
        });
        it.stopRuntime();it.fixtureDatabase(info);

        var late=OrderEditAdmissionServicePostgresTest.fixture(false);switchDecidedCancelUnknown(late);UUID lateOp=it.operation;
        // One hour after the final decision: beyond the 30 minute stall threshold.
        atDeadlinePlus(late,330);
        assertThat(financeTransactions.finalizeAtDeadline(late.order(),lateOp)).isEqualTo(OrderReauthorizationTransactions.FinalDecisionResult.DECIDED);
        atDeadlinePlus(late,330+3600);
        assertThat(operationItem(holds,late,lateOp)).satisfies(item->{
            assertThat(item.category()).isEqualTo(AdminOrderHoldViewService.Category.LATE_ADOPTION_PENDING);
            assertThat(item.outcome()).isEqualTo("LATE_ADOPTION");assertThat(item.state()).isEqualTo("OLD_CANCEL_UNKNOWN");
            assertThat(item.manual()).isFalse();assertThat(item.stale()).isTrue();
            assertThat(item.elapsedMinutes()).isBetween(59L,61L);
        });
        assertThat(operationItem(new AdminOrderHoldViewService(jdbc,Duration.ofHours(2)),late,lateOp).stale()).isFalse();
    }

    // ---- Feature154-D2: no new authorization is sent at or after the change deadline (G9) ----

    /** A claimed owner whose CREATE request is prepared (READY, not sent). */
    record Prepared(UUID admission,UUID operation,OrderEditApplicationPlan.Ownership owner,long createRequest){}
    Prepared preparedCreate(OrderEditAdmissionServicePostgresTest.Fixture f){
        long added=it.helper().product(f,7000);
        UUID id=it.accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);transport(f);
        var controls=new OrderEditExecutionCoordinator(it.db.source);var claim=new OrderEditExecution.Claim(id,UUID.randomUUID(),0);
        var claimed=controls.claim(claim);assertThat(claimed.outcome()).isEqualTo(OrderEditExecution.Outcome.RECORDED);
        var owner=new OrderEditApplicationPlan.Ownership(id,claim.attemptId(),claimed.view().token(),claimed.view().version());
        var applications=new OrderEditApplicationTransactions(it.db.source,OrderEditReauthorizationIntegrationTest.CONNECTION);var prepared=applications.prepare(owner);
        UUID op=applications.initializeReauthorization(prepared,com.example.ecsite.payment.payjp.MockOrderAuthorizationTransport.observe(
            prepared.expected(),ShiftableClockPostgres.clock(database),System::nanoTime));
        var view=financeTransactions.prepareForOrderEdit(f.order(),op,owner);assertThat(view.createRequest()).isNotNull();
        assertThat(dispatch(view.createRequest())).isEqualTo("READY");
        return new Prepared(id,op,owner,view.createRequest());
    }
    String dispatch(long request){return jdbc.queryForObject("select state from order_change_request_dispatches where request_id=?",String.class,request);}

    @Test void aPreparedCreateIsNeverSentAfterTheDeadline(){
        // Claimed shortly before the deadline, so the owner (60 second lease) is still live after it.
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);atDeadlinePlus(f,-20);var p=preparedCreate(f);
        atDeadlinePlus(f,5);
        var view=finance.advanceForOrderEdit(f.order(),p.operation(),p.owner());
        assertThat(view.state()).isEqualTo("MANUAL_REVIEW");
        assertThat(jdbc.queryForObject("select financial_review_reason from order_change_operations where id=?",String.class,p.operation())).isEqualTo("CREATE_DEADLINE_PASSED");
        verify(gateway,never()).sendOrderChangeRequest(any());
        assertThat(dispatch(p.createRequest())).isEqualTo("READY");
        // The permit can never be consumed afterwards, even by direct SQL.
        assertDeadlineRejected(()->jdbc.update("update order_change_request_dispatches set state='STARTED',started_at=clock_timestamp() where request_id=?",p.createRequest()));
        it.assertOriginalContent(f);
    }
    @Test void aStartCommittedAtOrAfterTheDeadlineIsRejected(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);atDeadlinePlus(f,-60);var p=preparedCreate(f);
        // The row-level check passes before the deadline; the deferred check at commit runs after it.
        var tx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(it.db.source));
        assertDeadlineRejected(()->tx.executeWithoutResult(s->{
            assertThat(jdbc.update("update order_change_request_dispatches set state='STARTED',started_at=clock_timestamp() where request_id=?",p.createRequest())).isEqualTo(1);
            atDeadlinePlus(f,1);
        }));
        assertThat(dispatch(p.createRequest())).isEqualTo("READY");
        verify(gateway,never()).sendOrderChangeRequest(any());
    }
    @Test void anAdmissionAcceptedJustBeforeTheDeadlineIsNotStartedAfterIt(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);
        atDeadlinePlus(f,-300);
        long added=it.helper().product(f,7000);
        UUID id=it.accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);transport(f);
        atDeadlinePlus(f,30);
        var result=it.service().execute(id);
        // Closed before any financial request: no POST, stock returned, nothing to cancel.
        assertThat(result.status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);
        verify(gateway,never()).sendOrderChangeRequest(any());
        UUID op=jdbc.queryForObject("select id from order_change_operations where order_id=?",UUID.class,f.order());
        assertThat(it.operationState(op)).isEqualTo("ABORTED");
        assertThat(jdbc.queryForObject("select count(*) from order_change_financial_requests where operation_id=?",Integer.class,op)).isZero();
        assertThat(jdbc.queryForObject("select new_payment_id from order_change_operations where id=?",Long.class,op)).isNull();
        assertThat(jdbc.queryForMap("select phase,operation_state from order_change_deadline_closures where operation_id=?",op))
            .containsEntry("phase","BEFORE_CREATE_REQUEST").containsEntry("operation_state","RESERVED");
        assertThat(jdbc.queryForList("select reservation_state from order_edit_inventory_plans where admission_id=? and reserve_quantity>0",String.class,id)).containsOnly("RELEASED");
        assertThat(jdbc.queryForObject("select execution_state||':'||reason_code from order_edit_admissions where id=?",String.class,id)).isEqualTo("REVIEW_REQUIRED:REAUTHORIZATION_ABORTED");
        it.assertOriginalContent(f);
        // The closure is append-only.
        assertThatThrownBy(()->jdbc.update("update order_change_deadline_closures set phase='CREATE_NOT_STARTED' where operation_id=?",op)).hasMessageContaining("append-only");
        assertThatThrownBy(()->jdbc.update("delete from order_change_deadline_closures where operation_id=?",op)).hasMessageContaining("append-only");
    }
    @Test void deadlineClosuresRequireAPassedDeadline(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);var p=preparedCreate(f);
        assertThatThrownBy(()->OrderEditAdmissionServicePostgresTest.tx(()->jdbc.update("""
            insert into order_change_deadline_closures(operation_id,order_id,phase,deadline_at,operation_state,operation_version,closed_at)
            select id,order_id,'BEFORE_CREATE_REQUEST',deadline_at,state,version,deadline_at from order_change_operations where id=?
            """,p.operation()))).hasMessageContaining("does not match");
    }

    // ---- Feature154-D2: the warehouse export holds an order with an unfinished edit (G10) ----

    @Test void theWarehouseExportHoldsAnOrderWhoseEditIsUnfinished(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);authorizationIncomplete(f);UUID op=it.operation;
        atDeadlinePlus(f,330);
        assertThat(decisions.finalizeDue(1000)).isPositive();
        var date=jdbc.queryForObject("select change_deadline_at::date from orders where id=?",java.time.LocalDate.class,f.order());
        var outcome=warehouse.export(batches.openOrGet(date).id(),f.order());
        assertThat(outcome.isExported()).isFalse();
        assertThat(outcome.held()).isEqualTo(com.example.ecsite.service.warehouse.WarehouseExportHoldException.Reason.ORDER_CHANGE_UNRESOLVED);
        assertThat(jdbc.queryForObject("select count(*) from warehouse_export_lines where order_id=?",Integer.class,f.order())).isZero();
        assertThat(jdbc.queryForObject("select shipping_preparation_started_at from orders where id=?",java.time.LocalDateTime.class,f.order())).isNull();
        assertThat(it.operationState(op)).isNotIn("COMPLETED","ABORTED");
    }

    // ---- 14:04 switch cutoff ----

    @Test void noSwitchIsDecidedAfter1404EvenBeforeTheFinalDecision(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);UUID id=authorizationIncomplete(f);UUID op=it.operation;
        atDeadlinePlus(f,270);
        assertThat(financeTransactions.finalizeAtDeadline(f.order(),op)).isEqualTo(OrderReauthorizationTransactions.FinalDecisionResult.NOT_DUE);
        assertDeadlineRejected(()->jdbc.update("update order_change_operations set switch_decided_at=timezone('Asia/Tokyo',clock_timestamp()) where id=?",op));

        // PAY.JP succeeds between 14:04 and 14:05: the original authorization is never cancelled.
        it.newStatus="requires_capture";
        var execution=it.service();
        for(int i=0;i<3;i++){execution.reconcile(id);it.waitForRetryWindow(id);}
        assertThat(jdbc.queryForObject("select switch_decided_at from order_change_operations where id=?",java.time.LocalDateTime.class,op)).isNull();
        assertThat(it.oldCancelled).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from order_change_financial_requests where operation_id=? and request_kind='OLD_CANCEL'",Integer.class,op)).isZero();
        it.assertOriginalContent(f);
        assertThat(decisionCount(op)).isZero();
    }

    @Test void finalDecisionsAreDueOnlyAfter1405AndAppendOnly(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);authorizationIncomplete(f);UUID op=it.operation;
        String insert="""
            insert into order_change_final_decisions(operation_id,order_id,outcome,shipping_disposition,reason_code,deadline_at,final_at,
              operation_state,operation_version,switch_decided_at,decided_at)
            select o.id,o.order_id,'NOT_ADOPTED',?,'TEST',r.change_deadline_at,r.change_deadline_at+interval '5 minutes',o.state,o.version,null,r.change_deadline_at+interval '5 minutes'
            from order_change_operations o join orders r on r.id=o.order_id where o.id=?
            """;
        atDeadlinePlus(f,270);
        assertThatThrownBy(()->jdbc.update(insert,"HOLD",op)).hasMessageContaining("not due");
        atDeadlinePlus(f,330);
        assertThatThrownBy(()->jdbc.update(insert,"ORIGINAL",op)).hasMessageContaining("shipping hold");

        assertThat(financeTransactions.finalizeAtDeadline(f.order(),op)).isEqualTo(OrderReauthorizationTransactions.FinalDecisionResult.DECIDED);
        assertThatThrownBy(()->jdbc.update("update order_change_final_decisions set shipping_disposition='ORIGINAL' where operation_id=?",op)).hasMessageContaining("append-only");
        assertThatThrownBy(()->jdbc.update("delete from order_change_final_decisions where operation_id=?",op)).hasMessageContaining("append-only");
    }
}
