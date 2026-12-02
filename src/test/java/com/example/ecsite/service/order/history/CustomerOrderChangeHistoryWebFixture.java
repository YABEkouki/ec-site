package com.example.ecsite.service.order.history;

import java.time.Instant;
import java.util.*;
import com.example.ecsite.service.order.evidence.OrderContentSnapshot;
import static com.example.ecsite.service.order.history.OrderChangeEvidenceBundle.*;
import static com.example.ecsite.service.order.history.Feature125EvidenceFixture.*;
import static org.mockito.Mockito.mock;

/** Web tests reuse saved evidence, never the current catalogue or a database.
 * Feature154-C1: only Feature125 evidence remains. Paging, removal and escaping are rendered from verified
 * Feature125 changes ({@link #page}), because a multi-revision evidence bundle is not needed to check the page. */
public final class CustomerOrderChangeHistoryWebFixture {
    public static final String SCRIPT="<script>alert('history-xss')</script>";
    public static OrderChangeEvidenceBundle bundle(String scenario) {
        return switch(scenario) {
            case "retained" -> new Feature125EvidenceFixture(false).bundle();
            case "reauthorized" -> new Feature125EvidenceFixture(true).bundle();
            case "replacement" -> new Feature125EvidenceFixture(false,true).bundle();
            case "mixed" -> mixed();
            case "empty" -> OrderChangeHistoryVerifierTest.empty();
            case "none" -> incomplete();
            case "limit" -> limit();
            default -> throw new IllegalArgumentException("Unknown fixture");
        };
    }
    /** The page the view service builds for a verified result: "partial" (21 shown, 1 unverified), "many" (41),
     * "removed" (one item removed) and "xss" (product names with markup). */
    public static CustomerOrderChangeHistoryPage page(String scenario,int page) {
        var t=Instant.parse("2026-01-01T00:00:00Z");
        var result=switch(scenario) {
            case "partial" -> result(changes(21,t),true);
            case "many" -> result(changes(41,t),false);
            case "removed" -> result(List.of(new VerifiedOrderChange(1,"RETAIN_AUTH",t,
                snapshot(0,List.of(item(10,"商品A",2),item(11,"商品B",1))),snapshot(1,List.of(item(10,"商品A",2))))),false);
            case "xss" -> result(List.of(new VerifiedOrderChange(1,"RETAIN_AUTH",t,
                snapshot(0,List.of(item(10,SCRIPT,2))),snapshot(1,List.of(item(10,SCRIPT,1))))),false);
            default -> throw new IllegalArgumentException("Unknown fixture");
        };
        return new CustomerOrderChangeHistoryViewService(mock(CustomerOrderChangeHistoryReadService.class)).page(1L,result,page);
    }
    private static List<VerifiedOrderChange> changes(int count,Instant t) {
        var result=new ArrayList<VerifiedOrderChange>();
        for(int n=1;n<=count;n++)result.add(new VerifiedOrderChange(n,"RETAIN_AUTH",t.plusSeconds(n),
            snapshot(n-1,List.of(item(10,"商品",n+1))),snapshot(n,List.of(item(10,"商品",n)))));
        return result;
    }
    private static OrderChangeHistoryVerificationResult result(List<VerifiedOrderChange> changes,boolean unverifiedOne) {
        var decisions=new ArrayList<OrderChangeHistoryVerificationResult.HistoryDecision>();
        for(var c:changes)decisions.add(new OrderChangeHistoryVerificationResult.HistoryDecision(c.historyId(),
            OrderChangeHistoryVerificationResult.Classification.FEATURE125_CONFIRMED,c,List.of()));
        if(unverifiedOne)decisions.add(new OrderChangeHistoryVerificationResult.HistoryDecision(changes.size()+1,
            OrderChangeHistoryVerificationResult.Classification.UNVERIFIED,null,List.of(OrderChangeHistoryVerificationResult.Reason.LEGACY_NOT_IMPLEMENTED)));
        return new OrderChangeHistoryVerificationResult(Status.COMPLETE,unverifiedOne?OrderChangeHistoryVerificationResult.Displayability.PARTIAL
            :OrderChangeHistoryVerificationResult.Displayability.ALL,decisions,List.of());
    }
    private static OrderContentSnapshot.Item item(long id,String name,int quantity) {
        return new OrderContentSnapshot.Item(id,id+100,name,1,"分類",1000,quantity,1000*quantity,1,"ZERO","非課税",0);
    }
    private static OrderContentSnapshot snapshot(int revision,List<OrderContentSnapshot.Item> items) {
        int subtotal=items.stream().mapToInt(OrderContentSnapshot.Item::subtotal).sum();
        return new OrderContentSnapshot(1,1,2,revision,items,List.of(new OrderContentSnapshot.Charge(1,"SHIPPING","送料・梱包料",550,1,"ZERO","非課税",0,10)),
            subtotal,550,0,subtotal+550);
    }
    /** A Feature125 change plus an older history without Feature125 evidence, which stays unverified (PARTIAL). */
    private static OrderChangeEvidenceBundle mixed() {
        var f=new Feature125EvidenceFixture(false);
        f.add(EvidenceSet.HISTORIES,row("id",90,"order_id",1,"evidence_version",null,"previous_history_id",null));
        return f.bundle();
    }
    private static OrderChangeEvidenceBundle incomplete() {
        var b=OrderChangeHistoryVerifierTest.empty();return new OrderChangeEvidenceBundle(b.status(),b.order(),Map.of(),b.coverage(),List.of());
    }
    private static OrderChangeEvidenceBundle limit() {
        var b=OrderChangeHistoryVerifierTest.empty();return new OrderChangeEvidenceBundle(Status.LIMIT_EXCEEDED,b.order(),Map.of(),b.coverage(),List.of());
    }
}
