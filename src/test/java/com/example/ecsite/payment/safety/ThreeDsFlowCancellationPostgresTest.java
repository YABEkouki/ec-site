package com.example.ecsite.payment.safety;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.example.ecsite.payment.CancellationRequest;
import com.example.ecsite.payment.CancellationResult;
import com.example.ecsite.payment.CancellationResultStatus;
import com.example.ecsite.payment.PaymentFlowState;
import com.example.ecsite.payment.PaymentFlowStatus;
import com.example.ecsite.payment.PaymentGateway;
import com.example.ecsite.payment.PaymentGatewayErrorCategory;
import com.example.ecsite.payment.PaymentGatewayException;
import com.example.ecsite.service.payment.PaymentDiscrepancyAuditItemService;
import com.example.ecsite.service.payment.PaymentDiscrepancyAuditResult;
import com.example.ecsite.service.threedsflow.ThreeDsFlowCancellationScheduler;
import com.example.ecsite.service.threedsflow.ThreeDsFlowCancellationService;
import com.example.ecsite.service.threedsflow.ThreeDsFlowCancellationService.Outcome;
import com.example.ecsite.service.threedsflow.ThreeDsFlowCancellationStore;
import com.example.ecsite.service.threedsflow.ThreeDsFlowCancellationStore.Candidate;
import com.example.ecsite.support.isolation.IsolatedTestMode;

/** Feature153-A: the Flow of a change withdrawn after a verified 3D Secure failure is cancelled at PAY.JP (V119). */
@org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
@SpringBootTest(properties = {"logging.level.root=WARN", "spring.jpa.show-sql=false"})
@com.example.ecsite.support.CaptureConnectionTest
@org.springframework.test.annotation.DirtiesContext
@IsolatedTestMode(IsolatedTestMode.Mode.SHARED)
class ThreeDsFlowCancellationPostgresTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired AutowireCapableBeanFactory beans;
    @Autowired ApplicationContext context;
    @Autowired ThreeDsFlowCancellationStore store;
    @MockitoBean PaymentGateway gateway;
    OrderEditFailureClosureFoundationPostgresTest basis;
    ThreeDsFlowCancellationService service;
    String flow;
    long payment;
    String paymentRow, transactionRow;

    @BeforeEach void fixture(TestInfo info) {
        basis = new OrderEditFailureClosureFoundationPostgresTest();
        beans.autowireBean(basis);
        basis.gateway = gateway;
        basis.basis(info);
        service = new ThreeDsFlowCancellationService(store, gateway, new ThreeDsFlowCancellationService.Timing(
                Duration.ZERO, Duration.ofHours(23), Duration.ZERO));
        flow = basis.fixture.flow;
    }

    @AfterEach void clearActor() { basis.fixture.clearActor(); }

    /** The same V80 closure as a customer's "discard-failed": FAILED by THREE_DS_FAILED, change ABORTED. */
    void withdrawn() {
        basis.intent();
        basis.observe("THREE_DS_FAILURE", basis.document("THREE_DS_FAILURE"));
        basis.advance(0, "FAILURE_OBSERVED");
        jdbc.queryForObject("select f125_failure_close_unapplied(?,?)", UUID.class, basis.control, 1L);
        payment = jdbc.queryForObject("select new_payment_id from order_edit_failure_closure_controls where id=?", Long.class, basis.control);
        paymentRow = row("payments", payment);
        transactionRow = jdbc.queryForObject("select to_jsonb(t)::text from payment_transactions t where payment_id=? and purpose='ORDER_CHANGE_AUTHORIZATION'",
                String.class, payment);
        clearInvocations(gateway);
    }

    Candidate candidate() {
        return store.candidates(1000).stream().filter(c -> c.controlId().equals(basis.control)).findFirst().orElseThrow();
    }

    boolean listed() {
        return store.candidates(1000).stream().anyMatch(c -> c.controlId().equals(basis.control));
    }

    String row(String table, long id) {
        return jdbc.queryForObject("select to_jsonb(t)::text from " + table + " t where id=?", String.class, id);
    }

    void flowReads(PaymentFlowStatus... statuses) {
        var states = java.util.Arrays.stream(statuses).map(s -> new PaymentFlowState(flow, s, null, null)).toList();
        var first = states.get(0);
        var rest = states.subList(1, states.size()).toArray(PaymentFlowState[]::new);
        when(gateway.retrievePaymentFlow(flow)).thenReturn(first, rest);
    }

    void cancelAnswers(Object... answers) {
        var stubbing = when(gateway.cancelWithdrawnChangeFlow(any()));
        for (Object answer : answers) {
            if (answer instanceof RuntimeException failure) stubbing = stubbing.thenThrow(failure);
            else stubbing = stubbing.thenReturn((CancellationResult) answer);
        }
    }

    CancellationResult canceled() { return new CancellationResult(CancellationResultStatus.CANCELLED, flow); }

    String status() {
        return jdbc.queryForObject("select status from three_ds_flow_cancellations where closure_control_id=?", String.class, basis.control);
    }

    List<String> sends() {
        return jdbc.queryForList("select s.status from three_ds_flow_cancellation_sends s join three_ds_flow_cancellations c on c.id=s.cancellation_id "
                + "where c.closure_control_id=? order by s.id", String.class, basis.control);
    }

    List<String> keys() {
        ArgumentCaptor<CancellationRequest> sent = ArgumentCaptor.forClass(CancellationRequest.class);
        verify(gateway, org.mockito.Mockito.atLeast(0)).cancelWithdrawnChangeFlow(sent.capture());
        sent.getAllValues().forEach(r -> assertThat(r.providerPaymentId()).isEqualTo(flow));
        return sent.getAllValues().stream().map(CancellationRequest::idempotencyKey).toList();
    }

    void paymentUnchanged() {
        assertThat(row("payments", payment)).isEqualTo(paymentRow);
        assertThat(jdbc.queryForObject("select to_jsonb(t)::text from payment_transactions t where payment_id=? and purpose='ORDER_CHANGE_AUTHORIZATION'",
                String.class, payment)).isEqualTo(transactionRow);
        assertThat(jdbc.queryForObject("select count(*) from payment_transactions where payment_id=?", Integer.class, payment)).isOne();
    }

    void rejected(Runnable action) { assertThatThrownBy(action::run).isInstanceOf(DataAccessException.class); }

    @Autowired org.springframework.test.web.servlet.MockMvc mvc;

    String detail() throws Exception {
        long admin = com.example.ecsite.support.EmergencyShippingFixtures.ensurePermittedAdmin(jdbc, "f153-viewer").id();
        var account = org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user(
                new com.example.ecsite.security.AdminUserDetails(admin, "f153-viewer", "unused", true,
                        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN"))));
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/admin/orders/{id}", basis.fixture.f.order())
                        .with(account))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test void orderDetailShowsTheCancellationOfTheWithdrawnFlow() throws Exception {
        withdrawn();
        String before = detail();
        assertThat(before).contains("three-ds-flow-cancellation").contains(flow).contains("未処理").contains("送信なし");
        flowReads(PaymentFlowStatus.REQUIRES_PAYMENT_METHOD, PaymentFlowStatus.CANCELED);
        cancelAnswers(canceled());
        service.cancel(candidate());
        String after = detail();
        assertThat(after).contains("取消済み").contains("ACCEPTED");
    }

    @Test void orderDetailHasNoSectionWithoutAWithdrawnChange() throws Exception {
        assertThat(detail()).doesNotContain("three-ds-flow-cancellation");
    }

    @Test void schedulerIsAbsentUnlessEnabled() {
        assertThat(context.getBeanNamesForType(ThreeDsFlowCancellationScheduler.class)).isEmpty();
    }

    @Test void onlyAWithdrawnChangeIsACandidate() {
        basis.intent();
        basis.observe("THREE_DS_FAILURE", basis.document("THREE_DS_FAILURE"));
        basis.advance(0, "FAILURE_OBSERVED");
        assertThat(listed()).isFalse();
        jdbc.queryForObject("select f125_failure_close_unapplied(?,?)", UUID.class, basis.control, 1L);
        assertThat(listed()).isTrue();
    }

    @Test void openFlowIsCanceledOnceAndTheAuditAgrees() {
        withdrawn();
        var audit = beans.getBean(PaymentDiscrepancyAuditItemService.class);
        when(gateway.retrievePaymentFlow(flow)).thenReturn(new PaymentFlowState(flow, PaymentFlowStatus.REQUIRES_PAYMENT_METHOD, null, null));
        var before = audit.auditWithResult(payment);
        assertThat(before.status()).isEqualTo(PaymentDiscrepancyAuditResult.Status.INCONSISTENT);

        flowReads(PaymentFlowStatus.REQUIRES_PAYMENT_METHOD, PaymentFlowStatus.CANCELED);
        cancelAnswers(canceled());
        assertThat(service.cancel(candidate())).isEqualTo(Outcome.CANCELED);
        assertThat(status()).isEqualTo("CANCELED");
        assertThat(sends()).containsExactly("ACCEPTED");
        assertThat(keys()).hasSize(1).allMatch(k -> k.startsWith("f153-"));
        assertThat(listed()).isFalse();
        paymentUnchanged();

        when(gateway.retrievePaymentFlow(flow)).thenReturn(new PaymentFlowState(flow, PaymentFlowStatus.CANCELED, null, null));
        var after = audit.auditWithResult(payment);
        assertThat(after.status()).isEqualTo(PaymentDiscrepancyAuditResult.Status.CONSISTENT);
        assertThat(after.discrepancyIds()).containsExactlyElementsOf(before.discrepancyIds());
        assertThat(jdbc.queryForObject("select status from payment_discrepancies where id=?", String.class, before.discrepancyIds().get(0)))
                .isEqualTo("RESOLVED");
    }

    @ParameterizedTest
    @EnumSource(value = PaymentFlowStatus.class, names = {"REQUIRES_CONFIRMATION", "REQUIRES_ACTION", "REQUIRES_CAPTURE"})
    void everyFlowThatCanStillAuthorizeIsCanceled(PaymentFlowStatus open) {
        withdrawn();
        flowReads(open, PaymentFlowStatus.CANCELED);
        cancelAnswers(canceled());
        assertThat(service.cancel(candidate())).isEqualTo(Outcome.CANCELED);
        assertThat(sends()).containsExactly("ACCEPTED");
        paymentUnchanged();
    }

    @Test void alreadyCanceledFlowIsRecordedWithoutSending() {
        withdrawn();
        flowReads(PaymentFlowStatus.CANCELED);
        assertThat(service.cancel(candidate())).isEqualTo(Outcome.CANCELED);
        assertThat(status()).isEqualTo("CANCELED");
        assertThat(sends()).isEmpty();
        verify(gateway, never()).cancelWithdrawnChangeFlow(any());
    }

    @ParameterizedTest
    @EnumSource(value = PaymentFlowStatus.class, names = {"PROCESSING", "SUCCEEDED"})
    void flowsThatAreNotCancellableAreLeftAlone(PaymentFlowStatus state) {
        withdrawn();
        flowReads(state);
        assertThat(service.cancel(candidate())).isEqualTo(Outcome.WAITING);
        assertThat(status()).isEqualTo("OPEN");
        assertThat(sends()).isEmpty();
        verify(gateway, never()).cancelWithdrawnChangeFlow(any());
        assertThat(listed()).isTrue();
    }

    @Test void unreadableFlowSendsNothing() {
        withdrawn();
        when(gateway.retrievePaymentFlow(flow)).thenThrow(new PaymentGatewayException(
                PaymentGatewayErrorCategory.TRANSPORT_RESULT_UNKNOWN, null, null, true));
        assertThat(service.cancel(candidate())).isEqualTo(Outcome.UNREADABLE);
        assertThat(sends()).isEmpty();
        verify(gateway, never()).cancelWithdrawnChangeFlow(any());
        org.mockito.Mockito.doReturn(new PaymentFlowState("pfw_other", PaymentFlowStatus.CANCELED, null, null))
                .when(gateway).retrievePaymentFlow(flow);
        assertThat(service.cancel(candidate())).isEqualTo(Outcome.UNREADABLE);
        assertThat(status()).isEqualTo("OPEN");
    }

    @Test void unknownAnswerIsRetriedWithTheSameKeyUntilTheFlowReadsCanceled() {
        withdrawn();
        flowReads(PaymentFlowStatus.REQUIRES_PAYMENT_METHOD, PaymentFlowStatus.REQUIRES_PAYMENT_METHOD,
                PaymentFlowStatus.REQUIRES_PAYMENT_METHOD, PaymentFlowStatus.CANCELED);
        cancelAnswers(new PaymentGatewayException(PaymentGatewayErrorCategory.TRANSPORT_RESULT_UNKNOWN, null, null, true), canceled());
        assertThat(service.cancel(candidate())).isEqualTo(Outcome.UNCONFIRMED);
        assertThat(sends()).containsExactly("UNCONFIRMED");
        // The record cannot be CANCELED while a cancel is unconfirmed, except through settling it.
        rejected(() -> jdbc.update("update three_ds_flow_cancellations set status='CANCELED' where closure_control_id=?", basis.control));
        assertThat(service.cancel(candidate())).isEqualTo(Outcome.CANCELED);
        assertThat(sends()).containsExactly("ACCEPTED");
        var keys = keys();
        assertThat(keys).hasSize(2);
        assertThat(keys.get(1)).isEqualTo(keys.get(0));
    }

    @Test void flowCanceledElsewhereSettlesAnUnconfirmedCancel() {
        withdrawn();
        flowReads(PaymentFlowStatus.REQUIRES_PAYMENT_METHOD, PaymentFlowStatus.REQUIRES_PAYMENT_METHOD, PaymentFlowStatus.CANCELED);
        cancelAnswers(new PaymentGatewayException(PaymentGatewayErrorCategory.SERVER_RESULT_UNKNOWN, 503, null, true));
        assertThat(service.cancel(candidate())).isEqualTo(Outcome.UNCONFIRMED);
        assertThat(service.cancel(candidate())).isEqualTo(Outcome.CANCELED);
        assertThat(sends()).containsExactly("ACCEPTED");
        verify(gateway, times(1)).cancelWithdrawnChangeFlow(any());
    }

    @Test void rejectedCancelStopsAutomaticSends() {
        withdrawn();
        flowReads(PaymentFlowStatus.REQUIRES_CAPTURE, PaymentFlowStatus.REQUIRES_CAPTURE);
        cancelAnswers(new PaymentGatewayException(PaymentGatewayErrorCategory.OTHER_HTTP_ERROR, 400, "invalid_status", false));
        assertThat(service.cancel(candidate())).isEqualTo(Outcome.REJECTED);
        assertThat(status()).isEqualTo("REJECTED");
        assertThat(sends()).containsExactly("REJECTED");
        assertThat(listed()).isFalse();
        rejected(() -> jdbc.update("insert into three_ds_flow_cancellation_sends(cancellation_id,idempotency_key,status,created_at) "
                + "select id,'f153-manual','PENDING',localtimestamp from three_ds_flow_cancellations where closure_control_id=?", basis.control));
        // A rejected Flow that later reads canceled is recorded as canceled, and a canceled record stays canceled.
        jdbc.update("update three_ds_flow_cancellations set status='CANCELED' where closure_control_id=?", basis.control);
        assertThat(status()).isEqualTo("CANCELED");
        rejected(() -> jdbc.update("update three_ds_flow_cancellations set status='REJECTED' where closure_control_id=?", basis.control));
    }

    @Test void errorAnswersGetNewKeysUpToTheLimit() {
        withdrawn();
        when(gateway.retrievePaymentFlow(flow)).thenReturn(new PaymentFlowState(flow, PaymentFlowStatus.REQUIRES_PAYMENT_METHOD, null, null));
        when(gateway.cancelWithdrawnChangeFlow(any())).thenThrow(
                new PaymentGatewayException(PaymentGatewayErrorCategory.OTHER_HTTP_ERROR, 500, "server_error", false));
        for (int i = 0; i < ThreeDsFlowCancellationService.MAX_AUTOMATIC_SENDS + 2; i++) service.cancel(candidate());
        assertThat(sends()).hasSize(ThreeDsFlowCancellationService.MAX_AUTOMATIC_SENDS).containsOnly("ERROR");
        assertThat(keys()).doesNotHaveDuplicates().hasSize(ThreeDsFlowCancellationService.MAX_AUTOMATIC_SENDS);
        assertThat(status()).isEqualTo("OPEN");
        paymentUnchanged();
    }

    /** Feature157-C: a provider code the send table does not accept is not recorded, so the send does not stay PENDING. */
    @Test void anErrorCodeTheTableDoesNotAcceptIsLeftOutAndTheAnswerIsRecorded() {
        withdrawn();
        when(gateway.retrievePaymentFlow(flow)).thenReturn(new PaymentFlowState(flow, PaymentFlowStatus.REQUIRES_PAYMENT_METHOD, null, null));
        when(gateway.cancelWithdrawnChangeFlow(any())).thenThrow(
                new PaymentGatewayException(PaymentGatewayErrorCategory.OTHER_HTTP_ERROR, 500, "server-error.v2", false));
        assertThat(service.cancel(candidate())).isEqualTo(Outcome.UNCONFIRMED);
        assertThat(sends()).containsExactly("ERROR");
        assertThat(jdbc.queryForList("select error_code from three_ds_flow_cancellation_sends s join three_ds_flow_cancellations c "
                + "on c.id=s.cancellation_id where c.closure_control_id=?", String.class, basis.control)).containsExactly((String) null);
        assertThat(status()).isEqualTo("OPEN");
        paymentUnchanged();
    }

    @Test void databaseAcceptsOnlyTheWithdrawnFlowAndKeepsTheRecords() {
        withdrawn();
        long order = basis.fixture.f.order();
        long original = basis.fixture.f.payment();
        String insert = "insert into three_ds_flow_cancellations(closure_control_id,order_id,payment_id,provider_payment_flow_id,status,created_at) "
                + "values (?,?,?,?,'OPEN',localtimestamp)";
        // Another payment of the same order, a different Flow ID, or another order.
        rejected(() -> jdbc.update(insert, basis.control, order, original, flow));
        rejected(() -> jdbc.update(insert, basis.control, order, payment, "pfw_other"));
        long otherOrder = jdbc.queryForObject("select id from orders where id<>? order by id limit 1", Long.class, order);
        rejected(() -> jdbc.update(insert, basis.control, otherOrder, payment, flow));

        jdbc.update(insert, basis.control, order, payment, flow);
        long id = jdbc.queryForObject("select id from three_ds_flow_cancellations where closure_control_id=?", Long.class, basis.control);
        assertThat(status()).isEqualTo("OPEN");
        rejected(() -> jdbc.update(insert, basis.control, order, payment, flow));
        rejected(() -> jdbc.update("update three_ds_flow_cancellations set provider_payment_flow_id='pfw_other' where id=?", id));
        rejected(() -> jdbc.update("update three_ds_flow_cancellations set status='REJECTED' where id=?", id));
        rejected(() -> jdbc.update("delete from three_ds_flow_cancellations where id=?", id));
        rejected(() -> jdbc.execute("truncate three_ds_flow_cancellation_sends, three_ds_flow_cancellations"));

        jdbc.update("insert into three_ds_flow_cancellation_sends(cancellation_id,idempotency_key,status,created_at) values (?,'f153-a','ACCEPTED',localtimestamp)", id);
        assertThat(sends()).containsExactly("PENDING");
        rejected(() -> jdbc.update("insert into three_ds_flow_cancellation_sends(cancellation_id,idempotency_key,status,created_at) values (?,'f153-b','PENDING',localtimestamp)", id));
        rejected(() -> jdbc.update("update three_ds_flow_cancellations set status='CANCELED' where id=?", id));
        rejected(() -> jdbc.update("update three_ds_flow_cancellation_sends set idempotency_key='f153-c' where cancellation_id=?", id));
        jdbc.update("update three_ds_flow_cancellation_sends set status='ERROR', error_code='server_error' where cancellation_id=?", id);
        rejected(() -> jdbc.update("update three_ds_flow_cancellation_sends set status='ACCEPTED' where cancellation_id=?", id));
        rejected(() -> jdbc.update("delete from three_ds_flow_cancellation_sends where cancellation_id=?", id));

        jdbc.update("update three_ds_flow_cancellations set status='CANCELED' where id=?", id);
        assertThat(jdbc.queryForObject("select completed_at is not null from three_ds_flow_cancellations where id=?", Boolean.class, id)).isTrue();
        rejected(() -> jdbc.update("update three_ds_flow_cancellations set status='OPEN' where id=?", id));
        rejected(() -> jdbc.update("insert into three_ds_flow_cancellation_sends(cancellation_id,idempotency_key,status,created_at) values (?,'f153-d','PENDING',localtimestamp)", id));
        paymentUnchanged();
    }
}
