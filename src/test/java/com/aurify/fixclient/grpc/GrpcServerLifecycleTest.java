package com.aurify.fixclient.grpc;

import aurify.lphedge.v1.ExecutionReport;
import aurify.lphedge.v1.FixSession;
import aurify.lphedge.v1.LpHedgeGatewayGrpc;
import aurify.lphedge.v1.StreamExecutionReportsRequest;
import aurify.lphedge.v1.SubmitMarketOrderRequest;
import aurify.lphedge.v1.SubmitMarketOrderResponse;
import com.aurify.fixclient.canonical.enums.CanonicalOrdStatus;
import com.aurify.fixclient.canonical.event.CanonicalExecutionReport;
import com.aurify.fixclient.canonical.event.CanonicalOutboundRequest;
import com.aurify.fixclient.dispatch.OutboundFixDispatchService;
import com.aurify.fixclient.journal.ExecutionJournal;
import com.aurify.fixclient.config.ExecutionJournalProperties;
import com.aurify.fixclient.provider.OutboundPolicy;
import com.aurify.fixclient.session.DynamicSessionManager;
import com.aurify.fixclient.session.LpSessionEntry;
import com.aurify.fixclient.session.LpSessionRegistry;
import com.aurify.fixclient.session.LpSessionSpec;
import com.aurify.fixclient.session.SessionRole;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import quickfix.SessionID;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** AES-3200: a stop (deploy, restart) must not lose the answer to an order that is at the LP. */
class GrpcServerLifecycleTest {

    private final PendingOrderRegistry pendingOrders = new PendingOrderRegistry();
    private final CountDownLatch dispatched = new CountDownLatch(1);
    private GrpcServerLifecycle lifecycle;
    private ManagedChannel channel;

    @BeforeEach
    void start() {
        GrpcGatewayProperties properties = new GrpcGatewayProperties();
        properties.setPort(0);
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
                dispatched.countDown();
            }
        };
        LpHedgeGatewayService service = new LpHedgeGatewayService(dispatch, pendingOrders, properties, sessions,
                new ExecutionJournal(new ExecutionJournalProperties(), new LpSessionRegistry()),
                null, null, new OrderLatencyTracker(new SimpleMeterRegistry()));
        lifecycle = new GrpcServerLifecycle(service, properties);
        lifecycle.start();
        channel = ManagedChannelBuilder.forAddress("127.0.0.1", lifecycle.port()).usePlaintext().build();
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        lifecycle.stop();
    }

    @Test
    void stopWaitsForARunningOrderAndItsAnswerStillArrives() throws Exception {
        Future<SubmitMarketOrderResponse> answer = LpHedgeGatewayGrpc.newFutureStub(channel)
                .submitMarketOrder(order());
        assertTrue(dispatched.await(5, TimeUnit.SECONDS));
        CompletableFuture<Void> lpFills = CompletableFuture.runAsync(() -> pendingOrders.onExecutionReport(
                        CanonicalExecutionReport.builder()
                                .provider("fxcubic").clOrdId("ORDER-1").ordStatus(CanonicalOrdStatus.FILLED).build()),
                CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS));

        lifecycle.stop();

        assertTrue(lpFills.isDone(), "stop() returned while the order was still open");
        assertEquals("FILLED", answer.get(2, TimeUnit.SECONDS).getStatus());
    }

    @Test
    void anOpenStreamDoesNotHoldUpTheStop() throws Exception {
        CountDownLatch streamEnded = new CountDownLatch(1);
        LpHedgeGatewayGrpc.newStub(channel).streamExecutionReports(
                StreamExecutionReportsRequest.getDefaultInstance(), new StreamObserver<>() {
                    @Override public void onNext(ExecutionReport value) { }
                    @Override public void onError(Throwable t) { streamEnded.countDown(); }
                    @Override public void onCompleted() { streamEnded.countDown(); }
                });
        Thread.sleep(500); // let the stream reach the server

        long before = System.nanoTime();
        lifecycle.stop();

        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - before) < 5);
        assertTrue(streamEnded.await(2, TimeUnit.SECONDS), "the endless stream was left open");
    }

    private static SubmitMarketOrderRequest order() {
        return SubmitMarketOrderRequest.newBuilder()
                .setIdempotencyKey("IDEMP-1").setOrderId("ORDER-1").setLpAccountId("acct-1")
                .setSymbol("XAUUSD").setSide("BUY").setQuantity(1)
                .setSession(aurify.lphedge.v1.LpSessionSpec.newBuilder()
                        .setLpAccountId("acct-1").setProvider("fxcubic")
                        .setTrading(FixSession.newBuilder().setHost("127.0.0.1").setPort(1)
                                .setSenderCompId("SENDER").setTargetCompId("TARGET")))
                .build();
    }
}
