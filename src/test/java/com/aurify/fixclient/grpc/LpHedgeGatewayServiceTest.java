package com.aurify.fixclient.grpc;

import aurify.lphedge.v1.SessionStatusRequest;
import aurify.lphedge.v1.SessionStatusResponse;
import aurify.lphedge.v1.SubmitMarketOrderRequest;
import com.aurify.fixclient.session.DynamicSessionManager;
import com.aurify.fixclient.session.LpSessionEntry;
import com.aurify.fixclient.session.SessionRole;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;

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
}
