package com.example.ecsite.payment.safety;

import com.example.ecsite.support.isolation.IsolatedTestMode;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.example.ecsite.payment.*;
import com.example.ecsite.payment.capture.CaptureConnectionIdentity;
import com.example.ecsite.payment.orderchange.OrderChangeRequestSender;
import com.example.ecsite.payment.payjp.*;
import com.example.ecsite.service.order.evidence.*;
import com.example.ecsite.service.orderchange.OrderReauthorizationService;
import com.example.ecsite.support.CaptureConnectionTest;
import com.example.ecsite.support.isolation.IsolatedDatabaseGuard;
import static com.example.ecsite.service.order.evidence.OrderEditCandidate.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Real Feature124 Spring transactions and sender, with provider transport replaced by raw JSON observations. */
@SpringBootTest(properties={"logging.level.root=WARN","spring.jpa.show-sql=false","logging.level.org.springframework=WARN","logging.level.org.hibernate=WARN"})
@CaptureConnectionTest
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@IsolatedTestMode(IsolatedTestMode.Mode.SHARED)
class OrderEditReauthorizationIntegrationTest {
    @DynamicPropertySource static void dedicatedCommitTrackingDatabase(DynamicPropertyRegistry properties){
        PaymentSafetyExpandPostgresTest.verifyContainerBeforeAnyDatabaseAccess();

    }
    @AfterAll static void stopDedicatedDatabase(){}
    static final CaptureConnectionIdentity CONNECTION=new CaptureConnectionIdentity("test-capture","test-account","TEST","https://api.pay.jp");
    @Autowired Environment environment;
    @Autowired JdbcTemplate applicationJdbc;
    @Autowired OrderReauthorizationService finance;
    @Autowired com.example.ecsite.service.orderchange.OrderReauthorizationTransactions financeTransactions;
    @Autowired com.example.ecsite.payment.orderchange.OrderChangeFinancialRequestStore requestStore;
    @Autowired org.springframework.transaction.PlatformTransactionManager manager;
    @MockitoBean PaymentGateway gateway;
    PaymentSafetyExpandPostgresTest db;
    String newStatus,oldCancelMode;
    /** Feature156: "lost" = PAY.JP cancels the new authorization but the response and the next read of it are lost. */
    String abortMode;
    /** Feature156: the number of following reads of the new authorization that fail (Integer.MAX_VALUE: all). */
    int newFlowObservationFailures;
    /** Feature156: on a database shared by several tests, other tests' leftover orders are unreadable at PAY.JP. */
    boolean foreignFlowsUnreadable;
    /** Feature156-C: a canceled flow read without its amount_received field (evidence the application refuses). */
    boolean canceledReceivedMissing;
    /** Feature154-D2: the canceled original authorization read as "received,capturable" (NULL, 0, FULL or MISSING). */
    String oldCanceledShape;
    /** Feature154-D2: metadata returned for the new authorization instead of this change's order and operation. */
    Map<String,Object> newFlowMetadata;
    /** Feature154-D2: PAY.JP's expiry of the new authorization (expired_at), when set. */
    String newFlowExpiredAt;
    /** Feature154-D2: the new authorization is canceled at PAY.JP once the original authorization cancel succeeds. */
    boolean newFlowLostAfterOldCancel;
    final AtomicBoolean oldCancelled=new AtomicBoolean();
    String oldFlow,newFlow;
    UUID operation;
    int afterAmount;

    @BeforeEach void fixtureDatabase(TestInfo info){
        IsolatedDatabaseGuard.verify(environment);
        db=new PaymentSafetyExpandPostgresTest();db.schema=applicationJdbc.queryForObject("select current_schema()",String.class);
        db.source=new PGSimpleDataSource();db.source.setURL(environment.getRequiredProperty("spring.datasource.url"));
        db.source.setUser(environment.getRequiredProperty("spring.datasource.username"));
        db.source.setPassword(environment.getRequiredProperty("spring.datasource.password"));db.source.setCurrentSchema(db.schema);
        db.jdbc=new JdbcTemplate(db.source);
        assertThat(db.jdbc.queryForObject("select to_regprocedure('f125_reauth_initialize(uuid,uuid,bigint,bigint,uuid,bytea)') is not null",Boolean.class)).isTrue();
        OrderEditAdmissionFoundationPostgresTest.db=db;OrderEditAdmissionFoundationPostgresTest.jdbc=db.jdbc;
        OrderEditAdmissionServicePostgresTest.db=db;OrderEditAdmissionServicePostgresTest.jdbc=db.jdbc;
        LegacyOrderEvidenceEnrollmentPostgresTest.db=db;LegacyOrderEvidenceEnrollmentPostgresTest.jdbc=db.jdbc;
        OrderPaymentEvidenceFoundationPostgresTest.db=db;OrderPaymentEvidenceFoundationPostgresTest.jdbc=db.jdbc;
        OrderEditApplicationPlanPostgresTest.db=db;
        new OrderEditAdmissionFoundationPostgresTest().runtime(info);
        reset(gateway);newStatus="requires_capture";oldCancelMode="success";abortMode="success";newFlowObservationFailures=0;foreignFlowsUnreadable=false;canceledReceivedMissing=false;oldCanceledShape=null;newFlowMetadata=null;newFlowExpiredAt=null;newFlowLostAfterOldCancel=false;oldCancelled.set(false);operation=null;
    }
    @AfterEach void stopRuntime(){
        if(db!=null)db.jdbc.update("update order_edit_runtime_control set state='STOPPED',generation_id=null,version=version+1 where id=1");
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }
    OrderEditApplicationPlanPostgresTest helper(){return new OrderEditApplicationPlanPostgresTest();}
    OrderEditExecutionService service(){return new OrderEditExecutionService(db.source,gateway,CONNECTION,finance);}
    UUID accepted(OrderEditAdmissionServicePostgresTest.Fixture f,List<Line> lines,OrderChangeRoutePolicy.Route route){
        var command=OrderEditAdmissionServicePostgresTest.tx(()->{
            var read=new JdbcOrderPaymentEvidenceReader(db.jdbc).readLocked(f.order());
            var request=new Request(f.order(),read.facts().current().contentRevision(),lines);
            var now=db.jdbc.queryForObject("select timezone('Asia/Tokyo',clock_timestamp())",java.time.LocalDateTime.class);
            var offers=db.jdbc.query("select p.id,p.name,c.id,c.name,p.price,t.id,t.code,t.name,t.tax_rate,(p.active and c.active and t.active) from products p join categories c on c.id=p.category_id join tax_categories t on t.id=p.tax_category_id order by p.id",
                (r,n)->new Offer(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4),r.getInt(5),r.getLong(6),r.getString(7),r.getString(8),OrderContentSnapshotCodec.taxRateBasisPoints(r.getBigDecimal(9)),r.getBoolean(10)));
            var calculated=new OrderEditCandidateCalculator().calculateForAdmission(OrderEditCandidateSources.context(read,f.customer(),now),request,offers);
            assertThat(calculated.route()).isEqualTo(route);
            return new OrderEditAdmissionService.Command(f.customer(),UUID.randomUUID(),request,calculated.candidate());
        });
        var result=new OrderEditAdmissionService(db.source).submit(command);
        assertThat(result.outcome()).isEqualTo(OrderEditAdmissionService.Outcome.ACCEPTED);return result.admissionId();
    }
    void mockTransport(OrderEditAdmissionServicePostgresTest.Fixture f){
        oldFlow=db.jdbc.queryForObject("select provider_payment_id from payments where id=?",String.class,f.payment());
        when(gateway.observeOrderAuthorization(any())).thenAnswer(call->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return MockOrderAuthorizationTransport.observe(call.getArgument(0));
        });
        when(gateway.sendOrderChangeRequest(any())).thenAnswer(call->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            var saved=((OrderChangeRequestSender.Dispatch)call.getArgument(0)).request();var request=saved.httpRequest();
            if(foreignFlowsUnreadable&&request.orderId()!=f.order())throw new PaymentGatewayException("foreign order in a shared test database");
            assertThat(db.jdbc.queryForObject("select request_body from order_change_financial_requests where id=?",byte[].class,saved.id())).isEqualTo(request.body());
            int positivePlans=db.jdbc.queryForObject("select count(*) from order_edit_inventory_plans p join order_edit_admissions a on a.id=p.admission_id join order_change_operations o on o.order_id=a.order_id and o.submission_key=a.submission_key where o.id=? and p.reserve_quantity>0",Integer.class,request.operationId());
            assertThat(db.jdbc.queryForObject("select count(*) from order_edit_inventory_plans where operation_id=? and reserve_quantity>0 and reservation_state='HELD'",Integer.class,request.operationId())).isEqualTo(positivePlans);
            operation=request.operationId();newFlow="pfw_f125_"+operation;
            if("CREATE".equals(request.kind())){afterAmount=request.amount();return observation(newFlow,"requires_payment_method",afterAmount,Map.of());}
            if("NEW_ABORT".equals(request.kind())){
                newStatus="canceled";
                if("lost".equals(abortMode)){newFlowObservationFailures=1;throw new PaymentGatewayException("lost abort response");}
                return observation(newFlow,"canceled",afterAmount,Map.of());
            }
            assertThat(request.kind()).isEqualTo("OLD_CANCEL");assertThat(request.amount()).isEqualTo(6000);
            if("unknown".equals(oldCancelMode))throw new PaymentGatewayException("lost cancel response");
            // PAY.JP cancels the original authorization, but the response is lost.
            if("lost".equals(oldCancelMode)){oldCancelled.set(true);throw new PaymentGatewayException(PaymentGatewayErrorCategory.TRANSPORT_RESULT_UNKNOWN,null,null,true);}
            if(newFlowLostAfterOldCancel)newStatus="canceled";
            if("failed".equals(oldCancelMode))throw new PaymentGatewayException(PaymentGatewayErrorCategory.OTHER_HTTP_ERROR,400,"rejected",false);
            oldCancelled.set(true);return observation(oldFlow,"canceled",6000,Map.of());
        });
        when(gateway.observeOrderChangeFlow(anyString())).thenAnswer(call->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();String flow=call.getArgument(0);
            if(flow.equals(oldFlow)){
                if(oldCancelled.get()&&oldCanceledShape!=null){
                    String[] shape=oldCanceledShape.split(",");var fields=new LinkedHashMap<String,Object>();
                    fields.put("amount_received",shape[0].equals("NULL")?null:shape[0].equals("MISSING")?MISSING:Integer.valueOf(shape[0]));
                    fields.put("amount_capturable",shape[1].equals("FULL")?6000:Integer.valueOf(shape[1]));
                    return observation(flow,"canceled",6000,Map.of(),fields);
                }
                return observation(flow,oldCancelled.get()?"canceled":"requires_capture",6000,Map.of());
            }
            if(foreignFlowsUnreadable&&!flow.equals(newFlow))throw new PaymentGatewayException("foreign flow in a shared test database");
            assertThat(flow).isEqualTo(newFlow);
            if(newFlowObservationFailures>0){
                if(newFlowObservationFailures!=Integer.MAX_VALUE)newFlowObservationFailures--;
                throw new PaymentGatewayException("new flow unreadable");
            }
            var metadata=newFlowMetadata!=null?newFlowMetadata:Map.<String,Object>of("order_id",Long.toString(f.order()),"order_change_operation_id",operation.toString());
            var fields=new LinkedHashMap<String,Object>();if(newFlowExpiredAt!=null)fields.put("expired_at",newFlowExpiredAt);
            return observation(flow,newStatus,afterAmount,metadata,fields);
        });
    }
    /** A field value that removes the field from the observed JSON. */
    static final Object MISSING=new Object();
    PayJpPaymentFlowObservation observation(String flow,String status,int amount,Map<String,Object> metadata){return observation(flow,status,amount,metadata,Map.of());}
    /** {@code overrides} replace the generated fields ({@link #MISSING} removes one). */
    PayJpPaymentFlowObservation observation(String flow,String status,int amount,Map<String,Object> metadata,Map<String,Object> overrides){
        var fields=new LinkedHashMap<String,Object>();fields.put("id",flow);fields.put("status",status);fields.put("amount",amount);
        fields.put("currency","jpy");fields.put("capture_method","manual");fields.put("livemode",false);fields.put("metadata",metadata);
        // PAY.JP returns amount_received=null for a canceled authorization (Feature156, test mode); 0 elsewhere here.
        if(!(status.equals("canceled")&&canceledReceivedMissing))fields.put("amount_received",status.equals("canceled")?null:0);Integer capturable=null;
        if(status.equals("requires_capture"))capturable=amount;else if(status.equals("canceled"))capturable=0;
        fields.put("amount_capturable",capturable);
        if(status.equals("canceled"))fields.put("canceled_at","2026-01-01T00:00:00Z"); // PAY.JP sets it on every canceled flow
        overrides.forEach((name,value)->{if(value==MISSING)fields.remove(name);else fields.put(name,value);});
        var mapper=tools.jackson.databind.json.JsonMapper.builder().build();var raw=mapper.readTree(mapper.writeValueAsString(fields));
        return mapper.treeToValue(raw,PayJpPaymentFlowObservation.class).withOldCancellationEvidence(OldAuthorizationCancellationEvidence.fromJson(raw,CONNECTION));
    }
    void assertOriginalContent(OrderEditAdmissionServicePostgresTest.Fixture f){
        assertThat(db.jdbc.queryForObject("select content_revision from orders where id=?",Integer.class,f.order())).isZero();
        assertThat(db.jdbc.queryForObject("select active_payment_id from orders where id=?",Long.class,f.order())).isEqualTo(f.payment());
        assertThat(db.jdbc.queryForObject("select count(*) from order_content_change_histories where order_id=?",Integer.class,f.order())).isZero();
    }
    void assertHeld(UUID id){assertThat(db.jdbc.queryForList("select reservation_state from order_edit_inventory_plans where admission_id=? and reserve_quantity>0",String.class,id)).isNotEmpty().containsOnly("HELD");}

    @Test void mixedDeletionAndNewItemCompleteThroughRealFinanceAndReplayWithoutPosts(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        byte[] baseline=db.jdbc.queryForObject("select financial_canonical from order_edit_admissions where id=?",byte[].class,id);
        var execution=service();var result=execution.execute(id);assertThat(result.status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
        assertThat(db.jdbc.queryForObject("select total_amount from orders where id=?",Integer.class,f.order())).isEqualTo(7000);
        assertThat(db.jdbc.queryForObject("select count(*) from order_items where id=?",Integer.class,f.item())).isZero();
        assertThat(db.jdbc.queryForObject("select stock from products where id=?",Integer.class,f.product())).isEqualTo(102);
        assertThat(db.jdbc.queryForObject("select stock from products where id=?",Integer.class,added)).isEqualTo(99);
        assertThat(db.jdbc.queryForObject("select origin_kind from order_payment_evidence_epochs where origin_operation_id=?",String.class,result.operationId())).isEqualTo("REAUTH_COMPLETED");
        assertThat(db.jdbc.queryForObject("select status from payment_transactions where order_change_operation_id=? and purpose='ORDER_CHANGE_OLD_AUTH_CANCEL'",String.class,result.operationId())).isEqualTo("SUCCEEDED");
        assertThat(db.jdbc.queryForObject("select financial_canonical from order_edit_admissions where id=?",byte[].class,id)).isEqualTo(baseline);
        var read=OrderEditAdmissionServicePostgresTest.tx(()->new JdbcOrderPaymentEvidenceReader(db.jdbc).readLocked(f.order()));assertThat(read.decision().locallyVerified()).isTrue();
        assertThat(execution.execute(id)).isEqualTo(result);assertThat(execution.recover(id)).isEqualTo(result);
        verify(gateway,times(2)).sendOrderChangeRequest(any());verify(gateway,times(2)).observeOrderAuthorization(any());
    }
    @Test void exactAuthorizationCeilingRetainsAuthorizationWithoutPost(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,6000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.RETAIN_AUTH);mockTransport(f);
        assertThat(service().execute(id).status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
        verify(gateway,never()).sendOrderChangeRequest(any());
        assertThat(db.jdbc.queryForObject("select active_payment_id from orders where id=?",Long.class,f.order())).isEqualTo(f.payment());
    }
    @Test void reauthorizationAfterRetainedDecreaseCancelsOriginalAmountAtCurrentBaseRevision(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);mockTransport(f);
        UUID retained=accepted(f,List.of(new Line(f.item(),f.product(),1)),OrderChangeRoutePolicy.Route.RETAIN_AUTH);
        assertThat(service().execute(retained).status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
        assertThat(db.jdbc.queryForObject("select total_amount from orders where id=?",Integer.class,f.order())).isEqualTo(3550);
        long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);
        var applied=service().execute(id);assertThat(applied.status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
        var cancel=db.jdbc.queryForMap("select amount,order_content_revision from payment_transactions where order_change_operation_id=? and purpose='ORDER_CHANGE_OLD_AUTH_CANCEL'",applied.operationId());
        assertThat(((Number)cancel.get("amount")).intValue()).isEqualTo(6000);
        assertThat(((Number)cancel.get("order_content_revision")).intValue()).isEqualTo(1);
        assertThat(db.jdbc.queryForObject("select order_content_revision from payment_transactions where id=?",Integer.class,f.auth())).isZero();
        assertThat(db.jdbc.queryForObject("select content_revision from orders where id=?",Integer.class,f.order())).isEqualTo(2);
        verify(gateway,times(2)).sendOrderChangeRequest(any());
    }
    @Test void insufficientStockCannotCreateFinancialRequestOrPost(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);db.jdbc.update("update products set stock=0 where id=?",added);mockTransport(f);
        assertThat(service().execute(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);assertOriginalContent(f);
        verify(gateway,never()).sendOrderChangeRequest(any());
        assertThat(db.jdbc.queryForObject("select count(*) from order_change_financial_requests where order_id=?",Integer.class,f.order())).isZero();
    }
    @ParameterizedTest @ValueSource(strings={"canceled","processing"})
    void failedOrUnsettledNewAuthorizationNeverCancelsOldAuthorization(String status){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);newStatus=status;
        var execution=service();assertThat(execution.execute(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);assertOriginalContent(f);
        assertThat(db.jdbc.queryForObject("select count(*) from order_change_financial_requests where order_id=? and request_kind='OLD_CANCEL'",Integer.class,f.order())).isZero();
        if(status.equals("canceled")){assertThat(db.jdbc.queryForObject("select stock from products where id=?",Integer.class,added)).isEqualTo(100);
            assertThat(db.jdbc.queryForList("select reservation_state from order_edit_inventory_plans where admission_id=? and reserve_quantity>0",String.class,id)).containsOnly("RELEASED");}
        else assertHeld(id);
        execution.execute(id);verify(gateway,times(1)).sendOrderChangeRequest(any());
    }
    @ParameterizedTest @ValueSource(strings={"failed","unknown"})
    void failedOrUnknownOldCancelKeepsHoldAndNeverReposts(String mode){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);oldCancelMode=mode;
        var execution=service();assertThat(execution.execute(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);assertOriginalContent(f);assertHeld(id);
        execution.execute(id);execution.reconcile(id);assertOriginalContent(f);assertHeld(id);verify(gateway,times(2)).sendOrderChangeRequest(any());
    }
    @Test void unknownCreateResponseKeepsHoldAndDoesNotRetryPost(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        doThrow(new PaymentGatewayException("lost create response")).when(gateway).sendOrderChangeRequest(any());
        var execution=service();assertThat(execution.execute(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);assertHeld(id);assertOriginalContent(f);
        execution.execute(id);execution.reconcile(id);verify(gateway,times(1)).sendOrderChangeRequest(any());assertHeld(id);
    }
    @Test void retiredOwnerCannotPrepareOrDispatchFinancialPost(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        var controls=new OrderEditExecutionCoordinator(db.source);var claim=new OrderEditExecution.Claim(id,UUID.randomUUID(),0);
        var claimed=controls.claim(claim);assertThat(claimed.outcome()).isEqualTo(OrderEditExecution.Outcome.RECORDED);
        var owner=new OrderEditApplicationPlan.Ownership(id,claim.attemptId(),claimed.view().token(),claimed.view().version());
        var applications=new OrderEditApplicationTransactions(db.source,CONNECTION);var prepared=applications.prepare(owner);
        UUID op=applications.initializeReauthorization(prepared,MockOrderAuthorizationTransport.observe(prepared.expected()));
        var view=financeTransactions.prepareForOrderEdit(f.order(),op,owner);assertThat(view.createRequest()).isNotNull();
        assertThat(financeTransactions.issueBrowserConfirmation(f.order(),op,null)).isFalse();
        assertThat(controls.resolve(new OrderEditExecution.Resolution(id,UUID.randomUUID(),owner.attemptId(),owner.token(),owner.controlVersion(),OrderEditExecution.Disposition.UNKNOWN,"TEST_OWNER_RETIRED")).outcome()).isEqualTo(OrderEditExecution.Outcome.RECORDED);
        assertThatThrownBy(()->financeTransactions.prepareForOrderEdit(f.order(),op,owner)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->new OrderChangeRequestSender(requestStore,gateway,manager).send(view.createRequest(),owner)).isInstanceOf(RuntimeException.class);
        assertThat(db.jdbc.queryForObject("select state from order_change_request_dispatches where request_id=?",String.class,view.createRequest())).isEqualTo("READY");
        verify(gateway,never()).sendOrderChangeRequest(any());assertHeld(id);assertOriginalContent(f);
        // The old owner remains fenced; a new explicit recovery may consume only READY first-send eligibility.
        var recovered=resumeAfterPolicyDelay(id);assertThat(recovered.status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
        verify(gateway,times(2)).sendOrderChangeRequest(any());
    }
    @Test void applicationFailureAfterConfirmedFinanceRollsBackContentAndPreservesHold(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        db.jdbc.execute("create function test_f3_corrupt_epoch() returns trigger language plpgsql as $$ begin if NEW.origin_kind='REAUTH_COMPLETED' then NEW.evidence_digest=decode(repeat('00',32),'hex'); end if; return NEW; end; $$");
        db.jdbc.execute("create trigger zz_test_f3_corrupt_epoch before insert on order_payment_evidence_epochs for each row execute function test_f3_corrupt_epoch()");
        try{assertThat(service().execute(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);assertOriginalContent(f);assertHeld(id);
            assertThat(db.jdbc.queryForObject("select state from order_change_operations where id=?",String.class,operation)).isEqualTo("COMMIT_PENDING");
            assertThat(db.jdbc.queryForObject("select status from payments where id=?",String.class,f.payment())).isEqualTo("CANCELLED");
            assertThat(db.jdbc.queryForObject("select count(*) from order_payment_evidence_epochs where origin_operation_id=?",Integer.class,operation)).isZero();
            verify(gateway,times(2)).sendOrderChangeRequest(any());
        }finally{db.jdbc.execute("drop trigger zz_test_f3_corrupt_epoch on order_payment_evidence_epochs");db.jdbc.execute("drop function test_f3_corrupt_epoch()");}
    }
    @Test void committedReauthorizationWithLostApplyResponseRecoversWithoutAnotherPost(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        var lost=new AtomicBoolean();
        var commitManager=new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.source){
            @Override protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status){
                boolean applied=Boolean.TRUE.equals(db.jdbc.queryForObject("select exists(select 1 from order_edit_execution_attempt_results where admission_id=? and disposition='APPLIED')",Boolean.class,id));
                super.doCommit(status);
                if(applied&&lost.compareAndSet(false,true))throw new org.springframework.transaction.TransactionSystemException("lost reauthorization apply commit response");
            }
        };
        var execution=new OrderEditExecutionService(db.source,gateway,CONNECTION,commitManager,finance);
        var result=execution.execute(id);assertThat(lost).isTrue();assertThat(result.status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
        assertThat(execution.recover(id)).isEqualTo(result);assertThat(execution.execute(id)).isEqualTo(result);
        assertThat(db.jdbc.queryForObject("select count(*) from order_edit_execution_attempt_results where admission_id=? and disposition='APPLIED'",Integer.class,id)).isEqualTo(1);
        verify(gateway,times(2)).sendOrderChangeRequest(any());verify(gateway,times(2)).observeOrderAuthorization(any());
    }
    @Test void concurrentExecutionCannotClaimOrSendTwice() throws Exception {
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var first=new AtomicBoolean(true);
        doAnswer(call->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            if(first.compareAndSet(true,false)){entered.countDown();assertThat(release.await(10,TimeUnit.SECONDS)).isTrue();}
            return MockOrderAuthorizationTransport.observe(call.getArgument(0));
        }).when(gateway).observeOrderAuthorization(any());
        var pool=Executors.newSingleThreadExecutor();
        try{var running=pool.submit(()->service().execute(id));assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
            assertThat(service().execute(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);
            release.countDown();assertThat(running.get(20,TimeUnit.SECONDS).status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
            assertThat(db.jdbc.queryForObject("select count(*) from order_edit_execution_attempt_results where admission_id=? and disposition='APPLIED'",Integer.class,id)).isEqualTo(1);
            verify(gateway,times(2)).sendOrderChangeRequest(any());
        }finally{release.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(10,TimeUnit.SECONDS)).isTrue();}
    }
    @Test void revisionMutationDuringInitialGetPreventsEveryFinancialPost(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        doAnswer(call->{
            var observed=MockOrderAuthorizationTransport.observe(call.getArgument(0));
            db.jdbc.update("update orders set content_revision=content_revision+1 where id=?",f.order());return observed;
        }).when(gateway).observeOrderAuthorization(any());
        assertThat(service().execute(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);
        assertThat(db.jdbc.queryForObject("select count(*) from order_change_financial_requests where order_id=?",Integer.class,f.order())).isZero();
        assertThat(db.jdbc.queryForObject("select count(*) from order_change_operations where order_id=?",Integer.class,f.order())).isZero();
        verify(gateway,never()).sendOrderChangeRequest(any());
    }
    @Test void duplicateAndReverseFinancialObservationsAfterCompletionCannotChangeBusiness(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        var result=service().execute(id);assertThat(result.status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
        String before=OrderEditAdmissionServicePostgresTest.business(f);
        assertThat(finance.reconcile(f.order(),result.operationId()).state()).isEqualTo("COMPLETED");
        assertThat(financeTransactions.cancellation(f.order(),result.operationId(),false,observation(oldFlow,"canceled",6000,Map.of())).state()).isEqualTo("COMPLETED");
        assertThat(financeTransactions.authorization(f.order(),result.operationId(),observation(newFlow,"requires_capture",afterAmount,
            Map.of("order_id",Long.toString(f.order()),"order_change_operation_id",result.operationId().toString()))).state()).isEqualTo("COMPLETED");
        assertThat(finance.reconcile(f.order(),result.operationId()).state()).isEqualTo("COMPLETED");
        assertThat(OrderEditAdmissionServicePostgresTest.business(f)).isEqualTo(before);
        assertThat(service().recover(id)).isEqualTo(result);verify(gateway,times(2)).sendOrderChangeRequest(any());
    }
    @Test void mixedExistingIncreaseAndDeletionAggregateReservationsAndReleases(){
        var f=helper().twoLines();
        long second=db.jdbc.queryForObject("select product_id from order_items where order_id=? and id<>?",Long.class,f.order(),f.item());
        UUID id=accepted(f,List.of(new Line(f.item(),f.product(),3)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        var result=service().execute(id);assertThat(result.status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
        assertThat(db.jdbc.queryForObject("select total_amount from orders where id=?",Integer.class,f.order())).isEqualTo(9000);
        assertThat(db.jdbc.queryForObject("select quantity from order_items where id=?",Integer.class,f.item())).isEqualTo(3);
        assertThat(db.jdbc.queryForObject("select count(*) from order_items where order_id=?",Integer.class,f.order())).isEqualTo(1);
        assertThat(db.jdbc.queryForObject("select stock from products where id=?",Integer.class,f.product())).isEqualTo(98);
        assertThat(db.jdbc.queryForObject("select stock from products where id=?",Integer.class,second)).isEqualTo(101);
        assertThat(db.jdbc.queryForObject("select reserve_quantity from order_edit_inventory_plans where admission_id=? and product_id=?",Integer.class,id,f.product())).isEqualTo(2);
        assertThat(db.jdbc.queryForObject("select reservation_state from order_edit_inventory_plans where admission_id=? and product_id=?",String.class,id,f.product())).isEqualTo("CONSUMED");
        verify(gateway,times(2)).sendOrderChangeRequest(any());
    }
    @Test void higherPricedSameProductReplacementNeedsNoPositiveHoldAndUsesNewFormalId(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);db.jdbc.update("update products set price=7000 where id=?",f.product());
        UUID id=accepted(f,List.of(new Line(null,f.product(),1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        var result=service().execute(id);assertThat(result.status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
        assertThat(db.jdbc.queryForObject("select total_amount from orders where id=?",Integer.class,f.order())).isEqualTo(7000);
        assertThat(db.jdbc.queryForObject("select stock from products where id=?",Integer.class,f.product())).isEqualTo(101);
        long formal=db.jdbc.queryForObject("select id from order_items where order_id=?",Long.class,f.order());assertThat(formal).isNotEqualTo(f.item());
        assertThat(db.jdbc.queryForObject("select price from order_items where id=?",Integer.class,formal)).isEqualTo(7000);
        assertThat(db.jdbc.queryForObject("select count(*) from order_edit_inventory_plans where admission_id=? and reserve_quantity>0",Integer.class,id)).isZero();
        assertThat(db.jdbc.queryForObject("select count(*) from stock_movements where order_id=? and movement_type='ORDER_CHANGE_RESERVATION'",Integer.class,f.order())).isZero();
        assertThat(db.jdbc.queryForObject("select count(*) from stock_movements where order_id=? and movement_type='ORDER_CHANGE_RELEASE' and quantity=1",Integer.class,f.order())).isEqualTo(1);
        verify(gateway,times(2)).sendOrderChangeRequest(any());
    }
    @ParameterizedTest @ValueSource(strings={"requires_capture","canceled"})
    void directFinancialAndApplicationTransactionsPreserveAtomicBoundary(String state){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);newStatus=state;
        var controls=new OrderEditExecutionCoordinator(db.source);var claim=new OrderEditExecution.Claim(id,UUID.randomUUID(),0);var claimed=controls.claim(claim);
        assertThat(claimed.outcome()).isEqualTo(OrderEditExecution.Outcome.RECORDED);
        var owner=new OrderEditApplicationPlan.Ownership(id,claim.attemptId(),claimed.view().token(),claimed.view().version());
        var application=new OrderEditApplicationTransactions(db.source,CONNECTION);var prepared=application.prepare(owner);
        UUID op=application.initializeReauthorization(prepared,MockOrderAuthorizationTransport.observe(prepared.expected()));
        var view=finance.advanceForOrderEdit(f.order(),op,owner);
        if(state.equals("canceled")){assertThat(view.state()).isEqualTo("ABORTED");assertThat(db.jdbc.queryForObject("select stock from products where id=?",Integer.class,added)).isEqualTo(100);return;}
        assertThat(view.state()).isEqualTo("COMMIT_PENDING");
        var ready=application.prepareReauthorized(owner,op);var result=application.apply(ready,MockOrderAuthorizationTransport.observe(ready.expected()));
        assertThat(result.snapshot().totalAmount()).isEqualTo(7000);
    }

    @Test void committedOldCancelRequestBeforeSendCanResumeWithNewOwnerWithoutRepostingCreate(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        var controls=new OrderEditExecutionCoordinator(db.source);var claim=new OrderEditExecution.Claim(id,UUID.randomUUID(),0);var claimed=controls.claim(claim);
        var owner=new OrderEditApplicationPlan.Ownership(id,claim.attemptId(),claimed.view().token(),claimed.view().version());
        var application=new OrderEditApplicationTransactions(db.source,CONNECTION);var prepared=application.prepare(owner);
        UUID op=application.initializeReauthorization(prepared,MockOrderAuthorizationTransport.observe(prepared.expected()));
        var ready=financeTransactions.prepareForOrderEdit(f.order(),op,owner);
        var created=new OrderChangeRequestSender(requestStore,gateway,manager).send(ready.createRequest(),owner);
        financeTransactions.attachFlow(f.order(),op,created.id());
        var authorized=observation(created.id(),"requires_capture",7000,Map.of("order_id",Long.toString(f.order()),"order_change_operation_id",op.toString()));
        financeTransactions.authorization(f.order(),op,authorized);
        var decided=financeTransactions.decideForOrderEdit(f.order(),op,authorized,observation(oldFlow,"requires_capture",6000,Map.of()),owner);
        assertThat(decided.state()).isEqualTo("OLD_CANCEL_PENDING");
        // A pre-send webhook/GET must not consume READY as an unknown cancellation.
        assertThat(financeTransactions.cancellation(f.order(),op,false,observation(oldFlow,"requires_capture",6000,Map.of())).state()).isEqualTo("OLD_CANCEL_PENDING");
        assertThat(db.jdbc.queryForObject("select state from order_change_request_dispatches where request_id=?",String.class,decided.oldCancelRequest())).isEqualTo("READY");
        assertThat(controls.resolve(new OrderEditExecution.Resolution(id,UUID.randomUUID(),owner.attemptId(),owner.token(),owner.controlVersion(),OrderEditExecution.Disposition.UNKNOWN,"LOST_DECISION_COMMIT_RESPONSE")).outcome()).isEqualTo(OrderEditExecution.Outcome.RECORDED);
        assertThat(resumeAfterPolicyDelay(id).status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
        verify(gateway,times(2)).sendOrderChangeRequest(any());
    }

    // Feature129-B: the candidate query must not pick up ordinary in-flight admissions that have no
    // NOT_ADOPTED final decision yet (the overwhelming common case). A full end-to-end proof that a real
    // deadline passage later triggers cancellation is not covered here: the fixture only offers a binary
    // +/-2 day change_deadline_at, and an owned order's business state (including that column) is
    // immutable once accepted (f125_reauth_assert_current rejects any change made outside the owned
    // reauthorization flow), so the deadline cannot be shortened after fixture setup without either a real
    // 2-day wait or risking the shared fixture helper. See docs/feature129/not-adopted-cancellation.md.
    @Test void reconciliationLeavesOrdinaryInFlightAdmissionsAlone(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        newStatus="processing"; // still in flight; no final decision exists, so reconcileDue must ignore it
        var execution=service();
        assertThat(execution.execute(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);
        assertHeld(id);
        var reconciliation=new OrderEditNotAdoptedReconciliationService(db.jdbc,execution);
        clearInvocations(gateway);
        assertThat(reconciliation.reconcileDue(100)).isZero();verifyNoInteractions(gateway);
        assertHeld(id);
    }

    // Feature130-A: a held owned admission blocks shipping, so the administrator hold list must show it
    // (before the deadline too, since RECOVERY_PENDING/REVIEW_REQUIRED never clear without further work).
    @Test void holdListShowsHeldOwnedAdmissionBeforeTheDeadline(){
        var holds=new com.example.ecsite.service.orderchange.AdminOrderHoldViewService(db.jdbc,java.time.Duration.ofMinutes(30));
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        doThrow(new PaymentGatewayException("lost create response")).when(gateway).sendOrderChangeRequest(any());
        assertThat(service().execute(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);assertHeld(id);
        String execution=db.jdbc.queryForObject("select execution_state from order_edit_admissions where id=?",String.class,id);
        assertThat(execution).isIn("RECOVERY_PENDING","REVIEW_REQUIRED");
        var admissionItems=holds.listForOrder(f.order()).stream()
            .filter(i->i.kind()==com.example.ecsite.service.orderchange.AdminOrderHoldViewService.Kind.ADMISSION).toList();
        assertThat(admissionItems).singleElement().satisfies(item->{
            assertThat(item.referenceId()).isEqualTo(id);assertThat(item.state()).isEqualTo(execution);
            assertThat(item.admissionState()).isEqualTo("ACCEPTED");
            assertThat(item.category()).isEqualTo(execution.equals("REVIEW_REQUIRED")
                ?com.example.ecsite.service.orderchange.AdminOrderHoldViewService.Category.EDIT_REVIEW_REQUIRED
                :com.example.ecsite.service.orderchange.AdminOrderHoldViewService.Category.EDIT_RECOVERY_PENDING);
            assertThat(item.linkedOperationState()).isNotNull();assertThat(item.stale()).isFalse();
        });
    }
    @Test void holdListOmitsCompletedOwnedAdmission(){
        var holds=new com.example.ecsite.service.orderchange.AdminOrderHoldViewService(db.jdbc,java.time.Duration.ofMinutes(30));
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        assertThat(service().execute(id).status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
        assertThat(holds.listForOrder(f.order())).isEmpty();
    }

    String operationState(UUID op){return db.jdbc.queryForObject("select state from order_change_operations where id=?",String.class,op);}

    // ---- Feature154-D2: owned-change coverage of the removed legacy reauthorization tests ----

    /** G1: a canceled original authorization is accepted with a null or 0 received amount, whatever is still shown as
     * capturable; the change completes after a lost cancel response with exactly one cancel POST. */
    @ParameterizedTest @org.junit.jupiter.params.provider.CsvSource({"0,0","NULL,FULL","NULL,0","0,FULL"})
    void oldCancellationObservedShapesConvergeWithoutReposting(String received,String capturable){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        oldCancelMode="lost";oldCanceledShape=received+","+capturable;
        var execution=service();execution.execute(id);
        for(int i=0;i<5&&!"COMPLETED".equals(operationState(operation));i++){waitForRetryWindow(id);execution.reconcile(id);}
        assertThat(operationState(operation)).isEqualTo("COMPLETED");
        assertThat(db.jdbc.queryForObject("select status from payments where id=?",String.class,f.payment())).isEqualTo("CANCELLED");
        assertThat(db.jdbc.queryForObject("select active_payment_id from orders where id=?",Long.class,f.order())).isNotEqualTo(f.payment());
        assertThat(db.jdbc.queryForObject("select total_amount from orders where id=?",Integer.class,f.order())).isEqualTo(afterAmount);
        assertThat(db.jdbc.queryForList("select reservation_state from order_edit_inventory_plans where admission_id=? and reserve_quantity>0",String.class,id)).containsOnly("CONSUMED");
        verify(gateway,times(2)).sendOrderChangeRequest(any()); // CREATE and one OLD_CANCEL
    }
    /** G1: without the received-amount field the cancel is not proven: the switch stays decided, nothing is applied
     * and nothing is sent again. */
    @Test void canceledOldAuthorizationWithoutAReceivedAmountIsReviewedAndNeverReposted(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        oldCancelMode="lost";oldCanceledShape="MISSING,0";
        var execution=service();execution.execute(id);
        for(int i=0;i<3;i++){waitForRetryWindow(id);execution.reconcile(id);}
        assertThat(operationState(operation)).isEqualTo("MANUAL_REVIEW");
        assertThat(db.jdbc.queryForObject("select switch_decided_at is not null from order_change_operations where id=?",Boolean.class,operation)).isTrue();
        assertThat(db.jdbc.queryForObject("select status from payments where id=?",String.class,f.payment())).isEqualTo("AUTHORIZED");
        assertOriginalContent(f);assertHeld(id);
        verify(gateway,times(2)).sendOrderChangeRequest(any());
    }
    /** G2: an owned change in manual review is not reopened by a later GET, whatever PAY.JP reports. */
    @Test void manualReviewIsNotReopenedByLaterProviderEvidence(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        newFlowMetadata=Map.of("order_id",Long.toString(f.order()),"order_change_operation_id",UUID.randomUUID().toString());
        service().execute(id);assertThat(operationState(operation)).isEqualTo("MANUAL_REVIEW");
        newFlowMetadata=null;clearInvocations(gateway);
        assertThat(finance.reconcile(f.order(),operation).state()).isEqualTo("MANUAL_REVIEW");
        var proper=observation(newFlow,"requires_capture",afterAmount,Map.of("order_id",Long.toString(f.order()),"order_change_operation_id",operation.toString()));
        assertThat(financeTransactions.authorization(f.order(),operation,proper).state()).isEqualTo("MANUAL_REVIEW");
        verifyNoInteractions(gateway);assertOriginalContent(f);assertHeld(id);
    }
    /** G3: the new authorization is gone after the original one was canceled: the order is never switched to it, and
     * the change stays held (stock and shipping) for an administrator. */
    @Test void lostNewAuthorizationAfterTheOldCancelHoldsTheOrderForReview(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        newFlowLostAfterOldCancel=true;
        // The read of the new authorization that precedes the switch also sees it canceled.
        doAnswer(call->{
            OrderAuthorizationObservation.Expected expected=call.getArgument(0);
            if(!expected.flowId().equals(newFlow)||!"canceled".equals(newStatus))return MockOrderAuthorizationTransport.observe(expected);
            return MockOrderAuthorizationTransport.observeRaw(expected,"""
                {"id":"%s","status":"canceled","amount":%d,"currency":"jpy","capture_method":"manual","livemode":false,
                 "amount_received":null,"amount_capturable":0,"metadata":{"order_id":"%s","order_change_operation_id":"%s"}}
                """.formatted(newFlow,afterAmount,f.order(),operation),java.time.Clock.systemUTC(),System::nanoTime);
        }).when(gateway).observeOrderAuthorization(any());
        var execution=service();assertThat(execution.execute(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);
        for(int i=0;i<3;i++){waitForRetryWindow(id);assertThat(execution.reconcile(id).status()).isNotEqualTo(OrderEditExecutionService.Status.COMPLETED);}
        assertThat(operationState(operation)).isNotEqualTo("COMPLETED");
        assertThat(db.jdbc.queryForObject("select status from payments where id=?",String.class,f.payment())).isEqualTo("CANCELLED");
        assertThat(db.jdbc.queryForObject("select total_amount from orders where id=?",Integer.class,f.order())).isEqualTo(6000);
        assertThat(db.jdbc.queryForObject("select count(*) from order_content_change_histories where order_id=?",Integer.class,f.order())).isZero();
        assertHeld(id);assertThat(admissionBlocks(id)).isTrue();
        verify(gateway,times(2)).sendOrderChangeRequest(any());
    }
    /** G4: a new authorization carrying another change's metadata never leads to the original authorization cancel. */
    @Test void mismatchedNewFlowMetadataNeverReachesTheOldCancel(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        newFlowMetadata=Map.of("order_id",Long.toString(f.order()),"order_change_operation_id",UUID.randomUUID().toString());
        var execution=service();execution.execute(id);execution.reconcile(id);
        assertThat(operationState(operation)).isEqualTo("MANUAL_REVIEW");assertThat(oldCancelled).isFalse();
        assertThat(db.jdbc.queryForObject("select count(*) from order_change_financial_requests where operation_id=? and request_kind='OLD_CANCEL'",Integer.class,operation)).isZero();
        assertOriginalContent(f);assertHeld(id);verify(gateway,times(1)).sendOrderChangeRequest(any());
    }
    /** G6: the hold list's SQL rule for an admission matches the shipping gate's rule for every state shape. */
    @Test void holdListAdmissionRuleMatchesTheShippingGateForEveryStateShape() throws Exception {
        var blocks=OrderEditAdmissionGuard.class.getDeclaredMethod("blocks",String.class,String.class,boolean.class,boolean.class);
        blocks.setAccessible(true);
        var admissions=new ArrayList<String>(List.of("RECORDED_UNVERIFIED","UNPROVEN","ACCEPTED","REJECTED_LATE","UNKNOWN"));admissions.add(null);
        var executions=new ArrayList<String>(List.of("NOT_READY","QUEUED","OBSERVING","APPLYING","COMPLETED","FAILED_UNAPPLIED",
            "CLOSED_UNAPPLIED","REVIEW_REQUIRED","RECOVERY_PENDING","UNKNOWN"));executions.add(null);
        int compared=0;
        for(String admission:admissions)for(String execution:executions)for(boolean closed:List.of(true,false))for(boolean applied:List.of(true,false)){
            boolean sql=db.jdbc.queryForObject("select "+com.example.ecsite.service.orderchange.AdminOrderHoldViewService.ADMISSION_BLOCKS
                +" from (select ?::text admission_state,?::text execution_state,"
                +"case when ? then clock_timestamp() end closed_at,case when ? then gen_random_uuid() end applied_operation_id) a",
                Boolean.class,admission,execution,closed,applied);
            assertThat(sql).as("%s/%s closed=%s applied=%s",admission,execution,closed,applied)
                .isEqualTo((boolean)blocks.invoke(null,admission,execution,closed,applied));
            compared++;
        }
        assertThat(compared).isEqualTo(6*11*4);
    }
    /** G7: the new authorization's expiry reported by PAY.JP is recorded for it (Feature135). */
    @Test void reauthorizationRecordsTheProviderExpiryOfTheNewPayment(){
        var f=OrderEditAdmissionServicePostgresTest.fixture(false);long added=helper().product(f,7000);
        UUID id=accepted(f,List.of(new Line(null,added,1)),OrderChangeRoutePolicy.Route.REAUTHORIZE);mockTransport(f);
        newFlowExpiredAt=java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).plusDays(7).truncatedTo(java.time.temporal.ChronoUnit.MICROS).toString();
        assertThat(service().execute(id).status()).isEqualTo(OrderEditExecutionService.Status.COMPLETED);
        long next=db.jdbc.queryForObject("select new_payment_id from order_change_operations where id=?",Long.class,operation);
        var row=db.jdbc.queryForMap("select source,expires_at from payment_authorization_expiries where payment_id=?",next);
        assertThat(row).containsEntry("source","PROVIDER");
        assertThat(((java.sql.Timestamp)row.get("expires_at")).toLocalDateTime()).isEqualTo(
            java.time.OffsetDateTime.parse(newFlowExpiredAt).atZoneSameInstant(java.time.ZoneId.of("Asia/Tokyo")).toLocalDateTime());
    }

    // Feature154-D1: the 14:05 not-adopted tests moved to OrderEditDeadlinePostgresTest (moved database clock);
    // the helpers below are shared with it.
    void waitForRetryWindow(UUID id){
        db.jdbc.queryForObject("select pg_sleep(least(5,greatest(0,coalesce(extract(epoch from next_attempt_at-clock_timestamp()),0))+0.02)) from order_edit_execution_controls where admission_id=?",Object.class,id);
    }
    void assertUnwound(OrderEditAdmissionServicePostgresTest.Fixture f){
        assertThat(operationState(operation)).isEqualTo("ABORTED");
        assertThat(newStatus).isEqualTo("canceled");
        assertThat(db.jdbc.queryForObject("select count(*) from order_change_financial_requests where operation_id=? and request_kind='NEW_ABORT'",Integer.class,operation)).isOne();
        assertThat(db.jdbc.queryForObject("select count(*) from order_change_financial_requests where operation_id=? and request_kind='OLD_CANCEL'",Integer.class,operation)).isZero();
        assertThat(oldCancelled).isFalse();assertOriginalContent(f);
    }
    boolean admissionBlocks(UUID id){
        return db.jdbc.queryForObject("select "+com.example.ecsite.service.orderchange.AdminOrderHoldViewService.ADMISSION_BLOCKS
            +" from order_edit_admissions a where a.id=?",Boolean.class,id);
    }
    void assertOpenReview(UUID id){
        var admission=db.jdbc.queryForMap("select execution_state,reason_code,closed_at from order_edit_admissions where id=?",id);
        assertThat(admission.get("closed_at")).isNull();assertThat(admissionBlocks(id)).isTrue();
        assertThat(db.jdbc.queryForObject("select count(*) from order_edit_not_adopted_closures where admission_id=?",Integer.class,id)).isZero();
    }
    Object closeNotAdopted(UUID id,long version){
        return db.jdbc.queryForObject("select f125_not_adopted_close_unapplied(?,?)",UUID.class,id,version);
    }
    long controlVersion(UUID id){return db.jdbc.queryForObject("select version from order_edit_execution_controls where admission_id=?",Long.class,id);}

    OrderEditExecutionService.Result resumeAfterPolicyDelay(UUID id){
        var execution=service();var resumed=execution.reconcile(id);
        if(resumed.status()==OrderEditExecutionService.Status.HELD){
            assertThat(db.jdbc.queryForObject("select execution_state from order_edit_admissions where id=?",String.class,id)).isEqualTo("QUEUED");
            // Observe the real DB backoff; never change its clock or protected control fields.
            db.jdbc.queryForObject("select pg_sleep(greatest(0,extract(epoch from next_attempt_at-clock_timestamp()))+0.02) from order_edit_execution_controls where admission_id=?",Object.class,id);
            return execution.execute(id);
        }
        return resumed;
    }

}
