package com.example.ecsite.service.orderchange;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import com.example.ecsite.entity.*;
import com.example.ecsite.entity.Order;
import com.example.ecsite.repository.*;
import com.example.ecsite.payment.*;
import com.example.ecsite.payment.orderchange.*;
import com.example.ecsite.payment.payjp.PayJpPaymentFlowObservation;

@SpringBootTest(properties={"logging.level.root=WARN","spring.jpa.show-sql=false",
    "spring.flyway.target=107"})
@com.example.ecsite.support.CaptureConnectionTest
@org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
class OrderReauthorizationPostgresTest {
    @Autowired org.springframework.test.web.servlet.MockMvc adminMvc;
    @Autowired OrderReauthorizationService service;
    @Autowired OrderReauthorizationTransactions resultTransactions;
    @Autowired org.springframework.context.ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean OrderRepository orders;
    @Autowired UserRepository users;
    @Autowired CategoryRepository categories;
    @Autowired TaxCategoryRepository taxes;
    @Autowired ProductRepository products;
    @Autowired PaymentRepository payments;
    @Autowired PaymentTransactionRepository transactions;
    @Autowired com.example.ecsite.service.OrderStatusHistoryService histories;
    @Autowired PlatformTransactionManager manager;
    @MockitoBean PaymentGateway gateway;
    // Feature142 (V110) is newer than this schema (target 107), so no closure can exist here.
    @MockitoBean com.example.ecsite.service.unpaidclosure.UnpaidOrderClosureStore unpaidClosures;
    // Likewise Feature143 (V111).
    @MockitoBean com.example.ecsite.service.changeclosure.ChangeFlowClosureStore changeClosures;
    // Likewise Feature144 (V113).
    @MockitoBean com.example.ecsite.service.changeclosure.ExpiredChangeClosureService expiredChangeClosures;
    // Likewise Feature146 (V114).
    @MockitoBean com.example.ecsite.service.shippingstop.ShippingStopService shippingStops;
    @Autowired com.example.ecsite.service.payment.PayJpWebhookSyncService webhook;
    @Autowired com.example.ecsite.service.payment.PaymentReconciliationItemService reconciliation;
    @Autowired com.example.ecsite.service.payment.PaymentCancellationStartService cancellation;
    @Autowired com.example.ecsite.service.payment.PaymentCancellationResultService cancellationResults;
    @Autowired com.example.ecsite.service.OrderShippingPreparationService shippingPreparation;
    @Autowired com.example.ecsite.service.payment.PaymentCaptureService capture;
    @MockitoSpyBean java.time.Clock clock;
    @MockitoSpyBean OrderChangeFinancialRequestStore requestStore;
    org.mockito.stubbing.Answer<PayJpPaymentFlowObservation> transport;
    record Fixture(long order,long user,long item,long product,long oldPayment,String oldFlow){}
    <T>T tx(java.util.function.Supplier<T> body){return new TransactionTemplate(manager).execute(s->body.get());}
    Fixture fixture(){return fixture(100,2);}
    Fixture fixture(int price,int quantity){return tx(()->{
        var now=orders.findCurrentTimeInTokyo();String key=UUID.randomUUID().toString();
        var user=new User();user.setUsername("reauth-"+key);user.setPassword("unused");user.setEnabled(true);user.setCreatedAt(now);user.setUpdatedAt(now);users.saveAndFlush(user);
        var category=categories.saveAndFlush(new Category(key));var tax=taxes.findAll().getFirst();
        var product=new Product();product.setName("item");product.setPrice(900);product.setStock(20);product.setCategory(category);product.setTaxCategory(tax);products.saveAndFlush(product);
        int total=price*quantity+550;var order=new Order(user.getId(),total,now,now.plusHours(1));
        order.addItem(new OrderItem(product.getId(),"ordered",category.getId(),category.getName(),tax.getId(),tax.getCode(),tax.getName(),tax.getTaxRate(),price,quantity));
        order.addCharge(new OrderCharge(OrderChargeType.SHIPPING,"送料・梱包料",550,tax.getId(),tax.getCode(),tax.getName(),tax.getTaxRate(),10));orders.saveAndFlush(order);
        histories.record(order,null,OrderStatus.ORDERED,OrderStatusHistoryActorType.USER,user.getId(),user.getUsername(),null);
        var payment=new Payment(order,PaymentProvider.PAYJP,PaymentMethod.CARD,total,now);payment.setProviderPaymentId("pfw_"+key,now);payment.markAuthorized(now);payments.saveAndFlush(payment);
        var auth=new PaymentTransaction(payment,PaymentTransactionType.AUTHORIZE,total,0,key,now,PaymentTransactionPurpose.INITIAL_ORDER_AUTHORIZATION);auth.markSucceeded(payment.getProviderPaymentId(),now);transactions.saveAndFlush(auth);
        return new Fixture(order.getId(),user.getId(),order.getItems().getFirst().getId(),product.getId(),payment.getId(),payment.getProviderPaymentId());
    });}
    OrderChangeStore.Operation accept(Fixture f,int quantity){return LegacyOrderIncreaseFixture.accept(context,f.order(),f.user(),Map.of(f.item(),quantity));}
    final AtomicReference<String> newState=new AtomicReference<>("requires_capture");
    final AtomicBoolean oldCancelled=new AtomicBoolean();
    String newFlow;
    // PAY.JP returns amount_received=null for a canceled authorization (Feature156, seen in test mode).
    PayJpPaymentFlowObservation observation(String flow,String status,int amount,Map<String,Object> metadata){return jsonObservation(flow,status,amount,metadata,status.equals("canceled")?"NULL":"0");}
    void mockFlow(Fixture f,OrderChangeStore.Operation op){
        reset(gateway);newState.set("requires_capture");oldCancelled.set(false);newFlow="pfw_new_"+op.id();
        transport=call->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            var saved=((OrderChangeRequestSender.Dispatch)call.getArgument(0)).request();
            assertThat(jdbc.queryForObject("select request_body from order_change_financial_requests where id=?",byte[].class,saved.id())).isEqualTo(saved.httpRequest().body());
            return switch(saved.httpRequest().kind()){
                case "CREATE"->observation(newFlow,"requires_payment_method",op.afterAmount(),Map.of());
                case "OLD_CANCEL"->{oldCancelled.set(true);yield observation(f.oldFlow(),"canceled",op.beforeAmount(),Map.of());}
                case "NEW_ABORT"->{newState.set("canceled");yield observation(newFlow,"canceled",op.afterAmount(),Map.of());}
                default->throw new AssertionError();
            };
        };when(gateway.sendOrderChangeRequest(any())).thenAnswer(transport);
        when(gateway.observeOrderChangeFlow(anyString())).thenAnswer(call->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();String flow=call.getArgument(0);
            if(flow.equals(f.oldFlow()))return observation(flow,oldCancelled.get()?"canceled":"requires_capture",op.beforeAmount(),Map.of());
            assertThat(flow).isEqualTo(newFlow);
            return observation(flow,newState.get(),op.afterAmount(),Map.of("order_id",Long.toString(f.order()),"order_change_operation_id",op.id().toString()));
        });
    }
    long version(UUID op){return jdbc.queryForObject("select version from order_change_operations where id=?",Long.class,op);}
    PayJpPaymentFlowObservation newAuthorized(Fixture f,OrderChangeStore.Operation op){return observation(newFlow,"requires_capture",op.afterAmount(),Map.of("order_id",Long.toString(f.order()),"order_change_operation_id",op.id().toString()));}
    void authorizeWithoutDecision(Fixture f,OrderChangeStore.Operation op){
        mockFlow(f,op);newState.set("requires_payment_method");service.advance(f.order(),op.id());
        resultTransactions.authorization(f.order(),op.id(),newAuthorized(f,op));newState.set("requires_capture");
    }
    /** Feature135: expired_at added to requires_capture observations built by {@link #jsonObservation}. */
    String expiredAt;
    @AfterEach void clearExpiredAt(){expiredAt=null;}
    /** Feature151: database id of the permitted "shipper" administrator. */
    long shipper;
    @org.junit.jupiter.api.BeforeEach void shipperAdmin(){shipper=com.example.ecsite.support.EmergencyShippingFixtures.ensurePermittedAdmin(jdbc,"shipper").id();}
    @Test void reauthorizationRecordsTheProviderExpiryOfTheNewPayment(){
        var f=fixture();var op=accept(f,3);
        expiredAt=java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).plusDays(7).truncatedTo(java.time.temporal.ChronoUnit.MICROS).toString();
        authorizeWithoutDecision(f,op);
        long next=jdbc.queryForObject("select new_payment_id from order_change_operations where id=?",Long.class,op.id());
        assertThat(jdbc.queryForObject("select status from payments where id=?",String.class,next)).isEqualTo("AUTHORIZED");
        var row=jdbc.queryForMap("select source,expires_at from payment_authorization_expiries where payment_id=?",next);
        assertThat(row).containsEntry("source","PROVIDER");
        assertThat(((java.sql.Timestamp)row.get("expires_at")).toLocalDateTime()).isEqualTo(
            java.time.OffsetDateTime.parse(expiredAt).atZoneSameInstant(java.time.ZoneId.of("Asia/Tokyo")).toLocalDateTime());
    }
    /** Fault injection in the guarded disposable DB only, restoring the immutable trigger before the subject runs. */
    @Test void abortIntentSchemaStartsNullableWithoutBackfill(){
        assertThat(jdbc.queryForObject("select count(*) from information_schema.columns where table_schema=current_schema() and table_name='order_change_operations' and column_name='abort_requested_at' and is_nullable='YES'",Integer.class)).isEqualTo(1);
    }
    String state(UUID op){return jdbc.queryForObject("select state from order_change_operations where id=?",String.class,op);}
    PayJpPaymentFlowObservation jsonObservation(String flow,String status,int amount,Map<String,Object> metadata,String received){
        String capturable=status.equals("requires_capture")?Integer.toString(amount):status.equals("canceled")?"0":"NULL";
        return jsonObservation(flow,status,amount,metadata,received,capturable);
    }
    PayJpPaymentFlowObservation jsonObservation(String flow,String status,int amount,Map<String,Object> metadata,String received,String capturable){
        var fields=new LinkedHashMap<String,Object>();
        fields.put("id",flow);fields.put("status",status);fields.put("amount",amount);fields.put("currency","jpy");
        fields.put("capture_method","manual");fields.put("livemode",false);fields.put("metadata",metadata);
        if(expiredAt!=null&&status.equals("requires_capture"))fields.put("expired_at",expiredAt);
        if(!capturable.equals("MISSING"))fields.put("amount_capturable",capturable.equals("NULL")?null:Long.valueOf(capturable));
        if(!received.equals("MISSING"))fields.put("amount_received",received.equals("NULL")?null:Long.valueOf(received));
        var mapper=tools.jackson.databind.json.JsonMapper.builder().build();
        var raw=mapper.readTree(mapper.writeValueAsString(fields));
        var result=mapper.treeToValue(raw,PayJpPaymentFlowObservation.class);
        return result.withOldCancellationEvidence(com.example.ecsite.payment.payjp.OldAuthorizationCancellationEvidence.fromJson(raw,
            new com.example.ecsite.payment.capture.CaptureConnectionIdentity("test-capture","test-account","TEST","https://api.pay.jp")));
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "requires_payment_method,NULL", "requires_payment_method,0", "requires_payment_method,MISSING",
        "requires_confirmation,NULL", "requires_confirmation,0", "requires_confirmation,MISSING",
        "requires_action,NULL", "requires_action,0", "requires_action,MISSING",
        "processing,NULL", "processing,0", "processing,MISSING"})
    void preAuthorizationNullableReceivedWaitsWithoutCancel(String status,String received){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        var observed=jsonObservation(newFlow,status,op.afterAmount(),
            Map.of("order_id",Long.toString(f.order()),"order_change_operation_id",op.id().toString()),received);
        doReturn(observed).when(gateway).observeOrderChangeFlow(newFlow);
        assertThat(service.advance(f.order(),op.id()).state())
            .isEqualTo(status.equals("requires_action")?"REQUIRES_ACTION":"AUTHORIZING");
        assertThat(oldCancelled).isFalse();verify(gateway,times(1)).sendOrderChangeRequest(any());
        assertThat(jdbc.queryForObject("select count(*) from order_change_financial_requests where operation_id=? and request_kind<>'CREATE'",Integer.class,op.id())).isZero();
        assertThat(jdbc.queryForObject("select status from payments where id=?",String.class,f.oldPayment())).isEqualTo("AUTHORIZED");
        assertThat(jdbc.queryForObject("select active_payment_id from orders where id=?",Long.class,f.order())).isEqualTo(f.oldPayment());
        assertThat(jdbc.queryForObject("select content_revision from orders where id=?",Integer.class,f.order())).isZero();
        assertThat(jdbc.queryForObject("select state from inventory_reservations where operation_id=?",String.class,op.id())).isEqualTo("HELD");
        if(status.equals("requires_payment_method"))assertThat(resultTransactions.issueBrowserConfirmation(f.order(),op.id(),observed)).isTrue();
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"unknown_state,NULL,NEW_FLOW_EVIDENCE_MISMATCH",
        "unknown_state,0,UNCONFIRMED_AUTH_STATE", "'',NULL,NEW_FLOW_EVIDENCE_MISMATCH", "'',0,UNCONFIRMED_AUTH_STATE"})
    void unknownAndEmptyStatusNeverAuthorizeOrCancel(String status,String received,String reason){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        doReturn(jsonObservation(newFlow,status,op.afterAmount(),
            Map.of("order_id",Long.toString(f.order()),"order_change_operation_id",op.id().toString()),received))
            .when(gateway).observeOrderChangeFlow(newFlow);
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("MANUAL_REVIEW");
        assertThat(jdbc.queryForObject("select financial_review_reason from order_change_operations where id=?",String.class,op.id())).isEqualTo(reason);
        assertThat(oldCancelled).isFalse();verify(gateway,times(1)).sendOrderChangeRequest(any());
        assertThat(jdbc.queryForObject("select status from payments where id=(select new_payment_id from order_change_operations where id=?)",String.class,op.id())).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select switch_decided_at from order_change_operations where id=?",java.time.LocalDateTime.class,op.id())).isNull();
        assertThat(jdbc.queryForObject("select count(*) from order_change_financial_requests where operation_id=? and request_kind<>'CREATE'",Integer.class,op.id())).isZero();
        assertThat(jdbc.queryForObject("select active_payment_id from orders where id=?",Long.class,f.order())).isEqualTo(f.oldPayment());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"NEW_AUTHORIZATION,MISSING,NEW_FLOW_EVIDENCE_MISMATCH",
        "OLD_AUTHORIZATION,MISSING,OLD_AUTH_NOT_READY", "COMMIT,MISSING,COMMIT_AUTHORIZATION_UNAVAILABLE",
        "OLD_AUTHORIZATION,1,OLD_AUTH_NOT_READY", "OLD_AUTHORIZATION,-1,OLD_AUTH_NOT_READY",
        "COMMIT,1,COMMIT_AUTHORIZATION_UNAVAILABLE", "COMMIT,-1,COMMIT_AUTHORIZATION_UNAVAILABLE"})
    void missingOrNonzeroReceivedNeverProvesAuthorizationCancelEligibilityOrSwitch(String stage,String received,String reason){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        var metadata=Map.<String,Object>of("order_id",Long.toString(f.order()),"order_change_operation_id",op.id().toString());
        var missing=jsonObservation(newFlow,"requires_capture",op.afterAmount(),metadata,received);
        if(stage.equals("OLD_AUTHORIZATION"))doReturn(jsonObservation(f.oldFlow(),"requires_capture",op.beforeAmount(),Map.of(),received))
            .when(gateway).observeOrderChangeFlow(f.oldFlow());
        else if(stage.equals("COMMIT"))doReturn(observation(newFlow,"requires_capture",op.afterAmount(),metadata),missing)
            .when(gateway).observeOrderChangeFlow(newFlow);
        else doReturn(missing).when(gateway).observeOrderChangeFlow(newFlow);
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("MANUAL_REVIEW");
        assertThat(jdbc.queryForObject("select financial_review_reason from order_change_operations where id=?",String.class,op.id())).isEqualTo(reason);
        assertThat(oldCancelled.get()).isEqualTo(stage.equals("COMMIT"));
        verify(gateway,times(stage.equals("COMMIT")?2:1)).sendOrderChangeRequest(any());
        assertThat(jdbc.queryForObject("select content_revision from orders where id=?",Integer.class,f.order())).isZero();
        assertThat(jdbc.queryForObject("select active_payment_id from orders where id=?",Long.class,f.order())).isEqualTo(f.oldPayment());
        assertThat(jdbc.queryForObject("select state from inventory_reservations where operation_id=?",String.class,op.id())).isEqualTo("HELD");
        assertThat(jdbc.queryForObject("select count(*) from order_content_change_histories where order_id=?",Integer.class,f.order())).isZero();
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"flow","amount","currency","mode","capture",
        "metadata_missing","metadata_order_type","metadata_operation_type","received_positive","received_negative",
        "confirmation_nonzero","action_nonzero","processing_nonzero","authorized_null","canceled_null","canceled_capturable_null"})
    void invalidNewFlowEvidenceStillStopsBeforeOldCancel(String invalid){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        String status=switch(invalid){case "authorized_null"->"requires_capture";case "canceled_null","canceled_capturable_null"->"canceled";
            case "confirmation_nonzero"->"requires_confirmation";case "action_nonzero"->"requires_action";case "processing_nonzero"->"processing";default->"requires_payment_method";};
        Long received=switch(invalid){case "received_positive","confirmation_nonzero","action_nonzero","processing_nonzero"->1L;case "received_negative"->-1L;case "canceled_capturable_null"->0L;default->null;};
        Map<String,Object> metadata=new HashMap<>(Map.of("order_id",Long.toString(f.order()),"order_change_operation_id",op.id().toString()));
        if(invalid.equals("metadata_missing"))metadata=null;
        if(invalid.equals("metadata_order_type"))metadata.put("order_id",f.order());
        if(invalid.equals("metadata_operation_type"))metadata.put("order_change_operation_id",123);
        var observed=new PayJpPaymentFlowObservation(invalid.equals("flow")?"pfw_other":newFlow,status,
            invalid.equals("amount")?(long)op.afterAmount()+1:(long)op.afterAmount(),invalid.equals("currency")?"JPY":"jpy",
            received,null,invalid.equals("capture")?"automatic":"manual",invalid.equals("mode"),null,null,metadata);
        doReturn(observed).when(gateway).observeOrderChangeFlow(newFlow);
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("MANUAL_REVIEW");
        assertThat(jdbc.queryForObject("select financial_review_reason from order_change_operations where id=?",String.class,op.id())).isEqualTo("NEW_FLOW_EVIDENCE_MISMATCH");
        assertThat(oldCancelled).isFalse();
        assertThat(jdbc.queryForObject("select switch_decided_at from order_change_operations where id=?",java.time.LocalDateTime.class,op.id())).isNull();
        assertThat(jdbc.queryForObject("select count(*) from order_change_financial_requests where operation_id=? and request_kind<>'CREATE'",Integer.class,op.id())).isZero();
        service.advance(f.order(),op.id());verify(gateway,times(1)).sendOrderChangeRequest(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"NEW,NULL","OLD,NULL","BOTH,NULL","BOTH,0"})
    void fullUncapturedAuthorizationWithExplicitReceivedEvidenceSwitchesOnce(String role,String received){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        var metadata=Map.<String,Object>of("order_id",Long.toString(f.order()),"order_change_operation_id",op.id().toString());
        if(!role.equals("OLD"))doReturn(jsonObservation(newFlow,"requires_capture",op.afterAmount(),metadata,received))
            .when(gateway).observeOrderChangeFlow(newFlow);
        if(!role.equals("NEW"))doAnswer(call->jsonObservation(f.oldFlow(),oldCancelled.get()?"canceled":"requires_capture",op.beforeAmount(),Map.of(),oldCancelled.get()?"0":received))
            .when(gateway).observeOrderChangeFlow(f.oldFlow());
        int reservedStock=jdbc.queryForObject("select stock from products where id=?",Integer.class,f.product());
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select total_amount from orders where id=?",Integer.class,f.order())).isEqualTo(op.afterAmount());
        assertThat(jdbc.queryForObject("select content_revision from orders where id=?",Integer.class,f.order())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select active_payment_id from orders where id=?",Long.class,f.order())).isEqualTo(jdbc.queryForObject("select new_payment_id from order_change_operations where id=?",Long.class,op.id()));
        assertThat(jdbc.queryForObject("select state from inventory_reservations where operation_id=?",String.class,op.id())).isEqualTo("CONSUMED");
        assertThat(service.reconcile(f.order(),op.id()).state()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select stock from products where id=?",Integer.class,f.product())).isEqualTo(reservedStock);
        assertThat(jdbc.queryForObject("select count(*) from order_content_change_histories where order_id=?",Integer.class,f.order())).isEqualTo(1);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"NEW,NULL","NEW,MISSING","NEW,849","NEW,851","OLD,NULL","OLD,MISSING","OLD,749","OLD,751","COMMIT,NULL","COMMIT,MISSING","COMMIT,849","COMMIT,851"})
    void incompleteCapturableEvidenceNeverPermitsDecisionOrSwitch(String stage,String capturable){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        var metadata=Map.<String,Object>of("order_id",Long.toString(f.order()),"order_change_operation_id",op.id().toString());
        var invalid=jsonObservation(stage.equals("OLD")?f.oldFlow():newFlow,"requires_capture",stage.equals("OLD")?op.beforeAmount():op.afterAmount(),stage.equals("OLD")?Map.of():metadata,"0",capturable);
        if(stage.equals("OLD"))doReturn(invalid).when(gateway).observeOrderChangeFlow(f.oldFlow());
        else if(stage.equals("COMMIT"))doReturn(observation(newFlow,"requires_capture",op.afterAmount(),metadata),invalid).when(gateway).observeOrderChangeFlow(newFlow);
        else doReturn(invalid).when(gateway).observeOrderChangeFlow(newFlow);
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("MANUAL_REVIEW");
        assertThat(oldCancelled.get()).isEqualTo(stage.equals("COMMIT"));
        assertThat(jdbc.queryForObject("select content_revision from orders where id=?",Integer.class,f.order())).isZero();
        assertThat(jdbc.queryForObject("select active_payment_id from orders where id=?",Long.class,f.order())).isEqualTo(f.oldPayment());
        assertThat(jdbc.queryForObject("select state from inventory_reservations where operation_id=?",String.class,op.id())).isEqualTo("HELD");
    }

    @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(strings={"NEW","OLD"})
    void swappedOldAndNewFlowIdentityNeverPermitsCancel(String role){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        var metadata=Map.<String,Object>of("order_id",Long.toString(f.order()),"order_change_operation_id",op.id().toString());
        if(role.equals("NEW"))doReturn(observation(f.oldFlow(),"requires_capture",op.afterAmount(),metadata)).when(gateway).observeOrderChangeFlow(newFlow);
        else doReturn(observation(newFlow,"requires_capture",op.beforeAmount(),Map.of())).when(gateway).observeOrderChangeFlow(f.oldFlow());
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("MANUAL_REVIEW");
        assertThat(oldCancelled).isFalse();verify(gateway,times(1)).sendOrderChangeRequest(any());
        assertThat(jdbc.queryForObject("select switch_decided_at from order_change_operations where id=?",java.time.LocalDateTime.class,op.id())).isNull();
    }
    @Test void canceledMissingReceivedAfterUnknownCancelNeverSwitchesOrAutomaticallyReposts(){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);var cancelPosts=new AtomicInteger();
        doAnswer(call->{var saved=((OrderChangeRequestSender.Dispatch)call.getArgument(0)).request();
            if(saved.httpRequest().kind().equals("OLD_CANCEL")){cancelPosts.incrementAndGet();oldCancelled.set(true);throw new PaymentGatewayException(PaymentGatewayErrorCategory.TRANSPORT_RESULT_UNKNOWN,null,null,true);}
            return transport.answer(call);
        }).when(gateway).sendOrderChangeRequest(any());
        doAnswer(call->oldCancelled.get()?jsonObservation(f.oldFlow(),"canceled",op.beforeAmount(),Map.of(),"MISSING"):observation(f.oldFlow(),"requires_capture",op.beforeAmount(),Map.of()))
            .when(gateway).observeOrderChangeFlow(f.oldFlow());
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("MANUAL_REVIEW");
        assertThat(cancelPosts).hasValue(1);
        assertThat(jdbc.queryForObject("select switch_decided_at from order_change_operations where id=?",java.time.LocalDateTime.class,op.id())).isNotNull();
        assertThat(jdbc.queryForObject("select status from payments where id=?",String.class,f.oldPayment())).isEqualTo("AUTHORIZED");
        assertThat(jdbc.queryForObject("select content_revision from orders where id=?",Integer.class,f.order())).isZero();
        assertThat(jdbc.queryForObject("select state from inventory_reservations where operation_id=?",String.class,op.id())).isEqualTo("HELD");
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("MANUAL_REVIEW");
        assertThat(cancelPosts).hasValue(1);
        verify(gateway,times(2)).sendOrderChangeRequest(any()); // CREATE + one Cancel, no automatic or stopped-state retry.
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"0,0","NULL,FULL","NULL,0","0,FULL"})
    void oldCancellationObservedShapesConvergeWithoutReposting(String received,String capturable){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);var posts=new AtomicInteger();
        doAnswer(call->{var saved=((OrderChangeRequestSender.Dispatch)call.getArgument(0)).request();
            if(saved.httpRequest().kind().equals("OLD_CANCEL")){posts.incrementAndGet();oldCancelled.set(true);
                throw new PaymentGatewayException(PaymentGatewayErrorCategory.TRANSPORT_RESULT_UNKNOWN,null,null,true);}
            return transport.answer(call);
        }).when(gateway).sendOrderChangeRequest(any());
        doAnswer(call->oldCancelled.get()?jsonObservation(f.oldFlow(),"canceled",op.beforeAmount(),Map.of(),received,
            capturable.equals("FULL")?Integer.toString(op.beforeAmount()):capturable):observation(f.oldFlow(),"requires_capture",op.beforeAmount(),Map.of()))
            .when(gateway).observeOrderChangeFlow(f.oldFlow());
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("COMPLETED");
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("COMPLETED");
        assertThat(posts).hasValue(1);
        assertThat(jdbc.queryForObject("select status from payments where id=?",String.class,f.oldPayment())).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("select stock from products where id=?",Integer.class,f.product())).isEqualTo(19);
        assertThat(jdbc.queryForObject("select state from inventory_reservations where operation_id=?",String.class,op.id())).isEqualTo("CONSUMED");
        assertThat(jdbc.queryForObject("select count(*) from order_content_change_histories where order_id=?",Integer.class,f.order())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select active_payment_id from orders where id=?",Long.class,f.order())).isNotEqualTo(f.oldPayment());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "STARTED,STARTED,true","STARTED,HOLD,true","STARTED,CONFLICT,true","STARTED,COMMIT_PENDING,true","STARTED,COMPLETED,false",
        "HOLD,STARTED,false","HOLD,HOLD,true","HOLD,CONFLICT,true","HOLD,COMMIT_PENDING,true","HOLD,COMPLETED,false",
        "CONFLICT,STARTED,false","CONFLICT,HOLD,false","CONFLICT,CONFLICT,true","CONFLICT,COMMIT_PENDING,false","CONFLICT,COMPLETED,false",
        "COMMIT_PENDING,STARTED,false","COMMIT_PENDING,HOLD,false","COMMIT_PENDING,CONFLICT,false","COMMIT_PENDING,COMMIT_PENDING,true","COMMIT_PENDING,COMPLETED,true",
        "COMPLETED,STARTED,false","COMPLETED,HOLD,false","COMPLETED,CONFLICT,false","COMPLETED,COMMIT_PENDING,false","COMPLETED,COMPLETED,true"})



    @Test void switchesOnceWithoutSecondStockDecrementAndCanAcceptSecondIncrease(){
        var f=fixture();var op=accept(f,5);mockFlow(f,op);
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("COMPLETED");
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select content_revision from orders where id=?",Integer.class,f.order())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select quantity from order_items where id=?",Integer.class,f.item())).isEqualTo(5);
        assertThat(jdbc.queryForObject("select total_amount from orders where id=?",Integer.class,f.order())).isEqualTo(1050);
        assertThat(jdbc.queryForObject("select stock from products where id=?",Integer.class,f.product())).isEqualTo(17);
        assertThat(jdbc.queryForObject("select state from inventory_reservations where operation_id=?",String.class,op.id())).isEqualTo("CONSUMED");
        assertThat(jdbc.queryForObject("select count(*) from order_content_change_histories where order_id=?",Integer.class,f.order())).isEqualTo(1);
        var next=new Fixture(f.order(),f.user(),f.item(),f.product(),jdbc.queryForObject("select active_payment_id from orders where id=?",Long.class,f.order()),newFlow);
        var second=accept(next,6);mockFlow(next,second);
        assertThat(service.advance(f.order(),second.id()).state()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select content_revision from orders where id=?",Integer.class,f.order())).isEqualTo(2);
        assertThat(jdbc.queryForObject("select stock from products where id=?",Integer.class,f.product())).isEqualTo(16);
    }
    @Test void actionWaitAndCanceledNewFlowNeverCancelOriginalOrder(){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);newState.set("requires_action");
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("REQUIRES_ACTION");assertThat(oldCancelled).isFalse();
        newState.set("canceled");webhook.synchronize("payment_flow.canceled",newFlow);assertThat(state(op.id())).isEqualTo("ABORTED");
        assertThat(jdbc.queryForObject("select status from orders where id=?",String.class,f.order())).isEqualTo("ORDERED");
        assertThat(jdbc.queryForObject("select stock from products where id=?",Integer.class,f.product())).isEqualTo(20);
    }
    @Test void unknownCreateNeverAllocatesAnotherPaymentOrKey(){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        doThrow(new PaymentGatewayException(PaymentGatewayErrorCategory.SERVER_RESULT_UNKNOWN,500,null,true)).when(gateway).sendOrderChangeRequest(any());
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("MANUAL_REVIEW");
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("MANUAL_REVIEW");
        assertThat(jdbc.queryForObject("select count(*) from order_change_financial_requests where operation_id=?",Integer.class,op.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from payments where order_id=?",Integer.class,f.order())).isEqualTo(2);
        assertThat(oldCancelled).isFalse();verify(gateway,times(1)).sendOrderChangeRequest(any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value=PaymentGatewayErrorCategory.class,names={"TRANSPORT_RESULT_UNKNOWN","IDEMPOTENCY_WAIT_TIMEOUT"})
    void createTimeoutAnd409NeverRepostAfterRestart(PaymentGatewayErrorCategory category){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        doThrow(new PaymentGatewayException(category,null,null,true)).doAnswer(transport).when(gateway).sendOrderChangeRequest(any());
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("AUTH_UNKNOWN");
        var before=jdbc.queryForMap("select id,idempotency_key,request_body from order_change_financial_requests where operation_id=?",op.id());
        var restarted=new OrderReauthorizationService(resultTransactions,gateway,requestStore,manager);
        assertThat(restarted.advance(f.order(),op.id()).state()).isEqualTo("AUTH_UNKNOWN");
        verify(gateway,times(1)).sendOrderChangeRequest(any());
        assertHeldOriginal(f,op);
        assertThat(jdbc.queryForList("select d.state from order_change_request_dispatches d join order_change_financial_requests r on r.id=d.request_id where r.operation_id=?",String.class,op.id())).containsExactly("STARTED");
        var after=jdbc.queryForMap("select id,idempotency_key,request_body from order_change_financial_requests where operation_id=? and request_kind='CREATE'",op.id());
        assertThat(after.get("id")).isEqualTo(before.get("id"));assertThat(after.get("idempotency_key")).isEqualTo(before.get("idempotency_key"));assertThat(after.get("request_body")).isEqualTo(before.get("request_body"));
    }
    @Test void cancelTimeoutPreservesDecisionAndOnlyObservesAfterGrace(){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);var first=new AtomicBoolean(true);
        doAnswer(call->{var saved=((OrderChangeRequestSender.Dispatch)call.getArgument(0)).request();
            if(saved.httpRequest().kind().equals("OLD_CANCEL")&&first.getAndSet(false))throw new PaymentGatewayException(PaymentGatewayErrorCategory.TRANSPORT_RESULT_UNKNOWN,null,null,true);
            return transport.answer(call);
        }).when(gateway).sendOrderChangeRequest(any());
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("OLD_CANCEL_UNKNOWN");assertThat(oldCancelled).isFalse();
        var key=jdbc.queryForObject("select idempotency_key from order_change_financial_requests where operation_id=? and request_kind='OLD_CANCEL'",String.class,op.id());
        doReturn(op.graceUntil().plusHours(1)).when(orders).findCurrentTimeInTokyo();
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("OLD_CANCEL_UNKNOWN");
        verify(gateway,times(2)).sendOrderChangeRequest(any()); // CREATE + exactly one OLD_CANCEL
        assertHeldOriginal(f,op);
        oldCancelled.set(true); // A later external GET establishes the original Cancel succeeded.
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("COMPLETED");
        verify(gateway,times(2)).sendOrderChangeRequest(any());
        assertThat(jdbc.queryForList("select d.state from order_change_request_dispatches d join order_change_financial_requests r on r.id=d.request_id where r.operation_id=?",String.class,op.id())).containsOnly("OBSERVED");
        assertThat(jdbc.queryForObject("select idempotency_key from order_change_financial_requests where operation_id=? and request_kind='OLD_CANCEL'",String.class,op.id())).isEqualTo(key);
    }
    void assertHeldOriginal(Fixture f,OrderChangeStore.Operation op){
        assertThat(jdbc.queryForObject("select total_amount from orders where id=?",Integer.class,f.order())).isEqualTo(op.beforeAmount());
        assertThat(jdbc.queryForObject("select content_revision from orders where id=?",Integer.class,f.order())).isZero();
        assertThat(jdbc.queryForObject("select status from payments where id=?",String.class,f.oldPayment())).isEqualTo("AUTHORIZED");
        assertThat(jdbc.queryForObject("select state from inventory_reservations where operation_id=?",String.class,op.id())).isEqualTo("HELD");
    }
    @Test void abortUnknownOnlyObservesAndNeverPostsAgain(){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        // An expired candidate with a confirmed new authorization uses the existing abort path.
        doReturn(op.graceUntil().plusSeconds(1)).when(orders).findCurrentTimeInTokyo();
        doAnswer(call->{var saved=((OrderChangeRequestSender.Dispatch)call.getArgument(0)).request();
            if(saved.httpRequest().kind().equals("NEW_ABORT"))throw new PaymentGatewayException(PaymentGatewayErrorCategory.TRANSPORT_RESULT_UNKNOWN,null,null,true);
            return transport.answer(call);
        }).when(gateway).sendOrderChangeRequest(any());
        // Prepare before expiry; otherwise prepare() locally expires the RESERVED candidate.
        doReturn(op.graceUntil().minusMinutes(11)).when(orders).findCurrentTimeInTokyo();
        resultTransactions.prepare(f.order(),op.id());
        doReturn(op.graceUntil().plusSeconds(1)).when(orders).findCurrentTimeInTokyo();
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("ABORT_UNKNOWN");
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("ABORT_UNKNOWN");
        verify(gateway,times(2)).sendOrderChangeRequest(any());assertHeldOriginal(f,op);
    }
    @Test void manualReviewCannotBeAutomaticallyReopenedByGetEvidence(){
        var waiting=fixture();var candidate=accept(waiting,3);mockFlow(waiting,candidate);newState.set("requires_payment_method");
        service.advance(waiting.order(),candidate.id());
        jdbc.update("update order_change_operations set state='MANUAL_REVIEW',financial_review_reason='TEST_REVIEW' where id=?",candidate.id());
        newState.set("requires_capture");clearInvocations(gateway);
        assertThat(service.reconcile(waiting.order(),candidate.id()).state()).isEqualTo("MANUAL_REVIEW");
        assertThat(resultTransactions.authorization(waiting.order(),candidate.id(),observation(newFlow,"requires_capture",candidate.afterAmount(),Map.of("order_id",Long.toString(waiting.order()),"order_change_operation_id",candidate.id().toString()))).state()).isEqualTo("MANUAL_REVIEW");
        verifyNoInteractions(gateway);assertHeldOriginal(waiting,candidate);
    }
    @Test void webhookDuplicateAndReverseEventsDoNotRewindCompletion(){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);newState.set("requires_action");
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("REQUIRES_ACTION");
        newState.set("requires_capture");
        doReturn(jsonObservation(newFlow,"requires_capture",op.afterAmount(),Map.of("order_id",Long.toString(f.order()),"order_change_operation_id",op.id().toString()),"NULL"))
            .when(gateway).observeOrderChangeFlow(newFlow);
        reconciliation.reconcile(jdbc.queryForObject("select id from payment_transactions where order_change_operation_id=? and purpose='ORDER_CHANGE_AUTHORIZATION'",Long.class,op.id()));
        webhook.synchronize("payment_flow.requires_action",newFlow);assertThat(state(op.id())).isEqualTo("AUTHORIZED");
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("COMPLETED");
        webhook.synchronize("payment_flow.payment_failed",newFlow);webhook.synchronize("payment_flow.canceled",f.oldFlow());
        assertThat(state(op.id())).isEqualTo("COMPLETED");assertThat(jdbc.queryForObject("select status from orders where id=?",String.class,f.order())).isEqualTo("ORDERED");
    }
    @Test void switchRollbackRemainsCommitPendingAndStaleCancelCannotRewindIt(){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);String name="fail_switch_"+f.order();
        doReturn(jsonObservation(newFlow,"requires_capture",op.afterAmount(),Map.of("order_id",Long.toString(f.order()),"order_change_operation_id",op.id().toString()),"NULL"))
            .when(gateway).observeOrderChangeFlow(newFlow);
        jdbc.execute("create function "+name+"() returns trigger language plpgsql as $$begin if NEW.order_id="+f.order()+" then raise exception 'injected switch failure'; end if; return NEW; end;$$");
        jdbc.execute("create trigger "+name+" before update on order_items for each row execute function "+name+"()");
        try{
            assertThatThrownBy(()->service.advance(f.order(),op.id())).isInstanceOf(RuntimeException.class).hasStackTraceContaining("injected switch failure");
            assertThat(state(op.id())).isEqualTo("COMMIT_PENDING");
            assertThat(jdbc.queryForObject("select quantity from order_items where id=?",Integer.class,f.item())).isEqualTo(2);
            assertThat(jdbc.queryForObject("select state from inventory_reservations where operation_id=?",String.class,op.id())).isEqualTo("HELD");
            admin();assertThatThrownBy(()->com.example.ecsite.support.EmergencyShippingFixtures.start(shippingPreparation,jdbc,f.order())).hasMessageContaining("未解決");
            assertThatThrownBy(()->cancellation.start(f.order(),f.user(),"customer")).hasMessageContaining("未解決");
            assertThat(resultTransactions.cancellation(f.order(),op.id(),false,observation(f.oldFlow(),"requires_capture",750,Map.of())).state()).isEqualTo("COMMIT_PENDING");
            assertThat(resultTransactions.failed(f.order(),op.id(),false,PaymentGatewayErrorCategory.TRANSPORT_RESULT_UNKNOWN).state()).isEqualTo("COMMIT_PENDING");
        }finally{jdbc.execute("drop trigger "+name+" on order_items");jdbc.execute("drop function "+name+"()");}
        assertThat(service.reconcile(f.order(),op.id()).state()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select content_revision from orders where id=?",Integer.class,f.order())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from order_content_change_histories where order_id=?",Integer.class,f.order())).isEqualTo(1);
    }
    @Test void graceExpiryAbortsOnlyConfirmedNewAuthorization(){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);newState.set("requires_action");service.advance(f.order(),op.id());
        newState.set("requires_capture");doReturn(op.graceUntil()).when(orders).findCurrentTimeInTokyo();
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("ABORTED");assertThat(oldCancelled).isFalse();
        assertThat(jdbc.queryForObject("select active_payment_id from orders where id=?",Long.class,f.order())).isEqualTo(f.oldPayment());
        assertThat(jdbc.queryForObject("select stock from products where id=?",Integer.class,f.product())).isEqualTo(20);
    }
    // Feature156: PAY.JP reads a canceled authorization with amount_received=null. Null and 0 are the same
    // evidence; a missing field is not evidence.
    @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(strings={"NULL","0","MISSING"})
    void abortedAuthorizationAcceptsANullOrZeroReceivedAmountOnly(String received){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        doAnswer(call->{var saved=((OrderChangeRequestSender.Dispatch)call.getArgument(0)).request();
            if(saved.httpRequest().kind().equals("NEW_ABORT"))throw new PaymentGatewayException(PaymentGatewayErrorCategory.TRANSPORT_RESULT_UNKNOWN,null,null,true);
            return transport.answer(call);
        }).when(gateway).sendOrderChangeRequest(any());
        doReturn(op.graceUntil().minusMinutes(11)).when(orders).findCurrentTimeInTokyo();
        resultTransactions.prepare(f.order(),op.id());
        doReturn(op.graceUntil().plusSeconds(1)).when(orders).findCurrentTimeInTokyo();
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("ABORT_UNKNOWN");
        var metadata=Map.<String,Object>of("order_id",Long.toString(f.order()),"order_change_operation_id",op.id().toString());
        var state=resultTransactions.cancellation(f.order(),op.id(),true,jsonObservation(newFlow,"canceled",op.afterAmount(),metadata,received)).state();
        if(received.equals("MISSING")){
            assertThat(state).isEqualTo("MANUAL_REVIEW");
            assertThat(jdbc.queryForObject("select financial_review_reason from order_change_operations where id=?",String.class,op.id())).isEqualTo("CANCEL_FLOW_EVIDENCE_MISMATCH");
            return;
        }
        assertThat(state).isEqualTo("ABORTED");assertThat(oldCancelled).isFalse();
        assertThat(jdbc.queryForObject("select stock from products where id=?",Integer.class,f.product())).isEqualTo(20);
    }
    @Test void freeShippingCanReduceTotalDespiteQuantityIncrease(){
        var f=fixture();jdbc.update("update order_items set quantity=49,subtotal=4900 where id=?",f.item());
        jdbc.update("update orders set total_amount=5450,item_subtotal=4900,charge_total=550 where id=?",f.order());
        jdbc.update("update payments set amount=5450 where id=?",f.oldPayment());jdbc.update("update payment_transactions set amount=5450 where payment_id=?",f.oldPayment());
        var op=accept(f,50);mockFlow(f,op);assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select total_amount from orders where id=?",Integer.class,f.order())).isEqualTo(5000);
        assertThat(jdbc.queryForObject("select stock from products where id=?",Integer.class,f.product())).isEqualTo(19);
    }
    @Test void ordinaryCancellationUsesNewPaymentAfterSwitch(){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);service.advance(f.order(),op.id());
        var start=cancellation.start(f.order(),f.user(),"customer");
        assertThat(start.providerPaymentId()).isEqualTo(newFlow);
        assertThat(cancellationResults.apply(start.snapshot(),new CancellationResult(CancellationResultStatus.CANCELLED,newFlow)))
            .isEqualTo(com.example.ecsite.service.payment.PaymentResultApplication.APPLIED);
        assertThat(jdbc.queryForObject("select status from orders where id=?",String.class,f.order())).isEqualTo("CANCELLED");
        assertThat(cancellationResults.apply(start.snapshot(),new CancellationResult(CancellationResultStatus.CANCELLED,newFlow)))
            .isEqualTo(com.example.ecsite.service.payment.PaymentResultApplication.ALREADY_APPLIED);
    }
    void admin(){com.example.ecsite.support.EmergencyShippingFixtures.ensurePermittedAdmin(jdbc,"shipper");var actor=new com.example.ecsite.security.AdminUserDetails(shipper,"shipper","unused",true,List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN")));
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(actor,"",actor.getAuthorities()));}
    @AfterEach void cleanup(){org.springframework.security.core.context.SecurityContextHolder.clearContext();reset(orders,clock);}
    @Test void newActivePaymentShipsWithV54FixedTargetAndPendingCaptureOnlyGets(){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);service.advance(f.order(),op.id());admin();
        var deadline=jdbc.queryForObject("select change_deadline_at from orders where id=?",java.time.LocalDateTime.class,f.order());
        doReturn(deadline).when(orders).findCurrentTimeInTokyo();doReturn(deadline.atZone(java.time.ZoneId.of("Asia/Tokyo")).toInstant()).when(clock).instant();
        com.example.ecsite.support.EmergencyShippingFixtures.start(shippingPreparation,jdbc,f.order());
        when(gateway.capture(any())).thenAnswer(call->{assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(jdbc.queryForObject("select status from orders where id=?",String.class,f.order())).isEqualTo("SHIPPED");
            var request=(com.example.ecsite.payment.capture.CaptureHttpRequest)call.getArgument(0);assertThat(request.flowId()).isEqualTo(newFlow);
            return new CaptureResult(CaptureResultStatus.PENDING,newFlow,null,null);});
        assertThat(capture.captureForShipment(f.order(),shipper,"shipper",null).status()).isEqualTo(CaptureResultStatus.PENDING);
        var bytes=jdbc.queryForObject("select request_body from capture_requests where payment_id=(select active_payment_id from orders where id=?)",byte[].class,f.order());
        when(gateway.retrievePaymentFlow(newFlow)).thenReturn(new PaymentFlowState(newFlow,PaymentFlowStatus.SUCCEEDED,null,null));
        capture.captureForShipment(f.order(),shipper,"shipper",null);verify(gateway,times(1)).capture(any());
        assertThat(jdbc.queryForObject("select request_body from capture_requests where payment_id=(select active_payment_id from orders where id=?)",byte[].class,f.order())).isEqualTo(bytes);
        assertThat(jdbc.queryForObject("select status from orders where id=?",String.class,f.order())).isEqualTo("SHIPPED");
    }
    @Test void concurrentStaleCreateCannotOverwriteCompletedProgress()throws Exception{
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        var entered=new java.util.concurrent.CountDownLatch(1);var resume=new java.util.concurrent.CountDownLatch(1);var first=new AtomicBoolean(true);
        OrderChangeFinancialRequestStore target=org.springframework.test.util.AopTestUtils.getUltimateTargetObject(requestStore);
        doAnswer(call->{if(first.getAndSet(false)){entered.countDown();if(!resume.await(20,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("Dispatch test coordination timeout");}return call.callRealMethod();})
            .when(target).findForDispatch(anyLong());
        var pool=java.util.concurrent.Executors.newSingleThreadExecutor();
        try{
            var stale=pool.submit(()->service.advance(f.order(),op.id()));
            assertThat(entered.await(20,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("COMPLETED");
            resume.countDown();assertThat(stale.get(20,java.util.concurrent.TimeUnit.SECONDS).state()).isEqualTo("COMPLETED");
            assertThat(jdbc.queryForObject("select count(*) from order_content_change_histories where order_id=?",Integer.class,f.order())).isEqualTo(1);
        }finally{resume.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(20,java.util.concurrent.TimeUnit.SECONDS)).isTrue();}
    }
    @Test void lostNewAuthorizationAfterOldCancelHoldsOrderForReview(){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        doAnswer(call->{var saved=((OrderChangeRequestSender.Dispatch)call.getArgument(0)).request();var response=transport.answer(call);
            if(saved.httpRequest().kind().equals("OLD_CANCEL"))newState.set("canceled");return response;
        }).when(gateway).sendOrderChangeRequest(any());
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("MANUAL_REVIEW");
        assertThat(jdbc.queryForObject("select total_amount from orders where id=?",Integer.class,f.order())).isEqualTo(750);
        assertThat(jdbc.queryForObject("select status from payments where id=?",String.class,f.oldPayment())).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("select state from inventory_reservations where operation_id=?",String.class,op.id())).isEqualTo("HELD");
    }
    @Test void mismatchedNewFlowMetadataNeverReachesOldCancel(){
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        doReturn(observation(newFlow,"requires_capture",op.afterAmount(),Map.of("order_id",Long.toString(f.order()),"order_change_operation_id",UUID.randomUUID().toString())))
            .when(gateway).observeOrderChangeFlow(newFlow);
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("MANUAL_REVIEW");assertThat(oldCancelled).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from order_change_financial_requests where operation_id=? and request_kind='OLD_CANCEL'",Integer.class,op.id())).isZero();
    }

    // Customer withdrawal workflow: all provider boundaries below use isolated Mock HTTP evidence.
    /** Feature129-A: places the database clock {@code seconds} after the change deadline (same technique as
     * Feature128 A-2's tests), so {@code finalizeAtDeadline} can record a real NOT_ADOPTED decision. */
    void pushChangeDeadlineBack(Fixture f,OrderChangeStore.Operation op,int seconds){tx(()->{
        jdbc.update("""
            update orders set change_deadline_at=timezone('Asia/Tokyo',clock_timestamp())-make_interval(secs=>?),
              ordered_at=least(ordered_at,timezone('Asia/Tokyo',clock_timestamp())-make_interval(secs=>?)-interval '1 hour') where id=?
            """,seconds,seconds,f.order());
        var deadline=jdbc.queryForObject("select change_deadline_at from orders where id=?",java.time.LocalDateTime.class,f.order());
        jdbc.update("update order_change_operations set accepted_at=?,deadline_at=?,grace_until=? where id=?",
            deadline.minusMinutes(30),deadline,deadline.plusMinutes(10),op.id());
        return null;
    });}

    // Feature129-A: automatic SYSTEM cancellation of a new authorization that succeeds after the 14:05
    // final decision confirmed the order change as NOT_ADOPTED. No customer ever withdraws.
    @Test void feature125CheckpointEnrollsCompletedFeature124GenerationWithoutChangingHistory() {
        var f=fixture();var op=accept(f,3);mockFlow(f,op);
        assertThat(service.advance(f.order(),op.id()).state()).isEqualTo("COMPLETED");
        var before=jdbc.queryForList("select to_jsonb(h)::text from order_content_change_histories h where order_id=? order by id",String.class,f.order());
        when(gateway.observeOrderAuthorization(any())).thenAnswer(call->com.example.ecsite.payment.payjp.MockOrderAuthorizationTransport.observe(call.getArgument(0)));
        var registration=new com.example.ecsite.service.order.evidence.LegacyOrderEvidenceEnrollment(jdbc.getDataSource(),gateway,
            new com.example.ecsite.payment.capture.CaptureConnectionIdentity("test-capture","test-account","TEST","https://api.pay.jp"));
        assertThat(registration.enroll(f.order()).status()).isEqualTo(com.example.ecsite.service.order.evidence.LegacyOrderEvidenceEnrollment.Status.ENROLLED);
        assertThat(jdbc.queryForList("select to_jsonb(h)::text from order_content_change_histories h where order_id=? order by id",String.class,f.order())).isEqualTo(before);
    }

    // Feature130-A: the administrator hold list is derived only from persisted state and the DB clock.
    @Autowired AdminOrderHoldViewService holds;
    @Test void holdListMarksManualReviewAndLateAdoptionAndStalledItems(){
        var manual=fixture();var manualOp=accept(manual,3);authorizeWithoutDecision(manual,manualOp);
        jdbc.update("update order_change_operations set state='MANUAL_REVIEW',financial_review_reason='TEST_REVIEW',version=version+1 where id=?",manualOp.id());
        assertThat(holds.listForOrder(manual.order())).as("manual review is listed even before the final decision").singleElement().satisfies(item->{
            assertThat(item.category()).isEqualTo(AdminOrderHoldViewService.Category.CHANGE_MANUAL_REVIEW);
            assertThat(item.manual()).isTrue();assertThat(item.reasonCode()).isEqualTo("TEST_REVIEW");assertThat(item.outcome()).isNull();
        });
        pushChangeDeadlineBack(manual,manualOp,330);resultTransactions.finalizeAtDeadline(manual.order(),manualOp.id());
        assertThat(holds.listForOrder(manual.order())).singleElement().satisfies(item->{
            assertThat(item.category()).isEqualTo(AdminOrderHoldViewService.Category.CHANGE_MANUAL_REVIEW);
            assertThat(item.outcome()).isEqualTo("NOT_ADOPTED");assertThat(item.decisionReason()).isEqualTo("PAYMENT_STATE_UNRESOLVED");
        });

        var late=fixture();var lateOp=accept(late,3);authorizeWithoutDecision(late,lateOp);
        assertThat(resultTransactions.decide(late.order(),lateOp.id(),newAuthorized(late,lateOp),
            observation(late.oldFlow(),"requires_capture",lateOp.beforeAmount(),Map.of())).state()).isEqualTo("OLD_CANCEL_PENDING");
        // One hour after the final decision: beyond the default 30 minute stall threshold.
        pushChangeDeadlineBack(late,lateOp,330+3600);resultTransactions.finalizeAtDeadline(late.order(),lateOp.id());
        assertThat(holds.listForOrder(late.order())).singleElement().satisfies(item->{
            assertThat(item.category()).isEqualTo(AdminOrderHoldViewService.Category.LATE_ADOPTION_PENDING);
            assertThat(item.outcome()).isEqualTo("LATE_ADOPTION");assertThat(item.state()).isEqualTo("OLD_CANCEL_PENDING");
            assertThat(item.manual()).isFalse();assertThat(item.stale()).isTrue();
            assertThat(item.elapsedMinutes()).isBetween(59L,61L);
        });
        var strict=new AdminOrderHoldViewService(jdbc,java.time.Duration.ofHours(2));
        assertThat(strict.listForOrder(late.order())).singleElement().satisfies(item->assertThat(item.stale()).isFalse());

        var items=new ArrayList<AdminOrderHoldViewService.Item>();
        items.addAll(holds.listForOrder(late.order()));items.addAll(holds.listForOrder(manual.order()));
        assertThat(AdminOrderHoldViewService.summarize(items)).isEqualTo(new AdminOrderHoldViewService.Summary(2,1,1));
        assertThat(holds.list()).extracting(AdminOrderHoldViewService.Item::referenceId).contains(manualOp.id(),lateOp.id());
        // Administrator action first, then stalled automatic work.
        var ordered=holds.list().stream().filter(i->i.referenceId().equals(manualOp.id())||i.referenceId().equals(lateOp.id())).toList();
        assertThat(ordered).extracting(AdminOrderHoldViewService.Item::referenceId).containsExactly(manualOp.id(),lateOp.id());
    }
    @Test void holdListAdmissionRuleMatchesTheShippingGateForEveryStateShape() throws Exception {
        var blocks=Class.forName("com.example.ecsite.service.order.evidence.OrderEditAdmissionGuard")
            .getDeclaredMethod("blocks",String.class,String.class,boolean.class,boolean.class);
        blocks.setAccessible(true);
        var admissions=new ArrayList<String>(List.of("RECORDED_UNVERIFIED","UNPROVEN","ACCEPTED","REJECTED_LATE","UNKNOWN"));admissions.add(null);
        var executions=new ArrayList<String>(List.of("NOT_READY","QUEUED","OBSERVING","APPLYING","COMPLETED","FAILED_UNAPPLIED",
            "CLOSED_UNAPPLIED","REVIEW_REQUIRED","RECOVERY_PENDING","UNKNOWN"));executions.add(null);
        int compared=0;
        for(String admission:admissions)for(String execution:executions)for(boolean closed:List.of(true,false))for(boolean applied:List.of(true,false)){
            boolean sql=jdbc.queryForObject("select "+AdminOrderHoldViewService.ADMISSION_BLOCKS
                +" from (select ?::text admission_state,?::text execution_state,"
                +"case when ? then clock_timestamp() end closed_at,case when ? then gen_random_uuid() end applied_operation_id) a",
                Boolean.class,admission,execution,closed,applied);
            assertThat(sql).as("%s/%s closed=%s applied=%s",admission,execution,closed,applied)
                .isEqualTo((boolean)blocks.invoke(null,admission,execution,closed,applied));
            compared++;
        }
        assertThat(compared).isEqualTo(6*11*4);
    }
}
