package com.aurify.fixclient.grpc;

import aurify.lphedge.v1.FixSession;
import com.aurify.fixclient.session.LpSessionSpec;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LpSessionSpecMapperTest {

    private static aurify.lphedge.v1.LpSessionSpec.Builder stonex() {
        FixSession order = FixSession.newBuilder()
                .setHost("fx.example.com").setPort(13976)
                .setSenderCompId("order.APITESTINTM.082").setTargetCompId("demo.fxgrid")
                .setUsername("API82").setPassword("secret")
                .setSenderSubId("APITESTINTM")
                .build();
        FixSession quote = order.toBuilder().setPort(13975).setSenderCompId("quote.APITESTINTM.082").build();
        return aurify.lphedge.v1.LpSessionSpec.newBuilder()
                .setLpAccountId("acct-stonex").setProvider("stonex").setFixVersion("FIX.4.3")
                .setTrading(order).setPricing(quote)
                .addAllowedSymbols("XAUUSD")
                .setDeliverToCompId("BRKD");
    }

    @Test
    void stonexFieldsReachTheDomainSpec() {
        LpSessionSpec spec = LpSessionSpecMapper.toDomain(stonex().build());

        assertEquals("APITESTINTM", spec.trading().senderSubId());
        assertEquals("APITESTINTM", spec.pricing().senderSubId());
        assertEquals("BRKD", spec.deliverToCompIdOrNull());
    }

    @Test
    void venuesWithoutThemGetEmptyValues() {
        aurify.lphedge.v1.LpSessionSpec proto = stonex()
                .clearDeliverToCompId()
                .setTrading(stonex().getTrading().toBuilder().clearSenderSubId())
                .build();

        LpSessionSpec spec = LpSessionSpecMapper.toDomain(proto);

        assertEquals("", spec.trading().senderSubId());
        assertNull(spec.deliverToCompIdOrNull());
    }

    /** With no caller fingerprint, editing either field must still relog on. */
    @Test
    void derivedFingerprintCoversSenderSubIdAndDeliverTo() {
        String base = LpSessionSpecMapper.fingerprintOf(stonex().build());

        String otherSubId = LpSessionSpecMapper.fingerprintOf(stonex()
                .setTrading(stonex().getTrading().toBuilder().setSenderSubId("OTHER")).build());
        String otherDeliverTo = LpSessionSpecMapper.fingerprintOf(stonex().setDeliverToCompId("OTHER").build());

        assertNotEquals(base, otherSubId);
        assertNotEquals(base, otherDeliverTo);
    }

    /** AES-3200: a caller's fingerprint could hide a credential change, so it is never trusted. */
    @Test
    void theSentFingerprintNeverHidesACredentialChange() {
        LpSessionSpec before = sent("secret", "secret");
        LpSessionSpec newTradingPassword = sent("other", "secret");
        LpSessionSpec newPricingPassword = sent("secret", "other");

        assertNotEquals("sent", before.specFingerprint());
        assertNotEquals("sent", before.pricingFingerprint());
        assertNotEquals(before.specFingerprint(), newTradingPassword.specFingerprint());
        assertNotEquals(before.pricingFingerprint(), newPricingPassword.pricingFingerprint());
        // Each role's fingerprint covers its own session only.
        assertEquals(before.pricingFingerprint(), newTradingPassword.pricingFingerprint());
        assertEquals(before.specFingerprint(), newPricingPassword.specFingerprint());
        assertEquals("", LpSessionSpecMapper.toDomain(stonex().clearPricing().build()).pricingFingerprint());
    }

    private static LpSessionSpec sent(String tradingPassword, String pricingPassword) {
        return LpSessionSpecMapper.toDomain(stonex()
                .setSpecFingerprint("sent").setPricingFingerprint("sent")
                .setTrading(stonex().getTrading().toBuilder().setPassword(tradingPassword))
                .setPricing(stonex().getPricing().toBuilder().setPassword(pricingPassword))
                .build());
    }

    @Test
    void theAdminRequestFingerprintIsIgnoredToo() {
        var session = new com.aurify.fixclient.admin.dto.EnsureSessionRequest.TradingSession(
                "fx.example.com", 13976, "SENDER", "TARGET", "user", "secret",
                false, true, 30, null, null, null, null);
        var request = new com.aurify.fixclient.admin.dto.EnsureSessionRequest(
                "acct-1", "fxcubic", "FIX.4.3", session, null, null, null, null, "sent", null, null, null);

        assertNotEquals("sent", request.toSpec().specFingerprint());
    }
}
