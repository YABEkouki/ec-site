package com.example.ecsite.payment.payjp;

import com.fasterxml.jackson.annotation.*;

import tools.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Nullable provider observations, never an authorization to Capture/Cancel or switch an order.
 * expired_at semantics are not assumed to be an authorization-valid-until guarantee. */
@JsonIgnoreProperties(ignoreUnknown=true)
public record PayJpPaymentFlowObservation(String id,String status,Long amount,String currency,
    @JsonProperty("amount_received") Long amountReceived,
    @JsonProperty("amount_capturable") Long amountCapturable,
    @JsonProperty("capture_method") String captureMethod,Boolean livemode,
    @JsonProperty("expired_at") OffsetDateTime expiredAt,
    @JsonProperty("canceled_at") OffsetDateTime canceledAt,Map<String,Object> metadata,
    @JsonIgnore boolean amountReceivedPresent,
    @JsonIgnore OldAuthorizationCancellationEvidence oldCancellationEvidence){
    public PayJpPaymentFlowObservation{
        if(metadata!=null)metadata=Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
    /** A Java caller supplying the received value explicitly also supplies its presence. */
    public PayJpPaymentFlowObservation(String id,String status,Long amount,String currency,Long amountReceived,
            Long amountCapturable,String captureMethod,Boolean livemode,OffsetDateTime expiredAt,
            OffsetDateTime canceledAt,Map<String,Object> metadata){
        this(id,status,amount,currency,amountReceived,amountCapturable,captureMethod,livemode,expiredAt,canceledAt,metadata,true);
    }
    public PayJpPaymentFlowObservation(String id,String status,Long amount,String currency,Long received,
            Long capturable,String method,Boolean mode,OffsetDateTime expired,OffsetDateTime canceled,
            Map<String,Object> metadata,boolean present){
        this(id,status,amount,currency,received,capturable,method,mode,expired,canceled,metadata,present,null);
    }
    /** Only the order-change GET boundary supplies raw-tree evidence; DTO constructors do not infer it. */
    public PayJpPaymentFlowObservation withOldCancellationEvidence(OldAuthorizationCancellationEvidence evidence){
        return new PayJpPaymentFlowObservation(id,status,amount,currency,amountReceived,amountCapturable,captureMethod,
            livemode,expiredAt,canceledAt,metadata,amountReceivedPresent,evidence);
    }
    @JsonCreator
    public static PayJpPaymentFlowObservation fromJson(@JsonProperty("id") String id,@JsonProperty("status") String status,
            @JsonProperty("amount") Long amount,@JsonProperty("currency") String currency,
            @JsonProperty("amount_received") JsonNode received,@JsonProperty("amount_capturable") JsonNode capturable,
            @JsonProperty("capture_method") String captureMethod,@JsonProperty("livemode") Boolean livemode,
            @JsonProperty("expired_at") OffsetDateTime expiredAt,@JsonProperty("canceled_at") OffsetDateTime canceledAt,
            @JsonProperty("metadata") Map<String,Object> metadata){
        return new PayJpPaymentFlowObservation(id,status,amount,currency,integerOrNull(received),integerOrNull(capturable),
            captureMethod,livemode,expiredAt,canceledAt,metadata,received!=null&&!received.isMissingNode());
    }
    private static Long integerOrNull(JsonNode value){
        if(value==null||value.isNull()||value.isMissingNode())return null;
        if(!value.isIntegralNumber()||!value.canConvertToLong())
            throw new IllegalArgumentException("Observed received/capturable amount must be a signed 64-bit integer or null");
        return value.longValue();
    }
    /** Evidence only: identity, purpose, lease/locks and durable Cancel decision remain caller responsibilities. */
    public boolean hasUncapturedAuthorization(int expectedAmount){
        return "requires_capture".equals(status)&&amount!=null&&amount==expectedAmount
            &&amountCapturable!=null&&amountCapturable==expectedAmount&&amountReceivedPresent
            &&(amountReceived==null||amountReceived==0L);
    }
    @Override public String toString(){return "PayJpPaymentFlowObservation[redacted]";}
}
