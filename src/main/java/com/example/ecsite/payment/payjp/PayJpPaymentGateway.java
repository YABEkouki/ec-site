package com.example.ecsite.payment.payjp;

import com.example.ecsite.config.CaptureConnectionProperties;
import com.example.ecsite.config.PayJpProperties;
import com.example.ecsite.config.PayJpSafetyProperties;
import com.example.ecsite.payment.AuthorizationPreparation;
import com.example.ecsite.payment.AuthorizationRecovery;
import com.example.ecsite.payment.AuthorizationRequest;
import com.example.ecsite.payment.AuthorizationResult;
import com.example.ecsite.payment.CancellationRequest;
import com.example.ecsite.payment.CancellationResult;
import com.example.ecsite.payment.CancellationResultStatus;
import com.example.ecsite.payment.CaptureResult;
import com.example.ecsite.payment.CaptureResultStatus;
import com.example.ecsite.payment.PaymentFlowState;
import com.example.ecsite.payment.PaymentFlowStatus;
import com.example.ecsite.payment.PaymentGateway;
import com.example.ecsite.payment.PaymentGatewayErrorCategory;
import com.example.ecsite.payment.PaymentGatewayException;
import com.example.ecsite.payment.capture.CaptureHttpRequest;
import com.example.ecsite.payment.orderchange.OrderChangeRequestSender;
import com.example.ecsite.payment.orderchange.ThreeDsFailureEvidence;
import com.example.ecsite.payment.orderchange.ThreeDsFailureEvidenceVerifier;

import jakarta.annotation.PreDestroy;

import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

@Component
public class PayJpPaymentGateway implements PaymentGateway {

    private final RestClient restClient;
    private final PayJpAuthorizationMapper authorizationMapper;

    private CloseableHttpClient httpClient;
    private PayJpProperties activeConnection;
    private CaptureConnectionProperties captureConnection;

    @Autowired
    public PayJpPaymentGateway(
            PayJpProperties properties,
            PayJpAuthorizationMapper authorizationMapper,
            PayJpSafetyProperties safety,
            CaptureConnectionProperties captureConnection) {
        this.activeConnection = properties;
        this.captureConnection = captureConnection;
        if (!safety.isValid())
            throw new IllegalArgumentException("Invalid PAY.JP safety configuration");
        this.authorizationMapper = authorizationMapper;
        var connections =
                PoolingHttpClientConnectionManagerBuilder.create()
                        .setDefaultConnectionConfig(
                                ConnectionConfig.custom()
                                        .setConnectTimeout(
                                                Timeout.ofMilliseconds(
                                                        safety.connectTimeout().toMillis()))
                                        .setSocketTimeout(
                                                Timeout.ofMilliseconds(
                                                        safety.readTimeout().toMillis()))
                                        .build())
                        .build();
        httpClient =
                HttpClients.custom()
                        .setConnectionManager(connections)
                        .disableAutomaticRetries()
                        .disableRedirectHandling()
                        .setDefaultRequestConfig(
                                RequestConfig.custom()
                                        .setResponseTimeout(
                                                Timeout.ofMilliseconds(
                                                        safety.readTimeout().toMillis()))
                                        .build())
                        .build();
        restClient =
                RestClient.builder()
                        .baseUrl(properties.apiBaseUrl())
                        .requestFactory(new HttpComponentsClientHttpRequestFactory(httpClient))
                        .defaultHeader(
                                HttpHeaders.AUTHORIZATION, "Bearer " + properties.secretKey())
                        .build();
    }

    PayJpPaymentGateway(
            PayJpProperties properties,
            PayJpAuthorizationMapper mapper,
            PayJpSafetyProperties safety) {
        this(properties, mapper, safety, new CaptureConnectionProperties(null, null, null, null));
    }

    // Package-private seam for deterministic response/identity tests.
    PayJpPaymentGateway(RestClient client, PayJpAuthorizationMapper mapper) {
        restClient = client;
        authorizationMapper = mapper;
    }

    private Clock abortObservationClock = Clock.systemUTC();
    private LongSupplier abortObservationTicker = System::nanoTime;

    // Mock HTTP and deterministic clocks only; normal transport still disables redirects/retries.
    PayJpPaymentGateway(
            RestClient client,
            PayJpAuthorizationMapper mapper,
            PayJpProperties active,
            CaptureConnectionProperties connection,
            Clock clock,
            LongSupplier ticker) {
        this(client, mapper);
        activeConnection = active;
        captureConnection = connection;
        abortObservationClock = Objects.requireNonNull(clock);
        abortObservationTicker = Objects.requireNonNull(ticker);
    }

    @Override
    public OrderAuthorizationObservation observeOrderAuthorization(
            OrderAuthorizationObservation.Expected expected) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Enrollment GET requires no transaction");
        if (expected == null
                || captureConnection == null
                || !expected.connection()
                        .equals(captureConnection.requireIdentity(activeConnection)))
            throw new IllegalStateException("Enrollment observation connection mismatch");
        try {
            return OrderAuthorizationObservation.retrieve(
                    expected, restClient, abortObservationClock, abortObservationTicker);
        } catch (RestClientException failure) {
            throw classify(failure);
        } catch (IllegalArgumentException | IllegalStateException failure) {
            throw new PaymentGatewayException(
                    PaymentGatewayErrorCategory.INVALID_RESPONSE, null, null, true);
        }
    }

    @Override
    public ThreeDsFailureEvidence.Observation
            observeOrderEditFailure(
                    ThreeDsFailureEvidence.Context context,
                    ThreeDsFailureEvidence.LocalFacts
                            local) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Failure observation requires no database transaction");
        if (context == null
                || captureConnection == null
                || !context.ownership()
                        .connection()
                        .equals(captureConnection.requireIdentity(activeConnection)))
            throw new IllegalStateException("Failure observation connection mismatch");
        try {
            var started =
                    abortObservationClock
                            .instant()
                            .truncatedTo(ChronoUnit.MICROS);
            long tick = abortObservationTicker.getAsLong();
            // Keep raw field presence/types: the nullable DTO cannot distinguish missing from JSON
            // null.
            var raw =
                    restClient
                            .get()
                            .uri("/v2/payment_flows/{id}", context.ownership().flowId())
                            .retrieve()
                            .body(String.class);
            var finished =
                    abortObservationClock
                            .instant()
                            .truncatedTo(ChronoUnit.MICROS);
            long elapsed = abortObservationTicker.getAsLong() - tick;
            if (elapsed < 0 || elapsed > Duration.ofSeconds(5).toNanos())
                throw new IllegalStateException("Failure observation expired");
            return new ThreeDsFailureEvidenceVerifier()
                    .failure(
                            context,
                            local,
                            context.ownership().connection(),
                            raw,
                            new ThreeDsFailureEvidence
                                    .Window(started, finished),
                            finished);
        } catch (RestClientException failure) {
            throw classify(failure);
        } catch (IllegalArgumentException | IllegalStateException failure) {
            throw new PaymentGatewayException(
                    PaymentGatewayErrorCategory.INVALID_RESPONSE, null, null, true);
        }
    }

    @PreDestroy
    public void close() throws IOException {
        if (httpClient != null) httpClient.close();
    }

    @Override
    public AuthorizationPreparation prepareAuthorization(AuthorizationRequest request) {

        Map<String, Object> body =
                Map.of(
                        "amount",
                        request.amount(),
                        "currency",
                        "jpy",
                        "payment_method_types",
                        List.of("card"),
                        "capture_method",
                        "manual");

        try {
            PayJpPaymentFlowResponse response =
                    restClient
                            .post()
                            .uri("/v2/payment_flows")
                            .header("Idempotency-Key", request.idempotencyKey())
                            .body(body)
                            .retrieve()
                            .body(PayJpPaymentFlowResponse.class);

            if (response == null
                    || response.id() == null
                    || response.id().isBlank()
                    || response.clientSecret() == null
                    || response.clientSecret().isBlank()) {
                throw new IllegalStateException("PAY.JP returned an invalid Payment Flow response");
            }

            return new AuthorizationPreparation(response.id(), response.clientSecret());

        } catch (RestClientException e) {
            throw classify(e);
        } catch (IllegalStateException e) {
            throw new PaymentGatewayException(
                    PaymentGatewayErrorCategory.INVALID_RESPONSE, null, null, true);
        }
    }

    @Override
    public PaymentFlowState retrievePaymentFlow(String providerPaymentId) {

        try {
            PayJpPaymentFlowResponse response =
                    restClient
                            .get()
                            .uri("/v2/payment_flows/{paymentFlowId}", providerPaymentId)
                            .retrieve()
                            .body(PayJpPaymentFlowResponse.class);

            if (response == null
                    || !providerPaymentId.equals(response.id())
                    || response.status() == null) {
                throw new IllegalStateException("PAY.JP returned an invalid Payment Flow response");
            }

            PayJpPaymentErrorResponse error = response.lastPaymentError();

            return new PaymentFlowState(
                    response.id(),
                    mapPaymentFlowStatus(response.status()),
                    error != null ? error.code() : null,
                    error != null ? error.message() : null,
                    response.cancellationReason());

        } catch (RestClientException e) {
            throw classify(e);
        } catch (IllegalStateException e) {
            throw new PaymentGatewayException(
                    PaymentGatewayErrorCategory.INVALID_RESPONSE, null, null, true);
        }
    }

    @Override
    public AuthorizationRecovery retrieveAuthorization(String providerPaymentId) {

        try {
            PayJpPaymentFlowResponse response =
                    restClient
                            .get()
                            .uri("/v2/payment_flows/{paymentFlowId}", providerPaymentId)
                            .retrieve()
                            .body(PayJpPaymentFlowResponse.class);

            if (response == null
                    || response.status() == null
                    || !providerPaymentId.equals(response.id())) {
                throw new IllegalStateException("PAY.JP returned an invalid Payment Flow response");
            }

            AuthorizationResult result = authorizationMapper.map(response);

            return new AuthorizationRecovery(result, response.clientSecret());

        } catch (RestClientException e) {
            throw classify(e);
        } catch (IllegalStateException e) {
            throw new PaymentGatewayException(
                    PaymentGatewayErrorCategory.INVALID_RESPONSE, null, null, true);
        }
    }

    @Override
    public CancellationResult cancelAuthorization(CancellationRequest request) {
        return cancelFlow(request, "requested_by_customer");
    }

    @Override
    public CancellationResult cancelUnpaidCheckout(CancellationRequest request) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException(
                    "Unpaid checkout cancellation requires no database transaction");
        return cancelFlow(request, "abandoned");
    }

    @Override
    public CancellationResult cancelWithdrawnChangeFlow(CancellationRequest request) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException(
                    "Withdrawn change Flow cancellation requires no database transaction");
        return cancelFlow(request, "requested_by_customer");
    }

    private CancellationResult cancelFlow(CancellationRequest request, String reason) {

        Map<String, Object> body = Map.of("cancellation_reason", reason);

        try {
            PayJpPaymentFlowResponse response =
                    restClient
                            .post()
                            .uri(
                                    "/v2/payment_flows/{paymentFlowId}/cancel",
                                    request.providerPaymentId())
                            .header("Idempotency-Key", request.idempotencyKey())
                            .body(body)
                            .retrieve()
                            .body(PayJpPaymentFlowResponse.class);

            if (response == null
                    || response.status() == null
                    || !request.providerPaymentId().equals(response.id())) {
                throw new IllegalStateException("PAY.JP returned an invalid Payment Flow response");
            }

            mapPaymentFlowStatus(response.status());
            if ("canceled".equals(response.status())) {
                return new CancellationResult(CancellationResultStatus.CANCELLED, response.id());
            }

            return new CancellationResult(CancellationResultStatus.PENDING, response.id());

        } catch (RestClientException e) {
            throw classify(e);
        } catch (IllegalStateException e) {
            throw new PaymentGatewayException(
                    PaymentGatewayErrorCategory.INVALID_RESPONSE, null, null, true);
        }
    }

    @Override
    public CaptureResult capture(CaptureHttpRequest request) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Capture Gateway requires no database transaction");
        if (request == null
                || captureConnection == null
                || !request.connection()
                        .equals(captureConnection.requireIdentity(activeConnection)))
            throw new IllegalStateException("Capture connection mismatch");

        try {
            PayJpPaymentFlowResponse response =
                    restClient
                            .post()
                            .uri(request.path())
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("Idempotency-Key", request.idempotencyKey())
                            .body(request.body())
                            .retrieve()
                            .body(PayJpPaymentFlowResponse.class);

            if (response == null
                    || response.status() == null
                    || !request.flowId().equals(response.id())) {
                throw new IllegalStateException("PAY.JP returned an invalid Payment Flow response");
            }

            mapPaymentFlowStatus(response.status());
            if ("succeeded".equals(response.status())) {
                return new CaptureResult(CaptureResultStatus.CAPTURED, response.id(), null, null);
            }

            return new CaptureResult(CaptureResultStatus.PENDING, response.id(), null, null);

        } catch (RestClientException e) {
            throw classify(e);
        } catch (IllegalStateException e) {
            throw new PaymentGatewayException(
                    PaymentGatewayErrorCategory.INVALID_RESPONSE, null, null, true);
        }
    }

    /**
     * Feature144: observation only; the response body, client secret and card data are never kept.
     */
    @Override
    public ExpiredFlowObservation observeExpiredFlow(String flowId) {
        if (flowId == null || !flowId.matches("pfw_[A-Za-z0-9_-]{1,251}"))
            throw new IllegalArgumentException("Invalid Flow identifier");
        try {
            var body =
                    restClient
                            .get()
                            .uri("/v2/payment_flows/{id}", flowId)
                            .retrieve()
                            .body(JsonNode.class);
            if (body == null
                    || !body.isObject()
                    || !flowId.equals(text(body, "id"))
                    || text(body, "status") == null)
                throw new PaymentGatewayException(
                        PaymentGatewayErrorCategory.INVALID_RESPONSE, null, null, true);
            var metadata = body.get("metadata");
            return new ExpiredFlowObservation(
                    text(body, "id"),
                    text(body, "status"),
                    text(body, "cancellation_reason"),
                    integer(body, "amount"),
                    text(body, "currency"),
                    text(body, "capture_method"),
                    body.get("livemode") != null && body.get("livemode").isBoolean()
                            ? body.get("livemode").booleanValue()
                            : null,
                    integer(body, "amount_received"),
                    integer(body, "amount_capturable"),
                    time(body, "expired_at"),
                    time(body, "canceled_at"),
                    metadata != null && metadata.isObject() ? text(metadata, "order_id") : null,
                    metadata != null && metadata.isObject()
                            ? text(metadata, "order_change_operation_id")
                            : null);
        } catch (RestClientException failure) {
            throw classify(failure);
        } catch (JacksonException
                | DateTimeParseException
                | IllegalArgumentException failure) {
            throw new PaymentGatewayException(
                    PaymentGatewayErrorCategory.INVALID_RESPONSE, null, null, true);
        }
    }

    private static String text(JsonNode node, String field) {
        var value = node.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }

    private static Long integer(JsonNode node, String field) {
        var value = node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToLong())
            throw new IllegalArgumentException("Invalid amount");
        return value.longValue();
    }

    private static OffsetDateTime time(
            JsonNode node, String field) {
        var value = text(node, field);
        return value == null ? null : OffsetDateTime.parse(value);
    }

    /** Observation only. Unknown status and absent optional fields are not normalized. */
    public PayJpPaymentFlowObservation observeOrderChangeFlow(String flowId) {
        if (flowId == null || !flowId.matches("pfw_[A-Za-z0-9_-]{1,251}"))
            throw new IllegalArgumentException("Invalid Flow identifier");
        try {
            var body =
                    restClient
                            .get()
                            .uri("/v2/payment_flows/{id}", flowId)
                            .retrieve()
                            .body(JsonNode.class);
            var result =
                    body == null
                            ? null
                            : JsonMapper.builder()
                                    .build()
                                    .treeToValue(body, PayJpPaymentFlowObservation.class);
            if (result != null && "canceled".equals(result.status()) && captureConnection != null)
                result =
                        result.withOldCancellationEvidence(
                                OldAuthorizationCancellationEvidence.fromJson(
                                        body, captureConnection.requireIdentity(activeConnection)));
            if (result == null || !flowId.equals(result.id()) || result.status() == null)
                throw new PaymentGatewayException(
                        PaymentGatewayErrorCategory.INVALID_RESPONSE, null, null, true);
            return result;
        } catch (RestClientException failure) {
            throw classify(failure);
        } catch (JacksonException failure) {
            throw new PaymentGatewayException(
                    PaymentGatewayErrorCategory.INVALID_RESPONSE, null, null, true);
        }
    }

    /**
     * Called only by the disconnected sender after loading a committed request. No automatic
     * retries, reconfirm, failure application or order mutations.
     */
    public PayJpPaymentFlowObservation sendOrderChangeRequest(
            OrderChangeRequestSender.Dispatch dispatch) {
        var saved = dispatch == null ? null : dispatch.request();
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException(
                    "Order change Gateway requires no database transaction");
        if (saved == null
                || captureConnection == null
                || !saved.httpRequest()
                        .connection()
                        .equals(captureConnection.requireIdentity(activeConnection)))
            throw new IllegalStateException("Order change connection mismatch");
        var request = saved.httpRequest();
        // Abort before successful authorization remains unconfirmed and is deliberately not
        // dispatched in III-A.
        if (!"CREATE".equals(request.kind())) {
            var observed = observeOrderChangeFlow(request.flowId());
            if (!observed.hasUncapturedAuthorization(request.amount())
                    || !"jpy".equals(observed.currency())
                    || !"manual".equals(observed.captureMethod())
                    || observed.livemode() == null
                    || observed.livemode() != request.connection().mode().equals("LIVE"))
                throw new IllegalStateException(
                        "Cancel status or financial evidence is unconfirmed");
            // requires_capture is not evidence that a previous Cancel did not execute.
            // The same stored key/body is used even after a timeout.
        }
        saved.requireReplayAt(abortObservationClock.instant());
        try {
            var result =
                    restClient
                            .post()
                            .uri(request.path())
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("Idempotency-Key", request.idempotencyKey())
                            .body(request.body())
                            .retrieve()
                            .body(PayJpPaymentFlowObservation.class);
            if (result == null
                    || result.id() == null
                    || !result.id().matches("pfw_[A-Za-z0-9_-]{1,251}")
                    || result.status() == null
                    || (request.flowId() != null && !request.flowId().equals(result.id())))
                throw new PaymentGatewayException(
                        PaymentGatewayErrorCategory.INVALID_RESPONSE, null, null, true);
            return result;
        } catch (RestClientException failure) {
            throw classify(failure);
        }
    }

    private PaymentGatewayException classify(RestClientException failure) {
        if (failure instanceof RestClientResponseException response) {
            int status = response.getStatusCode().value();
            String code = null;
            try {
                var value =
                        JsonMapper.builder()
                                .build()
                                .readTree(response.getResponseBodyAsByteArray())
                                .path("code");
                if (value.isString() && value.asString().matches("[a-z][a-z0-9_]{0,79}"))
                    code = value.asString();
            } catch (RuntimeException ignored) {
                /* Never retain or log raw bodies. */
            }
            PaymentGatewayErrorCategory category =
                    status >= 500
                            ? PaymentGatewayErrorCategory.SERVER_RESULT_UNKNOWN
                            : status == 409 && "idempotency_conflict".equals(code)
                                    ? PaymentGatewayErrorCategory.IDEMPOTENCY_PARAMETER_CONFLICT
                                    : status == 409 && "idempotency_timeout".equals(code)
                                            ? PaymentGatewayErrorCategory.IDEMPOTENCY_WAIT_TIMEOUT
                                            : PaymentGatewayErrorCategory.OTHER_HTTP_ERROR;
            // HTTP errors do not establish the persisted payment's final state.
            return new PaymentGatewayException(category, status, code, true);
        }
        return new PaymentGatewayException(
                failure instanceof ResourceAccessException
                        ? PaymentGatewayErrorCategory.TRANSPORT_RESULT_UNKNOWN
                        : PaymentGatewayErrorCategory.INVALID_RESPONSE,
                null,
                null,
                true);
    }

    private PaymentFlowStatus mapPaymentFlowStatus(String status) {

        return switch (status) {
            case "requires_payment_method" -> PaymentFlowStatus.REQUIRES_PAYMENT_METHOD;
            case "requires_confirmation" -> PaymentFlowStatus.REQUIRES_CONFIRMATION;
            case "requires_action" -> PaymentFlowStatus.REQUIRES_ACTION;
            case "processing" -> PaymentFlowStatus.PROCESSING;
            case "requires_capture" -> PaymentFlowStatus.REQUIRES_CAPTURE;
            case "succeeded" -> PaymentFlowStatus.SUCCEEDED;
            case "canceled" -> PaymentFlowStatus.CANCELED;
            default ->
                    throw new IllegalStateException(
                            "Unknown PAY.JP Payment Flow status: " + status);
        };
    }
}
