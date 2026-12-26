package com.aurify.fixclient.grpc;

import aurify.lphedge.v1.CloseSessionRequest;
import aurify.lphedge.v1.FixSession;
import aurify.lphedge.v1.SessionStatusRequest;
import aurify.lphedge.v1.SessionStatusResponse;
import aurify.lphedge.v1.SubmitMarketOrderRequest;
import aurify.lphedge.v1.SubmitMarketOrderResponse;
import com.aurify.fixclient.canonical.event.CanonicalEvent;
import com.aurify.fixclient.canonical.event.CanonicalOutboundRequest;
import com.aurify.fixclient.dispatch.OutboundFixDispatchService;
import com.aurify.fixclient.provider.LiquidityProviderAdapter;
import com.aurify.fixclient.provider.OutboundPolicy;
import com.aurify.fixclient.provider.ProviderAdapterRegistry;
import com.aurify.fixclient.provider.ProviderCapabilities;
import com.aurify.fixclient.provider.ValidationResult;
import com.aurify.fixclient.session.DirectSessionControlService;
import com.aurify.fixclient.session.LpSessionRegistry;
import com.aurify.fixclient.session.LpSessionSpec;
import com.aurify.fixclient.session.DynamicSessionManager;
import com.aurify.fixclient.session.LpSessionEntry;
import com.aurify.fixclient.session.SessionRole;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import quickfix.Message;
import quickfix.SessionID;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link LpHedgeGatewayService#resolveOrderQty} carries the whole
 * grams-to-venue-units contract for one order: prefer the decimal field,
 * fall back to the legacy integer, and reject anything the FIX side could
 * not send (non-numeric, non-positive, too many decimal places, or above the
 * caller's per-symbol cap). Tested directly rather than through the full
 * gRPC service because it needs no session, dispatch, or journal to exercise.
 */
class LpHedgeGatewayServiceTest {

    private SubmitMarketOrderRequest.Builder request() {
        return SubmitMarketOrderRequest.newBuilder()
                .setIdempotencyKey("IDEMP-1")
                .setOrderId("ORDER-1")
                .setLpAccountId("LP-1")
                .setSymbol("XAUUSD")
                .setSide("BUY");
    }

    @Test
    void decimalQuantityIsPreferredOverLegacyInteger() {
        BigDecimal qty = LpHedgeGatewayService.resolveOrderQty(
                request().setQuantity(3).setQuantityDecimal("3.21").build());

        assertEquals(new BigDecimal("3.21"), qty);
    }

    @Test
    void legacyIntegerQuantityIsUsedWhenDecimalIsEmpty() {
        BigDecimal qty = LpHedgeGatewayService.resolveOrderQty(
                request().setQuantity(100).build());

        assertEquals(BigDecimal.valueOf(100), qty);
    }

    @Test
    void nonNumericDecimalQuantityIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> LpHedgeGatewayService.resolveOrderQty(
                        request().setQuantityDecimal("not-a-number").build()));

        assertEquals(true, e.getMessage().startsWith("INVALID_QUANTITY"));
    }

    @Test
    void zeroQuantityIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> LpHedgeGatewayService.resolveOrderQty(
                        request().setQuantityDecimal("0").build()));

        assertEquals(true, e.getMessage().startsWith("INVALID_QUANTITY"));
    }

    @Test
    void negativeQuantityIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> LpHedgeGatewayService.resolveOrderQty(
                        request().setQuantityDecimal("-1.5").build()));

        assertEquals(true, e.getMessage().startsWith("INVALID_QUANTITY"));
    }

    @Test
    void scaleAboveEightDecimalPlacesIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> LpHedgeGatewayService.resolveOrderQty(
                        request().setQuantityDecimal("1.123456789").build()));

        assertEquals(true, e.getMessage().startsWith("INVALID_QUANTITY"));
    }

    @Test
    void quantityWithinMaxQuantityIsAccepted() {
        BigDecimal qty = LpHedgeGatewayService.resolveOrderQty(
                request().setQuantityDecimal("3.21").setMaxQuantity("5").build());

        assertEquals(new BigDecimal("3.21"), qty);
    }

    @Test
    void quantityAboveMaxQuantityIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> LpHedgeGatewayService.resolveOrderQty(
                        request().setQuantityDecimal("6").setMaxQuantity("5").build()));

        assertEquals(true, e.getMessage().startsWith("QUANTITY_ABOVE_MAX"));
    }

    @Test
    void invalidMaxQuantityIsRejectedAsInvalidQuantity() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> LpHedgeGatewayService.resolveOrderQty(
                        request().setQuantityDecimal("3.21").setMaxQuantity("not-a-number").build()));

        assertEquals(true, e.getMessage().startsWith("INVALID_QUANTITY"));
    }

    @Test
    void emptyMaxQuantityMeansNoCap() {
        BigDecimal qty = LpHedgeGatewayService.resolveOrderQty(
                request().setQuantityDecimal("1000000").setMaxQuantity("").build());

        assertEquals(new BigDecimal("1000000"), qty);
    }

    /** AES-3200: the fingerprint is a digest of the FIX password and must not leave the gateway. */
    @Test
    void sessionStatusCarriesNoFingerprint() {
        LpSessionEntry entry = new LpSessionEntry("LP-1", SessionRole.TRADING,
                new SessionID("FIX.4.3", "SENDER", "TARGET"), "fxcubic", "digest-of-the-password");
        DynamicSessionManager sessions = new DynamicSessionManager(null, null, null, null, null, null) {
            @Override
            public LpSessionEntry statusOf(String lpAccountId, SessionRole role) {
                return entry;
            }
        };
        LpHedgeGatewayService service =
                new LpHedgeGatewayService(null, null, null, sessions, null, null, null, null);
        List<SessionStatusResponse> answers = new ArrayList<>();

        service.getSessionStatus(SessionStatusRequest.newBuilder().setLpAccountId("LP-1").build(),
                new StreamObserver<>() {
                    @Override public void onNext(SessionStatusResponse value) { answers.add(value); }
                    @Override public void onError(Throwable t) { throw new AssertionError(t); }
                    @Override public void onCompleted() { }
                });

        assertEquals("", answers.get(0).getSpecFingerprint());
    }

    @Test
    void closeSessionByAccountAloneClosesOnlyItsTradingSession() {
        assertEquals(List.of("LP-1 TRADING"), closedBy(CloseSessionRequest.newBuilder()));
    }

    @Test
    void closeSessionWithAllRolesAlsoClosesThePricingSession() {
        assertEquals(List.of("LP-1 TRADING", "LP-1 PRICING"),
                closedBy(CloseSessionRequest.newBuilder().setAllRoles(true)));
    }

    /** AES-3200: credentials moved to another LP account must not stay held by the old one. */
    @Test
    void closeSessionWithCompIdsClosesWhicheverAccountHoldsThem() {
        assertEquals(List.of("LP-1 TRADING", "OLD TRADING"), closedBy(CloseSessionRequest.newBuilder()
                .setSenderCompId("MOVED_SENDER").setTargetCompId("MOVED_TARGET")));
    }

    /** The "LP-1 TRADING" style names of the sessions one CloseSession call asked to close. */
    private List<String> closedBy(CloseSessionRequest.Builder request) {
        LpSessionRegistry registry = new LpSessionRegistry();
        registry.put(new LpSessionEntry("OLD", SessionRole.TRADING,
                new SessionID("FIX.4.3", "MOVED_SENDER", "MOVED_TARGET"), "fxcubic", ""));
        registry.put(new LpSessionEntry("OTHER", SessionRole.TRADING,
                new SessionID("FIX.4.3", "MOVED_SENDER", "ANOTHER_TARGET"), "fxcubic", ""));
        List<String> closed = new ArrayList<>();
        DynamicSessionManager sessions = new DynamicSessionManager(null, null, null, null, registry, null) {
            @Override
            public boolean closeSession(String lpAccountId, SessionRole role) {
                closed.add(lpAccountId + " " + role);
                return true;
            }
        };

        new LpHedgeGatewayService(null, null, null, sessions, null, null, null, null)
                .closeSession(request.setLpAccountId("LP-1").build(), new StreamObserver<>() {
                    @Override public void onNext(SessionStatusResponse value) { }
                    @Override public void onError(Throwable t) { throw new AssertionError(t); }
                    @Override public void onCompleted() { }
                });

        return closed;
    }

    /** AES-3200: nothing reached Session.sendToTarget, so the order certainly does not exist at the LP. */
    @Test
    void anOrderThatFailsBeforeTheSendIsAnsweredFixNotSent() {
        assertEquals("FIX_NOT_SENT", submitThroughRealDispatch(List.of()));
    }

    /** Once the send was attempted the message may be stored and sent later: unknown, not "not sent". */
    @Test
    void anOrderThatFailsAtTheSendStaysFixSendFailed() {
        assertEquals("FIX_SEND_FAILED", submitThroughRealDispatch(List.of(new StubAdapter())));
    }

    private String submitThroughRealDispatch(List<LiquidityProviderAdapter> adapters) {
        DynamicSessionManager sessions = new DynamicSessionManager(null, null, null, null, null, null) {
            @Override
            public LpSessionEntry ensureSession(LpSessionSpec spec, SessionRole role) {
                return new LpSessionEntry(spec.lpAccountId(), role,
                        new SessionID("FIX.4.3", "NOBODY", "NOWHERE"), "fxcubic", "");
            }
        };
        LpHedgeGatewayService service = new LpHedgeGatewayService(
                new OutboundFixDispatchService(new ProviderAdapterRegistry(adapters, new LpSessionRegistry()),
                        null, CircuitBreakerRegistry.ofDefaults()),
                new PendingOrderRegistry(), new GrpcGatewayProperties(), sessions,
                null, null, null, new OrderLatencyTracker(new SimpleMeterRegistry()));
        List<SubmitMarketOrderResponse> answers = new ArrayList<>();

        service.submitMarketOrder(
                request().setQuantity(1).setSession(aurify.lphedge.v1.LpSessionSpec.newBuilder()
                        .setLpAccountId("LP-1").setProvider("fxcubic")
                        .setTrading(FixSession.newBuilder().setHost("127.0.0.1").setPort(1)
                                .setSenderCompId("NOBODY").setTargetCompId("NOWHERE"))).build(),
                new StreamObserver<>() {
                    @Override public void onNext(SubmitMarketOrderResponse value) { answers.add(value); }
                    @Override public void onError(Throwable t) { throw new AssertionError(t); }
                    @Override public void onCompleted() { }
                });

        return answers.get(0).getErrorCode();
    }

    /** Passes validation and builds an empty message: enough to reach the send. */
    private static final class StubAdapter implements LiquidityProviderAdapter {
        @Override public String providerName() { return "fxcubic"; }
        @Override public ProviderCapabilities capabilities() { return null; }
        @Override public CanonicalEvent mapIncoming(Message message, SessionID sessionId) { return null; }
        @Override public Message buildOutgoing(CanonicalOutboundRequest request, OutboundPolicy policy,
                                               SessionID sessionId) { return new Message(); }
        @Override public void onPostLogonStartup(SessionID sessionId, DirectSessionControlService control) { }
        @Override public ValidationResult validateOutbound(CanonicalOutboundRequest request, OutboundPolicy policy) {
            return ValidationResult.ok();
        }
        @Override public String normalizeSymbol(String rawSymbol, OutboundPolicy policy) { return rawSymbol; }
    }
}
