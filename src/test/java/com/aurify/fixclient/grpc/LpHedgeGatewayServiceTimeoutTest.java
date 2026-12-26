package com.aurify.fixclient.grpc;

import aurify.lphedge.v1.FixSession;
import aurify.lphedge.v1.SubmitMarketOrderRequest;
import aurify.lphedge.v1.SubmitMarketOrderResponse;
import com.aurify.fixclient.canonical.enums.CanonicalOrdStatus;
import com.aurify.fixclient.canonical.event.CanonicalExecutionReport;
import com.aurify.fixclient.canonical.event.CanonicalOutboundRequest;
import com.aurify.fixclient.config.ExecutionJournalProperties;
import com.aurify.fixclient.dispatch.OutboundFixDispatchService;
import com.aurify.fixclient.journal.ExecutionJournal;
import com.aurify.fixclient.provider.OutboundPolicy;
import com.aurify.fixclient.session.DynamicSessionManager;
import com.aurify.fixclient.session.LpSessionEntry;
import com.aurify.fixclient.session.LpSessionRegistry;
import com.aurify.fixclient.session.LpSessionSpec;
import com.aurify.fixclient.session.SessionRole;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import quickfix.SessionID;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class LpHedgeGatewayServiceTimeoutTest {

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    private LpHedgeGatewayService serviceWithOrderTimeout(long orderTimeoutMs) {
        GrpcGatewayProperties properties = new GrpcGatewayProperties();
        properties.setOrderTimeoutMs(orderTimeoutMs);
        return new LpHedgeGatewayService(null, null, properties, null, null, null, null, null);
    }

    private final PendingOrderRegistry pendingOrders = new PendingOrderRegistry();
    private final AtomicInteger dispatches = new AtomicInteger();
    private final List<SubmitMarketOrderResponse> answers = new ArrayList<>();

    /** AES-3200: a caller that has given up treats the order as dead, so it must not reach the LP. */
    @Test
    void anOrderWhoseCallerCancelledIsNotSent() {
        Context.CancellableContext cancelled = Context.current().withCancellation();
        cancelled.cancel(null);

        cancelled.run(this::submit);

        assertNotSent();
    }

    @Test
    void anOrderWithLessThanASecondOfDeadlineLeftIsNotSent() {
        for (long millisLeft : new long[]{0L, 800L}) {
            answers.clear();
            Context.current()
                    .withDeadline(Deadline.after(millisLeft, TimeUnit.MILLISECONDS), scheduler)
                    .run(this::submit);

            assertNotSent();
        }
    }

    /** "Not sent" about a duplicate would be false: the original is already at the LP. */
    @Test
    void aLateDuplicateOfASentOrderIsNeverAnsweredNotSent() {
        pendingOrders.register("IDEMP-1", "ORDER-1");
        pendingOrders.onExecutionReport(CanonicalExecutionReport.builder()
                .provider("fxcubic").clOrdId("ORDER-1").ordStatus(CanonicalOrdStatus.FILLED).build());

        Context.current()
                .withDeadline(Deadline.after(800, TimeUnit.MILLISECONDS), scheduler)
                .run(this::submit);

        assertEquals("FILLED", answers.get(0).getStatus());
        assertEquals(0, dispatches.get());
    }

    private void assertNotSent() {
        assertEquals(0, dispatches.get(), "the order must not be dispatched");
        assertEquals("FIX_NOT_SENT", answers.get(0).getErrorCode());
    }

    private void submit() {
        DynamicSessionManager sessions = new DynamicSessionManager(null, null, null, null, null, null) {
            @Override
            public LpSessionEntry ensureSession(LpSessionSpec spec, SessionRole role) {
                return new LpSessionEntry(spec.lpAccountId(), role,
                        new SessionID("FIX.4.3", "SENDER", "TARGET"), "fxcubic", "");
            }
        };
        OutboundFixDispatchService dispatch = new OutboundFixDispatchService(null, null, null) {
            @Override
            public void dispatchOrThrow(CanonicalOutboundRequest request, OutboundPolicy policy,
                                        SessionID sessionId, String lpAccountId) {
                dispatches.incrementAndGet();
            }
        };
        GrpcGatewayProperties properties = new GrpcGatewayProperties();
        properties.setOrderTimeoutMs(100);
        new LpHedgeGatewayService(dispatch, pendingOrders, properties, sessions,
                new ExecutionJournal(new ExecutionJournalProperties(), new LpSessionRegistry()), null, null,
                new OrderLatencyTracker(new SimpleMeterRegistry()))
                .submitMarketOrder(SubmitMarketOrderRequest.newBuilder()
                        .setIdempotencyKey("IDEMP-1").setOrderId("ORDER-1").setLpAccountId("acct-1")
                        .setSymbol("XAUUSD").setSide("BUY").setQuantity(1)
                        .setSession(aurify.lphedge.v1.LpSessionSpec.newBuilder()
                                .setLpAccountId("acct-1").setProvider("fxcubic")
                                .setTrading(FixSession.newBuilder().setHost("127.0.0.1").setPort(1)
                                        .setSenderCompId("SENDER").setTargetCompId("TARGET")))
                        .build(), new StreamObserver<>() {
                    @Override public void onNext(SubmitMarketOrderResponse value) { answers.add(value); }
                    @Override public void onError(Throwable t) { throw new AssertionError(t); }
                    @Override public void onCompleted() { }
                });
    }

    @Test
    void withoutADeadlineTheConfiguredTimeoutApplies() {
        assertEquals(10_000L, serviceWithOrderTimeout(10_000L).timeoutMs());
    }

    @Test
    void answersBeforeTheCallerDeadlineSoTheReasonIsNotLostToDeadlineExceeded() throws Exception {
        // The caller (Node) sends a 10s deadline and the gateway is configured
        // for 10s too. Waiting the full 10s means the caller gives up first and
        // sees DEADLINE_EXCEEDED rather than FIX_EXECUTION_REPORT_TIMEOUT.
        LpHedgeGatewayService service = serviceWithOrderTimeout(10_000L);
        Deadline callerDeadline = Deadline.after(10, TimeUnit.SECONDS);

        long timeout = Context.current().withDeadline(callerDeadline, scheduler)
                .call(service::timeoutMs);

        assertTrue(timeout < 10_000L, "must finish inside the caller's deadline, got " + timeout);
        assertTrue(timeout > 8_000L, "but should still use most of it, got " + timeout);
    }

    @Test
    void theConfiguredTimeoutStillCapsAGenerousDeadline() throws Exception {
        LpHedgeGatewayService service = serviceWithOrderTimeout(3_000L);

        long timeout = Context.current()
                .withDeadline(Deadline.after(60, TimeUnit.SECONDS), scheduler)
                .call(service::timeoutMs);

        assertEquals(3_000L, timeout);
    }

    @Test
    void anAlreadyExpiredDeadlineNeverProducesANegativeWait() throws Exception {
        LpHedgeGatewayService service = serviceWithOrderTimeout(10_000L);

        long timeout = Context.current()
                .withDeadline(Deadline.after(1, TimeUnit.MILLISECONDS), scheduler)
                .call(service::timeoutMs);

        assertTrue(timeout >= 1, "timeout must stay positive, got " + timeout);
    }
}
