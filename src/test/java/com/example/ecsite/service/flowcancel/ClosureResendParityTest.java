package com.example.ecsite.service.flowcancel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.ecsite.payment.AuthorizationRecovery;
import com.example.ecsite.payment.AuthorizationResult;
import com.example.ecsite.payment.AuthorizationResultStatus;
import com.example.ecsite.payment.CancellationResult;
import com.example.ecsite.payment.CancellationResultStatus;
import com.example.ecsite.payment.PaymentGateway;
import com.example.ecsite.payment.payjp.PayJpPaymentFlowObservation;
import com.example.ecsite.service.changeclosure.ChangeFlowClosureService;
import com.example.ecsite.service.changeclosure.ChangeFlowClosureStore;
import com.example.ecsite.service.payment.PaymentAuthorizationResultService;
import com.example.ecsite.service.payment.PaymentOperationSnapshotService;
import com.example.ecsite.service.unpaidclosure.UnpaidOrderClosureService;
import com.example.ecsite.service.unpaidclosure.UnpaidOrderClosureStore;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Feature157-C: the unpaid order closure (Feature142) and the order change flow closure (Feature143) resume an
 * unresolved cancel in the same way. Their resume, next-key and recover steps are kept as two copies on purpose
 * (docs/feature157/refactor-investigation.md 9.4); this test fails when one copy changes without the other.
 *
 * Each case is a closure in SENDING whose Flow still reads unfinished, with one latest send of a given state and age.
 * The trace records which key is sent, which sends are expired, and the outcome.
 */
class ClosureResendParityTest {
    private static final String FLOW = "pfw_parity";
    private static final LocalDateTime AT = LocalDateTime.of(2026, 12, 5, 12, 0);

    /** Ages compared with the default waits: answer 2 minutes, error retry 10 minutes, key lifetime 23 hours. */
    enum Age {
        ONE_MINUTE(Duration.ofMinutes(1)), FIVE_MINUTES(Duration.ofMinutes(5)), ONE_HOUR(Duration.ofHours(1)), ONE_DAY(Duration.ofDays(1));

        final Duration value;

        Age(Duration value) { this.value = value; }
    }

    static Stream<Arguments> cases() {
        List<Arguments> cases = new ArrayList<>();
        for (boolean byAdministrator : new boolean[] {false, true}) {
            cases.add(Arguments.of(byAdministrator, null, Age.ONE_MINUTE, 0));
            for (SendStatus status : SendStatus.values())
                for (Age age : Age.values())
                    for (int sends : new int[] {1, FlowCancelSends.MAX_AUTOMATIC_SENDS})
                        cases.add(Arguments.of(byAdministrator, status, age, sends));
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "administrator={0} latest={1} age={2} sends={3}")
    @MethodSource("cases")
    void bothClosuresResumeTheSameWay(boolean byAdministrator, SendStatus latest, Age age, int sends) {
        List<String> unpaid = unpaid(byAdministrator, latest, age, sends);
        List<String> change = change(byAdministrator, latest, age, sends);
        assertThat(change).isEqualTo(unpaid);
    }

    /** The comparison above would also pass if both did nothing; these fix what the shared behavior is. */
    @org.junit.jupiter.api.Test
    void theSharedBehavior() {
        // A young unanswered send is left to the thread that may still get its answer.
        assertThat(unpaid(false, SendStatus.PENDING, Age.ONE_MINUTE, 1)).isEmpty();
        assertThat(unpaid(true, SendStatus.PENDING, Age.ONE_MINUTE, 1)).containsExactly("outcome UNCONFIRMED");
        // An unknown answer is sent again with the same key until the key's lifetime.
        assertThat(unpaid(false, SendStatus.UNCONFIRMED, Age.ONE_HOUR, 1)).containsExactly("send old-key", "finish ERROR 5");
        // After the key's lifetime the send expires and a new key is used.
        assertThat(unpaid(false, SendStatus.PENDING, Age.ONE_DAY, 1))
                .containsExactly("finish EXPIRED 5", "new send", "send new-key", "finish ERROR 6");
        // An error answer gets a new key after the retry wait, up to the automatic limit.
        assertThat(unpaid(false, SendStatus.ERROR, Age.FIVE_MINUTES, 1)).isEmpty();
        assertThat(unpaid(false, SendStatus.ERROR, Age.ONE_HOUR, 1)).containsExactly("new send", "send new-key", "finish ERROR 6");
        assertThat(unpaid(false, SendStatus.ERROR, Age.ONE_HOUR, FlowCancelSends.MAX_AUTOMATIC_SENDS)).isEmpty();
        // The administrator is not held by the retry wait or the limit.
        assertThat(unpaid(true, SendStatus.ERROR, Age.ONE_MINUTE, FlowCancelSends.MAX_AUTOMATIC_SENDS))
                .containsExactly("new send", "send new-key", "finish ERROR 6", "outcome UNCONFIRMED");
        // A rejected cancel is not sent again.
        assertThat(unpaid(false, SendStatus.REJECTED, Age.ONE_HOUR, 1)).containsExactly("reject");
    }

    private static List<String> unpaid(boolean byAdministrator, SendStatus latest, Age age, int sends) {
        List<String> trace = new ArrayList<>();
        var store = mock(UnpaidOrderClosureStore.class);
        var gateway = mock(PaymentGateway.class);
        var closure = new UnpaidOrderClosureStore.Closure(1, 10, 20, 30, FLOW, "admin", null,
                UnpaidOrderClosureStore.Status.SENDING, null, AT, null);
        Optional<UnpaidOrderClosureStore.Send> last = latest == null ? Optional.empty()
                : Optional.of(new UnpaidOrderClosureStore.Send(5, 1, "old-key", latest, null, AT, null));
        var fresh = new UnpaidOrderClosureStore.Send(6, 1, "new-key", SendStatus.PENDING, null, AT, null);
        when(store.open(10)).thenReturn(Optional.of(closure));
        when(store.openClosures(100)).thenReturn(List.of(closure));
        when(store.latestSend(1)).thenReturn(last);
        when(store.sends(1)).thenReturn(sends(sends, () -> fresh));
        when(store.sendOlderThan(anyLong(), any())).thenAnswer(i -> age.value.compareTo(i.getArgument(1)) >= 0);
        when(store.resend(closure)).thenAnswer(i -> { trace.add("new send"); return Optional.of(fresh); });
        when(store.reject(1)).thenAnswer(i -> { trace.add("reject"); return false; });
        org.mockito.Mockito.doAnswer(i -> { trace.add("finish " + i.getArgument(1) + " " + i.getArgument(0)); return null; })
                .when(store).finishSend(anyLong(), any(), any());
        when(gateway.retrieveAuthorization(FLOW)).thenReturn(new AuthorizationRecovery(
                new AuthorizationResult(AuthorizationResultStatus.REQUIRES_ACTION, FLOW, null, null), null));
        when(gateway.cancelUnpaidCheckout(any())).thenAnswer(i -> {
            trace.add("send " + i.getArgument(0, com.example.ecsite.payment.CancellationRequest.class).idempotencyKey());
            return new CancellationResult(CancellationResultStatus.PENDING, null);
        });
        var service = new UnpaidOrderClosureService(store, gateway, mock(PaymentOperationSnapshotService.class),
                mock(PaymentAuthorizationResultService.class));
        if (byAdministrator) trace.add("outcome " + service.close(10, new UnpaidOrderClosureStore.Actor(7L, "admin", null)));
        else service.recover(100);
        return trace;
    }

    private static List<String> change(boolean byAdministrator, SendStatus latest, Age age, int sends) {
        List<String> trace = new ArrayList<>();
        var store = mock(ChangeFlowClosureStore.class);
        var gateway = mock(PaymentGateway.class);
        var closure = new ChangeFlowClosureStore.Closure(1, 10, UUID.randomUUID(), UUID.randomUUID(), 20, 30, FLOW, "admin",
                null, ChangeFlowClosureStore.Status.SENDING, null, AT, null);
        Optional<ChangeFlowClosureStore.Send> last = latest == null ? Optional.empty()
                : Optional.of(new ChangeFlowClosureStore.Send(5, 1, "old-key", latest, null, AT, null));
        var fresh = new ChangeFlowClosureStore.Send(6, 1, "new-key", SendStatus.PENDING, null, AT, null);
        when(store.open(10)).thenReturn(Optional.of(closure));
        when(store.openClosures(100)).thenReturn(List.of(closure));
        when(store.latestSend(1)).thenReturn(last);
        when(store.sends(1)).thenReturn(sends(sends, () -> fresh));
        when(store.sendOlderThan(anyLong(), any())).thenAnswer(i -> age.value.compareTo(i.getArgument(1)) >= 0);
        when(store.resend(closure)).thenAnswer(i -> { trace.add("new send"); return Optional.of(fresh); });
        when(store.reject(1)).thenAnswer(i -> { trace.add("reject"); return false; });
        org.mockito.Mockito.doAnswer(i -> { trace.add("finish " + i.getArgument(1) + " " + i.getArgument(0)); return null; })
                .when(store).finishSend(anyLong(), any(), any());
        when(gateway.observeOrderChangeFlow(FLOW)).thenReturn(new PayJpPaymentFlowObservation(FLOW, "requires_action", 1000L,
                "jpy", 0L, 0L, "manual", false, null, null, null));
        when(gateway.cancelUnpaidCheckout(any())).thenAnswer(i -> {
            trace.add("send " + i.getArgument(0, com.example.ecsite.payment.CancellationRequest.class).idempotencyKey());
            return new CancellationResult(CancellationResultStatus.PENDING, null);
        });
        var service = new ChangeFlowClosureService(store, gateway);
        if (byAdministrator) trace.add("outcome " + service.close(10, new ChangeFlowClosureStore.Actor(7L, "admin", null)));
        else service.recover(100);
        return trace;
    }

    private static <T> List<T> sends(int count, java.util.function.Supplier<T> send) {
        List<T> list = new ArrayList<>();
        for (int i = 0; i < count; i++) list.add(send.get());
        return list;
    }
}
