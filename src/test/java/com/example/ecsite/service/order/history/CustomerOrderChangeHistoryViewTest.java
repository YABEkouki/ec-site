package com.example.ecsite.service.order.history;

import java.time.*;
import java.util.*;
import java.util.stream.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.*;
import org.springframework.security.access.AccessDeniedException;
import com.example.ecsite.exception.OrderNotFoundException;
import com.example.ecsite.service.order.evidence.OrderContentSnapshot;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.example.ecsite.service.order.history.OrderChangeEvidenceBundle.*;

class CustomerOrderChangeHistoryViewTest {
    final CustomerOrderChangeHistoryMapper mapper=new CustomerOrderChangeHistoryMapper();
    static VerifiedOrderChange confirmed(Feature125EvidenceFixture f){return new OrderChangeHistoryVerifier().verify(f.bundle()).verifiedChanges().getFirst();}
    @ParameterizedTest @ValueSource(booleans={false,true}) void feature125SavedSnapshots(boolean reauthorize){
        var v=confirmed(new Feature125EvidenceFixture(reauthorize));var e=mapper.map(v);
        assertEquals(v.before().totalAmount(),e.before().totalAmount());assertEquals(v.after().chargeTotal(),e.after().shipping());
        assertEquals(v.after().taxAmount(),e.after().taxAmount());assertEquals(v.changedAt().atZone(ZoneId.of("Asia/Tokyo")).toLocalDateTime(),e.changedAt());
        assertFalse(e.items().isEmpty());assertEquals(CustomerOrderChangeTaxCapability.SAVED_TOTAL_ONLY,e.taxCapability());
    }
    @Test void equalAmountReplacementIsNotDropped(){var e=mapper.map(confirmed(new Feature125EvidenceFixture(false,true)));assertEquals(e.before().totalAmount(),e.after().totalAmount());assertEquals(2,e.items().size());assertTrue(e.items().stream().anyMatch(i->i.kind()==CustomerOrderChangeItemDelta.Kind.ADDED));assertTrue(e.items().stream().anyMatch(i->i.kind()==CustomerOrderChangeItemDelta.Kind.REMOVED));}
    static VerifiedOrderChange change(long id,int revision,Instant time){var v=confirmed(new Feature125EvidenceFixture(false));return new VerifiedOrderChange(id,v.route(),time,snapshot(v.before(),revision-1),snapshot(v.after(),revision));}
    static OrderContentSnapshot snapshot(OrderContentSnapshot s,int revision){return new OrderContentSnapshot(s.schemaVersion(),s.orderId(),s.customerId(),revision,s.items(),s.charges(),s.itemSubtotal(),s.chargeTotal(),s.taxAmount(),s.totalAmount());}
    @Test void clocksCannotReverseRevisionAcrossEpochs(){var t=Instant.parse("2026-01-01T00:00:00Z");var first=change(1,1,t.plusSeconds(10));var second=change(2,2,t);assertEquals(List.of(second,first),new CustomerOrderChangeHistoryOrdering().order(List.of(first,second)));}
    @Test void duplicateRevisionIsContractFailure(){var t=Instant.EPOCH;assertThrows(IllegalStateException.class,()->new CustomerOrderChangeHistoryOrdering().order(List.of(change(1,1,t),change(2,1,t))));}
    CustomerOrderChangeHistoryPage load(OrderChangeEvidenceBundle b,int page){var read=mock(CustomerOrderChangeHistoryReadService.class);when(read.readForCustomer(1)).thenReturn(b);return new CustomerOrderChangeHistoryViewService(read).load(1L,page);}
    @Test void emptyIsNormalAll(){var p=load(OrderChangeHistoryVerifierTest.empty(),1);assertEquals(CustomerOrderChangeHistoryPage.State.ALL,p.state());assertTrue(p.entries().isEmpty());assertEquals(1,p.totalPages());}
    @Test void limitHasNoUsableEntries(){var b=OrderChangeHistoryVerifierTest.empty();var p=load(new OrderChangeEvidenceBundle(Status.LIMIT_EXCEEDED,b.order(),Map.of(),b.coverage(),List.of()),1);assertEquals(CustomerOrderChangeHistoryPage.State.LIMIT_EXCEEDED,p.state());assertTrue(p.entries().isEmpty());}
    @Test void completeMissingCollectionsIsNoneNotEmptyAll(){var b=OrderChangeHistoryVerifierTest.empty();var p=load(new OrderChangeEvidenceBundle(Status.COMPLETE,b.order(),Map.of(),b.coverage(),List.of()),1);assertEquals(CustomerOrderChangeHistoryPage.State.NONE,p.state());assertFalse(p.warnings().isEmpty());}
    /** Feature154-C1: paging is checked on Feature125 changes (the legacy fixtures are gone). */
    static OrderChangeHistoryVerificationResult many(int count,boolean unverifiedOne){
        var t=Instant.parse("2026-01-01T00:00:00Z");var decisions=new ArrayList<OrderChangeHistoryVerificationResult.HistoryDecision>();
        for(int n=1;n<=count;n++)decisions.add(new OrderChangeHistoryVerificationResult.HistoryDecision(n,OrderChangeHistoryVerificationResult.Classification.FEATURE125_CONFIRMED,change(n,n,t.plusSeconds(n)),List.of()));
        if(unverifiedOne)decisions.add(new OrderChangeHistoryVerificationResult.HistoryDecision(count+1,OrderChangeHistoryVerificationResult.Classification.UNVERIFIED,null,List.of(OrderChangeHistoryVerificationResult.Reason.LEGACY_NOT_IMPLEMENTED)));
        return new OrderChangeHistoryVerificationResult(Status.COMPLETE,unverifiedOne?OrderChangeHistoryVerificationResult.Displayability.PARTIAL:OrderChangeHistoryVerificationResult.Displayability.ALL,decisions,List.of());
    }
    CustomerOrderChangeHistoryPage page(OrderChangeHistoryVerificationResult r,int page){return new CustomerOrderChangeHistoryViewService(mock(CustomerOrderChangeHistoryReadService.class)).page(1L,r,page);}
    @ParameterizedTest @ValueSource(ints={19,20,21,40,41}) void pageBoundaries(int count){var p=page(many(count,false),1);assertEquals(count,p.totalEntries());assertEquals(Math.min(count,20),p.entries().size());assertEquals((count+19)/20,p.totalPages());var end=page(many(count,false),Integer.MAX_VALUE);assertEquals(end.totalPages(),end.page());assertEquals(count-(end.page()-1)*20,end.entries().size());}
    @Test void newestRevisionComesFirst(){var p=page(many(3,false),1);assertEquals(List.of(3L,2L,1L).size(),p.entries().size());assertTrue(p.entries().get(0).changedAt().isAfter(p.entries().get(2).changedAt()));}
    @Test void partialWarningSurvivesEveryPage(){var r=many(21,true);for(int n:List.of(1,2,99)){var p=page(r,n);assertEquals(CustomerOrderChangeHistoryPage.State.PARTIAL,p.state());assertFalse(p.warnings().isEmpty());assertEquals(21,p.totalEntries());}}
    @Test void unverifiedOlderHistoryIsNotShown(){var f=new Feature125EvidenceFixture(false);f.add(EvidenceSet.HISTORIES,Feature125EvidenceFixture.row("id",90,"order_id",1,"evidence_version",null,"previous_history_id",null));var p=load(f.bundle(),1);assertEquals(CustomerOrderChangeHistoryPage.State.PARTIAL,p.state());assertEquals(1,p.totalEntries());}
    @ParameterizedTest @ValueSource(ints={0,-1,Integer.MIN_VALUE}) void invalidPageRejected(int page){assertThrows(IllegalArgumentException.class,()->load(OrderChangeHistoryVerifierTest.empty(),page));}
    @Test void authorizationExceptionsPropagate(){for(RuntimeException ex:List.of(new AccessDeniedException("private"),new OrderNotFoundException(1L))){var r=mock(CustomerOrderChangeHistoryReadService.class);when(r.readForCustomer(1)).thenThrow(ex);assertSame(ex,assertThrows(ex.getClass(),()->new CustomerOrderChangeHistoryViewService(r).load(1L,1)));}}
    @Test void connectionAndTimeoutUnavailable(){for(RuntimeException ex:List.of(new DataAccessResourceFailureException("secret"),new QueryTimeoutException("secret"))){var r=mock(CustomerOrderChangeHistoryReadService.class);when(r.readForCustomer(1)).thenThrow(ex);var p=new CustomerOrderChangeHistoryViewService(r).load(1L,1);assertEquals(CustomerOrderChangeHistoryPage.State.UNAVAILABLE,p.state());assertTrue(p.entries().isEmpty());assertFalse(p.toString().contains("secret"));}}
    @Test void internalContractsAndSqlBugsPropagate(){for(RuntimeException ex:List.of(new IllegalStateException("tx"),new InvalidDataAccessResourceUsageException("SQL"))){var r=mock(CustomerOrderChangeHistoryReadService.class);when(r.readForCustomer(1)).thenThrow(ex);assertSame(ex,assertThrows(ex.getClass(),()->new CustomerOrderChangeHistoryViewService(r).load(1L,1)));}}
    @Test void dtoRecordsHaveOnlyDisplayFields(){for(Class<?> c:List.of(CustomerOrderChangeHistoryPage.class,CustomerOrderChangeHistoryEntry.class,CustomerOrderChangeItemDelta.class,CustomerOrderChangeItemDelta.Side.class,CustomerOrderChangeAmounts.class)){for(var component:c.getRecordComponents()){assertFalse(component.getName().matches("(?i).*(payment|transaction|admission|operation|historyId|revision|snapshot|payload|fingerprint|digest|diagnostic).*"),component.toString());assertFalse(component.getType().getName().contains("Evidence"));}}}
    @Test void pureComponentsHaveNoInfrastructureFields(){for(Class<?> c:List.of(CustomerOrderChangeHistoryMapper.class,CustomerOrderChangeHistoryOrdering.class))for(var field:c.getDeclaredFields())assertFalse(field.getType().getName().matches(".*(Repository|Gateway|DataSource|Jdbc|SecurityContext|Clock).*"));}
    @Test void databaseConnectionFailureDuringTransactionStartupIsUnavailable(){
        for (Throwable cause : List.of(new java.sql.SQLTransientConnectionException("secret"), new java.sql.SQLNonTransientConnectionException("secret"), new java.sql.SQLTimeoutException("secret"), new java.sql.SQLException("unreachable", "08001"))) {
            var r=mock(CustomerOrderChangeHistoryReadService.class);
            when(r.readForCustomer(1)).thenThrow(new org.springframework.transaction.CannotCreateTransactionException("startup",cause));
            assertEquals(CustomerOrderChangeHistoryPage.State.UNAVAILABLE,new CustomerOrderChangeHistoryViewService(r).load(1L,1).state());
        }
    }
    @Test void transactionStartupContractFailurePropagates(){
        var r=mock(CustomerOrderChangeHistoryReadService.class);
        var ex=new org.springframework.transaction.CannotCreateTransactionException("configuration",new IllegalStateException("contract"));
        when(r.readForCustomer(1)).thenThrow(ex);
        assertSame(ex,assertThrows(ex.getClass(),()->new CustomerOrderChangeHistoryViewService(r).load(1L,1)));
    }
    @Test void unchangedSavedItemIsNotIncluded(){
        var v=confirmed(new Feature125EvidenceFixture(false));
        var unchanged=new OrderContentSnapshot.Item(999,999,"unchanged",1,"category",0,1,0,1,"ZERO","zero",0);
        var b=v.before();var a=v.after();var bi=new ArrayList<>(b.items());bi.add(unchanged);var ai=new ArrayList<>(a.items());ai.add(unchanged);
        var before=new OrderContentSnapshot(b.schemaVersion(),b.orderId(),b.customerId(),b.contentRevision(),bi,b.charges(),b.itemSubtotal(),b.chargeTotal(),b.taxAmount(),b.totalAmount());
        var after=new OrderContentSnapshot(a.schemaVersion(),a.orderId(),a.customerId(),a.contentRevision(),ai,a.charges(),a.itemSubtotal(),a.chargeTotal(),a.taxAmount(),a.totalAmount());
        var e=mapper.map(new VerifiedOrderChange(v.historyId(),v.route(),v.changedAt(),before,after));
        assertTrue(e.items().stream().noneMatch(i->(i.before()!=null&&i.before().productName().equals("unchanged"))||(i.after()!=null&&i.after().productName().equals("unchanged"))));
    }

}
