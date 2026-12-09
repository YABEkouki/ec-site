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
 * Feature156-A (V120): an owned order edit (Feature125, REAUTHORIZE) settles or moves forward after its automatic
 * window (acceptance + 10 minutes), through the real database guards. The window and the 14:05 final decision are
 * reached by moving the server clock of this class's own PostgreSQL forward (ShiftableClockPostgres); nothing is
 * forged and no trigger is disabled. Every test starts from a fresh database day, and the clock only moves forward.
 */
@SpringBootTest(properties={"logging.level.root=WARN","spring.jpa.show-sql=false","logging.level.org.springframework=WARN","logging.level.org.hibernate=WARN"})
@CaptureConnectionTest
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
class OrderEditAfterWindowPostgresTest {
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
    @MockitoBean PaymentGateway gateway;
    /** The owned-edit fixtures, transport and assertions of the shared-database integration test, on this database. */
    OrderEditReauthorizationIntegrationTest it;
    JdbcTemplate jdbc;

    @BeforeEach void fixtures(TestInfo info){
        it=new OrderEditReauthorizationIntegrationTest();
        it.environment=environment;it.applicationJdbc=applicationJdbc;it.finance=finance;it.financeTransactions=financeTransactions;
        it.requestStore=requestStore;it.manager=manager;it.gateway=gateway;
        it.fixtureDatabase(info);jdbc=it.db.jdbc;
        // Every test begins on a new database day, so earlier tests' changes are past their own windows and decisions.
        ShiftableClockPostgres.advance(database,Duration.ofDays(1));
    }
    @AfterEach void stopRuntime(){it.stopRuntime();}

    // ---- clock ----

    java.time.LocalDateTime dbNow(){return jdbc.queryForObject("select timezone('Asia/Tokyo',clock_timestamp())",java.time.LocalDateTime.class);}
    void advance(Duration by){ShiftableClockPostgres.advance(database,by);}
    /** Just past the automatic window of the admission (still days before its 14:00 deadline). */
    AdminOrderHoldViewService.Item holdItem(long order,UUID admission){
        return new AdminOrderHoldViewService(jdbc,Duration.ofMinutes(30)).listForOrder(order).stream()
            .filter(i->admission.equals(i.referenceId())).findFirst().orElse(null);
    }
    void pastWindow(UUID id){
        var until=jdbc.queryForObject("select automatic_until-clock_timestamp() from order_edit_execution_controls where admission_id=?",org.postgresql.util.PGInterval.class,id);
        double seconds=until.getDays()*86400.0+until.getHours()*3600.0+until.getMinutes()*60.0+until.getSeconds();
        if(seconds>-1)advance(Duration.ofMillis((long)(seconds*1000)+1000));
        assertThat(jdbc.queryForObject("select automatic_until<=clock_timestamp() from order_edit_execution_controls where admission_id=?",Boolean.class,id)).isTrue();
    }
    /** Moves the database clock to {@code seconds} after the order's change deadline (14:00, two days after the fixture day). */
    void atDeadlinePlus(OrderEditAdmissionServicePostgresTest.Fixture f,int seconds){
        var target=jdbc.queryForObject("select change_deadline_at+make_interval(secs=>?) from orders where id=?",java.time.LocalDateTime.class,seconds,f.order());
        var now=dbNow();
        assertThat(target).as("the database clock never moves back").isAfter(now);
        advance(Duration.between(now,target));
        assertThat(dbNow()).isAfterOrEqualTo(target).isBefore(target.plusSeconds(30));
    }

    // ---- owned change fixtures ----

    /** The shared transport, with the old authorization observed at the (moved) database time it is checked against. */
    void transport(OrderEditAdmissionServicePostgresTest.Fixture f){
        it.mockTransport(f);it.foreignFlowsUnreadable=true;
        doAnswer(call->{
            if(authorizationUnreadable)throw new PaymentGatewayException("authorization unreadable");
            return com.example.ecsite.payment.payjp.MockOrderAuthorizationTransport.observe(
                call.getArgument(0),ShiftableClockPostgres.clock(database),System::nanoTime);
        }).when(gateway).observeOrderAuthorization(any());
    }
    /** The authorization read that precedes the switch (apply) fails. */
    boolean authorizationUnreadable;
    /** One scheduler pass that neither sends anything nor reads this test's authorizations (leftover orders of
     * earlier tests on this database may still be read; they are unreadable here). */
    void assertQuietPass(){
        clearInvocations(gateway);reconciliation().reconcileDue(100);
        verify(gateway,never()).sendOrderChangeRequest(any());verify(gateway,never()).observeOrderAuthorization(any());
        verify(gateway,never()).observeOrderChangeFlow(it.oldFlow);if(it.newFlow!=null)verify(gateway,never()).observeOrderChangeFlow(it.newFlow);
    }
    /** An accepted owned reauthorization whose new authorization has not completed (PAY.JP still processing). */
    UUID authorizationIncomplete(OrderEditAdmissionServicePostgresTest.Fixture f){
        long added=it.helper().product(f,7000);
        UUID id=it.accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);transport(f);it.newStatus="processing";
        assertThat(it.service().execute(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);it.assertHeld(id);
        assertThat(it.operation).isNotNull();
        return id;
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
    OrderEditNotAdoptedReconciliationService reconciliation(){return new OrderEditNotAdoptedReconciliationService(jdbc,it.service());}
    /** Scheduler passes (each followed by the short retry delay) until {@code done} or {@code passes} runs. */
    void reconcileUntil(UUID id,int passes,java.util.function.BooleanSupplier done){
        var pass=reconciliation();
        for(int i=0;i<passes&&!done.getAsBoolean();i++){pass.reconcileDue(100);it.waitForRetryWindow(id);}
    }
    String admission(UUID id){return jdbc.queryForObject("select execution_state||':'||reason_code from order_edit_admissions where id=?",String.class,id);}
    boolean closed(UUID id){return jdbc.queryForObject("select closed_at is not null from order_edit_admissions where id=?",Boolean.class,id);}
    String work(UUID id){return jdbc.queryForObject("select f156_after_window_work(?)",String.class,id);}
    int lateClaims(UUID id){return jdbc.queryForObject("select f156_after_window_claims(?)",Integer.class,id);}
    int requests(UUID op,String kind){return jdbc.queryForObject("select count(*) from order_change_financial_requests where operation_id=? and request_kind=?",Integer.class,op,kind);}
    String paymentStatus(long id){return jdbc.queryForObject("select status from payments where id=?",String.class,id);}
    long newPayment(UUID op){return jdbc.queryForObject("select new_payment_id from order_change_operations where id=?",Long.class,op);}
    Map<String,Object> decision(UUID op){return jdbc.queryForMap("select * from order_change_final_decisions where operation_id=?",op);}
    List<String> notificationTypes(OrderEditAdmissionServicePostgresTest.Fixture f){
        return jdbc.queryForList("select event_type from customer_order_notifications where order_id=? and event_type<>'ORDER_ACCEPTED' order by id",String.class,f.order());
    }
    void assertClosedNotAdopted(OrderEditAdmissionServicePostgresTest.Fixture f,UUID id){
        assertThat(admission(id)).isEqualTo("CLOSED_UNAPPLIED:CHANGE_NOT_ADOPTED");
        assertThat(jdbc.queryForObject("select f125_not_adopted_closed(?)",Boolean.class,id)).isTrue();
        assertThat(it.admissionBlocks(id)).isFalse();
        var gateTx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(it.db.source));
        gateTx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        assertThatCode(()->gateTx.executeWithoutResult(s->new OrderEditAdmissionGuard(jdbc).requireClear(f.order()))).doesNotThrowAnyException();
        assertThat(new AdminOrderHoldViewService(jdbc,Duration.ofMinutes(30)).listForOrder(f.order())).isEmpty();
        it.assertOriginalContent(f);
    }

    // ---- (a) settle: an unadopted new authorization that succeeded after the window ----

    @Test void aLateAuthorizationAfterTheWindowIsCancelledAtOnceAndTheAdmissionClosesAt1405(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);UUID id=authorizationIncomplete(f);UUID op=it.operation;
        pastWindow(id);
        // PAY.JP succeeds after the window (the customer finished 3-D Secure late). Nothing decides yet.
        it.newStatus="requires_capture";
        assertThat(work(id)).isNull(); // still AUTHORIZING locally: nothing may be claimed
        assertQuietPass();
        // The webhook / payment reconciliation records the success (GET only), as for any order change.
        assertThat(finance.reconcile(f.order(),op).state()).isEqualTo("AUTHORIZED");
        assertThat(work(id)).isEqualTo("SETTLE");
        reconcileUntil(id,10,()->"ABORTED".equals(it.operationState(op)));

        // Cancelled once at PAY.JP, never switched; the original authorization and order are untouched.
        assertThat(it.operationState(op)).isEqualTo("ABORTED");
        assertThat(requests(op,"NEW_ABORT")).isOne();assertThat(requests(op,"OLD_CANCEL")).isZero();
        assertThat(paymentStatus(newPayment(op))).isEqualTo("CANCELLED");
        assertThat(paymentStatus(f.payment())).isEqualTo("AUTHORIZED");assertThat(it.oldCancelled).isFalse();
        assertThat(jdbc.queryForObject("select switch_decided_at from order_change_operations where id=?",java.time.LocalDateTime.class,op)).isNull();
        assertThat(jdbc.queryForList("select reservation_state from order_edit_inventory_plans where admission_id=? and reserve_quantity>0",String.class,id)).isNotEmpty().containsOnly("RELEASED");
        assertThat(admission(id)).isEqualTo("REVIEW_REQUIRED:REAUTHORIZATION_ABORTED");
        assertThat(lateClaims(id)).isOne();
        it.assertOriginalContent(f);
        // No closure before the 14:05 decision, and nothing more is sent.
        assertQuietPass();

        // A forged decision for the settled change is refused; only the exact unwound decision is accepted.
        atDeadlinePlus(f,330);
        assertThatThrownBy(()->jdbc.update("""
            insert into order_change_final_decisions(operation_id,order_id,outcome,shipping_disposition,reason_code,deadline_at,final_at,
              operation_state,operation_version,switch_decided_at,decided_at)
            select o.id,o.order_id,'NOT_ADOPTED','HOLD','AUTHORIZATION_INCOMPLETE',r.change_deadline_at,r.change_deadline_at+interval '5 minutes',o.state,o.version,null,r.change_deadline_at+interval '5 minutes'
            from order_change_operations o join orders r on r.id=o.order_id where o.id=?
            """,op)).hasMessageContaining("does not match");
        assertThat(decisions.finalizeDue(1000)).isPositive();
        assertThat(decision(op)).containsEntry("outcome","NOT_ADOPTED").containsEntry("shipping_disposition","HOLD")
            .containsEntry("reason_code","UNWOUND_BEFORE_DECISION").containsEntry("operation_state","ABORTED");
        assertThat(financeTransactions.finalizeAtDeadline(f.order(),op)).isEqualTo(OrderReauthorizationTransactions.FinalDecisionResult.ALREADY_DECIDED);

        // The Feature130-B closure now closes the admission without contacting PAY.JP.
        assertQuietPass(); // closes the admission
        assertClosedNotAdopted(f,id);
        assertQuietPass();
        assertThat(notificationTypes(f)).containsExactly("CHANGE_NOT_ADOPTED");
        // Feature156-B: the renderer picks the "already cancelled" wording from this reason.
        assertThat(jdbc.queryForObject("select payload->>'reasonCode' from customer_order_notifications where order_id=? and event_type='CHANGE_NOT_ADOPTED'",String.class,f.order()))
            .isEqualTo("UNWOUND_BEFORE_DECISION");
        // A change that ended on its own (COMPLETED/ABORTED without an open admission) still needs no decision.
        assertThat(financeTransactions.finalDecisionCandidates(1000)).noneMatch(c->c.operationId().equals(op));
    }

    /** Feature159: the 14:05 warehouse export closes the unwound admission itself, right after the decision. */
    @Test void theExportClosurePassAloneClosesAnUnwoundAdmissionWithoutContactingPayJp(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);UUID id=authorizationIncomplete(f);UUID op=it.operation;
        pastWindow(id);
        it.newStatus="requires_capture";
        assertThat(finance.reconcile(f.order(),op).state()).isEqualTo("AUTHORIZED");
        reconcileUntil(id,10,()->"ABORTED".equals(it.operationState(op)));
        assertThat(admission(id)).isEqualTo("REVIEW_REQUIRED:REAUTHORIZATION_ABORTED");
        // The export's own closure pass: no execution backend at all, so it cannot reach PAY.JP.
        var exportClosure=new OrderEditNotAdoptedReconciliationService(jdbc,(OrderEditExecutionService)null);
        assertThat(exportClosure.closeUnwoundDue(1000)).isZero(); // nothing to close before the 14:05 decision
        assertThat(closed(id)).isFalse();

        atDeadlinePlus(f,330);
        clearInvocations(gateway);
        assertThat(decisions.finalizeDue(1000)).isPositive();
        assertThat(decision(op)).containsEntry("reason_code","UNWOUND_BEFORE_DECISION");
        assertThat(exportClosure.closeUnwoundDue(1000)).isOne();
        verifyNoInteractions(gateway);
        // Closed exactly as the Feature130-B scheduler closes it: the shipping guard no longer holds the order.
        assertClosedNotAdopted(f,id);
        assertThat(exportClosure.closeUnwoundDue(1000)).isZero();
        assertThatThrownBy(()->exportClosure.closeUnwoundDue(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void aLostCancelResultIsObservedLaterAndParkedForTheClosure(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);UUID id=authorizationIncomplete(f);UUID op=it.operation;
        pastWindow(id);
        it.newStatus="requires_capture";it.abortMode="lost"; // PAY.JP cancels, but the answer and the next read are lost
        assertThat(finance.reconcile(f.order(),op).state()).isEqualTo("AUTHORIZED");
        reconcileUntil(id,10,()->requests(op,"NEW_ABORT")>0&&"RECOVERY_PENDING".equals(admission(id).split(":")[0]));
        assertThat(it.operationState(op)).isEqualTo("ABORT_UNKNOWN");
        assertThat(admission(id)).isEqualTo("RECOVERY_PENDING:REAUTHORIZATION_WAITING");
        assertThat(work(id)).isEqualTo("SETTLE");
        // The next claim must wait 10 minutes after the previous one; meanwhile the scheduler leaves it alone.
        assertThat(jdbc.queryForObject("select f156_after_window_claimable(?)",Boolean.class,id)).isFalse();
        assertQuietPass();
        // Parking is refused while the cancel is still unobserved.
        long version=it.controlVersion(id);
        assertThatThrownBy(()->new OrderEditApplicationTransactions(it.db.source,OrderEditReauthorizationIntegrationTest.CONNECTION).parkAbortedReauthorization(id,version))
            .hasMessageContaining("observed owned abort");

        advance(Duration.ofMinutes(10));
        reconcileUntil(id,5,()->"REVIEW_REQUIRED".equals(admission(id).split(":")[0]));
        assertThat(it.operationState(op)).isEqualTo("ABORTED");
        assertThat(admission(id)).isEqualTo("REVIEW_REQUIRED:REAUTHORIZATION_ABORTED");
        assertThat(requests(op,"NEW_ABORT")).isOne(); // observed by GET only, never re-sent
        assertThat(paymentStatus(newPayment(op))).isEqualTo("CANCELLED");assertThat(paymentStatus(f.payment())).isEqualTo("AUTHORIZED");

        atDeadlinePlus(f,330);
        assertThat(decisions.finalizeDue(1000)).isPositive();
        assertThat(decision(op)).containsEntry("reason_code","UNWOUND_BEFORE_DECISION");
        clearInvocations(gateway);
        assertQuietPass(); // closes the admission
        assertClosedNotAdopted(f,id);
    }

    // ---- (b) forward: a decided switch completes after the window ----

    @Test void aDecidedSwitchCompletesAfterTheWindowAndThe1405Decision(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);UUID id=switchDecidedCancelUnknown(f);UUID op=it.operation;
        atDeadlinePlus(f,330);
        assertThat(financeTransactions.finalizeAtDeadline(f.order(),op)).isEqualTo(OrderReauthorizationTransactions.FinalDecisionResult.DECIDED);
        assertThat(decision(op)).containsEntry("outcome","LATE_ADOPTION").containsEntry("reason_code","SWITCH_INCOMPLETE");
        assertThat(work(id)).isEqualTo("FORWARD");

        // PAY.JP later shows the original authorization cancelled: the change completes, forward only.
        it.oldCancelled.set(true);
        reconcileUntil(id,10,()->"COMPLETED".equals(it.operationState(op)));
        assertThat(it.operationState(op)).isEqualTo("COMPLETED");
        assertThat(admission(id).split(":")[0]).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select total_amount from orders where id=?",Integer.class,f.order())).isEqualTo(it.afterAmount);
        assertThat(jdbc.queryForObject("select active_payment_id from orders where id=?",Long.class,f.order())).isEqualTo(newPayment(op));
        assertThat(paymentStatus(f.payment())).isEqualTo("CANCELLED");assertThat(paymentStatus(newPayment(op))).isEqualTo("AUTHORIZED");
        assertThat(it.service().recover(id).status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
        verify(gateway,times(2)).sendOrderChangeRequest(any()); // CREATE and the one OLD_CANCEL; nothing re-sent
        assertThat(lateClaims(id)).isOne();
        assertThat(it.admissionBlocks(id)).isFalse();
        assertThat(notificationTypes(f)).startsWith("CHANGE_LATE_ADOPTION");
        assertQuietPass();
    }

    @Test void afterTheWindowAtMostTwentyClaimsTenMinutesApartThenItStaysHeld(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);UUID id=switchDecidedCancelUnknown(f);UUID op=it.operation;
        it.oldCancelled.set(true);authorizationUnreadable=true; // the switch never gets its authorization read
        pastWindow(id);
        int inWindow=jdbc.queryForObject("select get_attempt_count from order_edit_execution_controls where admission_id=?",Integer.class,id);
        for(int claim=1;claim<=20;claim++){
            reconcileUntil(id,4,()->false);
            assertThat(lateClaims(id)).as("claim %d",claim).isEqualTo(claim);
            assertThat(it.operationState(op)).isEqualTo("COMMIT_PENDING");
            if(claim==19)assertThat(holdItem(f.order(),id)).satisfiesAnyOf(
                i->assertThat(i).isNull(),
                i->{assertThat(i.category()).isNotEqualTo(AdminOrderHoldViewService.Category.EDIT_AFTER_WINDOW_EXHAUSTED);
                    assertThat(i.afterWindowProgress()).contains("注文の切替の完了").contains("19/20回");});
            advance(Duration.ofMinutes(10));
        }
        // Feature156-B: the spent budget is listed for an administrator.
        var held=holdItem(f.order(),id);
        assertThat(held.category()).isEqualTo(AdminOrderHoldViewService.Category.EDIT_AFTER_WINDOW_EXHAUSTED);
        assertThat(held.manual()).isTrue();assertThat(held.afterWindowWork()).isEqualTo("FORWARD");assertThat(held.afterWindowClaims()).isEqualTo(20);
        assertThat(jdbc.queryForObject("select f156_after_window_claimable(?)",Boolean.class,id)).isFalse();
        assertThat(jdbc.queryForObject("select get_attempt_count from order_edit_execution_controls where admission_id=?",Integer.class,id)).isEqualTo(inWindow+20);
        // The budget is spent: no claim, no REQUEUE, the scheduler stops, and the order stays held unchanged.
        authorizationUnreadable=false;
        assertQuietPass();
        var view=it.service().reconcile(id);
        assertThat(view.status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);
        assertThat(lateClaims(id)).isEqualTo(20);assertThat(it.operationState(op)).isEqualTo("COMMIT_PENDING");
        assertThatThrownBy(()->new OrderEditApplicationTransactions(it.db.source,OrderEditReauthorizationIntegrationTest.CONNECTION)
            .resumeReauthorization(id,it.controlVersion(id))).hasMessageContaining("Retry budget exhausted");
        it.assertOriginalContent(f);it.assertHeld(id);
    }

    // ---- nothing else continues after the window ----

    @Test void anIncompleteAuthorizationAfterTheWindowIsNeverClaimedOrSentAgain(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);UUID id=authorizationIncomplete(f);UUID op=it.operation;
        pastWindow(id);
        assertThat(work(id)).isNull();
        clearInvocations(gateway);
        for(int i=0;i<3;i++){it.service().reconcile(id);it.waitForRetryWindow(id);}
        // Existing behavior: an unsettled authorization read after the window goes to review (Feature143 closes it).
        assertThat(jdbc.queryForObject("select state||':'||financial_review_reason from order_change_operations where id=?",String.class,op))
            .isEqualTo("MANUAL_REVIEW:UNSETTLED_AUTH_AFTER_GRACE");
        assertThat(work(id)).isNull();
        assertThat(lateClaims(id)).isZero();
        verify(gateway,never()).sendOrderChangeRequest(any());
        assertQuietPass(); // left to Feature143 (cancel after its grace)
        it.assertOriginalContent(f);it.assertHeld(id);
    }

    @Test void theAttemptBudgetConstraintAllowsTwentyMoreClaimsOnly(){
        assertThat(jdbc.queryForObject("""
            select pg_get_constraintdef(oid) from pg_constraint where conrelid='order_edit_execution_controls'::regclass and conname='ck_execution_attempt_budget'
            """,String.class)).contains("get_attempt_count <= (max_get_attempts + 20)");
        assertThat(jdbc.queryForObject("""
            select count(*) from pg_constraint where conrelid='order_edit_execution_controls'::regclass and contype='c'
              and pg_get_constraintdef(oid) like '%get_attempt_count%'
            """,Integer.class)).isOne();
    }

    // ---- Feature156-C: a sent cancel stopped by refused evidence is confirmed by an administrator ----

    com.example.ecsite.service.changeclosure.AbortCancelConfirmationService confirmations(){
        return new com.example.ecsite.service.changeclosure.AbortCancelConfirmationService(jdbc,gateway,()->finance,
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(it.db.source));
    }
    boolean confirmable(UUID op){return jdbc.queryForObject("select f156_abort_confirmable(?)",Boolean.class,op);}
    String review(UUID op){return jdbc.queryForObject("select state||':'||coalesce(financial_review_reason,'') from order_change_operations where id=?",String.class,op);}
    String forgedProof(UUID op,String received){
        return """
            select f156_confirm_abort(o.id,jsonb_build_object('flow',p.provider_payment_id,'status','canceled','amount',p.amount,
              'amountReceived',%s,'amountCapturable',0,'currency','jpy','captureMethod','manual','livemode',false,
              'canceledAt','2020-01-01T00:00:00Z','order',o.order_id::text,'operation',o.id::text),1,'forger',null)
            from order_change_operations o join payments p on p.id=o.new_payment_id where o.id='%s'
            """.formatted(received,op);
    }

    @Test void aCancelStoppedByRefusedEvidenceIsConfirmedByAnAdministratorAndClosesAt1405(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);UUID id=authorizationIncomplete(f);UUID op=it.operation;
        pastWindow(id);it.newStatus="requires_capture";
        assertThat(finance.reconcile(f.order(),op).state()).isEqualTo("AUTHORIZED");
        // PAY.JP cancels the flow, but its read lacks amount_received: the application refuses the evidence.
        it.canceledReceivedMissing=true;
        reconcileUntil(id,10,()->"MANUAL_REVIEW".equals(it.operationState(op)));
        assertThat(review(op)).isEqualTo("MANUAL_REVIEW:CANCEL_FLOW_EVIDENCE_MISMATCH");
        assertThat(jdbc.queryForObject("""
            select d.state from order_change_financial_requests q join order_change_request_dispatches d on d.request_id=q.id
            where q.operation_id=? and q.request_kind='NEW_ABORT'""",String.class,op)).isEqualTo("STARTED");
        assertThat(paymentStatus(newPayment(op))).isEqualTo("AUTHORIZED");
        assertThat(admission(id)).startsWith("RECOVERY_PENDING:");
        assertThat(confirmable(op)).isTrue();
        var service=confirmations();
        assertThat(service.confirmableOperation(f.order())).contains(op);
        assertQuietPass(); // nothing continues on its own

        // The database refuses leaving the review without the proof, and a proof that does not show the cancel.
        assertThatThrownBy(()->jdbc.update("update order_change_operations set state='ABORT_UNKNOWN',financial_review_reason=null,version=version+1 where id=?",op))
            .hasMessageContaining("administrator confirmation");
        assertThatThrownBy(()->jdbc.queryForObject(forgedProof(op,"5"),Boolean.class)).hasMessageContaining("canceled Payment Flow");
        assertThatThrownBy(()->jdbc.queryForObject(forgedProof(op,"0").replace("'status','canceled'","'status','requires_capture'"),Boolean.class))
            .hasMessageContaining("canceled Payment Flow");
        assertThat(review(op)).isEqualTo("MANUAL_REVIEW:CANCEL_FLOW_EVIDENCE_MISMATCH");

        // PAY.JP not (yet) canceled, or unreadable: nothing is written.
        it.newStatus="requires_capture";
        assertThat(service.confirm(f.order(),1,"admin",null)).isEqualTo(com.example.ecsite.service.changeclosure.AbortCancelConfirmationService.Outcome.NOT_CANCELED);
        it.newStatus="canceled"; // still without amount_received
        assertThat(service.confirm(f.order(),1,"admin",null)).isEqualTo(com.example.ecsite.service.changeclosure.AbortCancelConfirmationService.Outcome.NOT_CANCELED);
        assertThat(jdbc.queryForObject("select count(*) from order_change_abort_confirmations where operation_id=?",Integer.class,op)).isZero();
        assertThat(review(op)).isEqualTo("MANUAL_REVIEW:CANCEL_FLOW_EVIDENCE_MISMATCH");

        // PAY.JP reads canceled with amount_received=null: confirmed, then finished by the existing GET-only path.
        it.canceledReceivedMissing=false;clearInvocations(gateway);
        assertThat(service.confirm(f.order(),1,"admin","checked at PAY.JP")).isEqualTo(com.example.ecsite.service.changeclosure.AbortCancelConfirmationService.Outcome.CONFIRMED);
        verify(gateway,never()).sendOrderChangeRequest(any());
        assertThat(review(op)).isEqualTo("ABORTED:");
        assertThat(requests(op,"NEW_ABORT")).isOne();assertThat(requests(op,"OLD_CANCEL")).isZero();
        assertThat(paymentStatus(newPayment(op))).isEqualTo("CANCELLED");
        assertThat(paymentStatus(f.payment())).isEqualTo("AUTHORIZED");assertThat(it.oldCancelled).isFalse();
        assertThat(jdbc.queryForList("select reservation_state from order_edit_inventory_plans where admission_id=? and reserve_quantity>0",String.class,id)).isNotEmpty().containsOnly("RELEASED");
        assertThat(service.forOrder(f.order())).singleElement().satisfies(c->{
            assertThat(c.operationId()).isEqualTo(op);assertThat(c.requestedBy()).isEqualTo("admin");assertThat(c.note()).isEqualTo("checked at PAY.JP");
            assertThat(c.operationState()).isEqualTo("ABORTED");});
        // Replays: nothing more is offered or recorded; the proof is append-only.
        assertThat(service.confirmableOperation(f.order())).isEmpty();
        assertThatThrownBy(()->service.confirm(f.order(),1,"admin",null)).isInstanceOf(com.example.ecsite.service.changeclosure.ChangeFlowClosureException.class);
        assertThat(jdbc.queryForObject(forgedProof(op,"null"),Boolean.class)).isFalse();
        assertThatThrownBy(()->jdbc.update("update order_change_abort_confirmations set internal_note='x' where operation_id=?",op)).hasMessageContaining("append only");
        assertThatThrownBy(()->jdbc.update("delete from order_change_abort_confirmations where operation_id=?",op)).hasMessageContaining("append only");
        it.assertOriginalContent(f);

        // Then as any change unwound before 14:05: parked, decided UNWOUND_BEFORE_DECISION, closed, one customer mail.
        reconcileUntil(id,4,()->admission(id).startsWith("REVIEW_REQUIRED"));
        assertThat(admission(id)).isEqualTo("REVIEW_REQUIRED:REAUTHORIZATION_ABORTED");
        atDeadlinePlus(f,330);
        assertThat(decisions.finalizeDue(1000)).isPositive();
        assertThat(decision(op)).containsEntry("outcome","NOT_ADOPTED").containsEntry("reason_code","UNWOUND_BEFORE_DECISION");
        assertQuietPass();
        assertClosedNotAdopted(f,id);
        assertThat(notificationTypes(f)).containsExactly("CHANGE_NOT_ADOPTED");
        verify(gateway,never()).sendOrderChangeRequest(any());
    }
}
