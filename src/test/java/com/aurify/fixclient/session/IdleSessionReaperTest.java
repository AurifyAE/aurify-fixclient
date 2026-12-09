package com.aurify.fixclient.session;

import com.aurify.fixclient.config.SessionLifecycleProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Trading sessions stay logged on by default: a fresh logon delays the next
 * order by about two seconds. Other sessions still close when idle.
 * (Zero means "never reaped"; see IdleSessionReaper#reapIdleSessions.)
 */
class IdleSessionReaperTest {

    private SessionLifecycleProperties properties;
    private IdleSessionReaper reaper;

    @BeforeEach
    void setUp() {
        properties = new SessionLifecycleProperties();
        // The role rule needs neither the registry nor the manager.
        reaper = new IdleSessionReaper(null, null, properties);
    }

    @Test
    void tradingSessionsAreNeverReapedByDefault() {
        assertEquals(0, reaper.idleMinutesFor(SessionRole.TRADING));
    }

    @Test
    void pricingSessionsStillCloseAfterTheGeneralTimeout() {
        assertEquals(30, reaper.idleMinutesFor(SessionRole.PRICING));
    }

    @Test
    void aTradingTimeoutCanBeSetAgainWithoutTouchingPricing() {
        properties.setTradingIdleTimeoutMinutes(45);
        properties.setIdleTimeoutMinutes(10);
        assertEquals(45, reaper.idleMinutesFor(SessionRole.TRADING));
        assertEquals(10, reaper.idleMinutesFor(SessionRole.PRICING));
    }

    @Test
    void reapingFindsNothingToDoWhenNoSessionExists() {
        LpSessionRegistry registry = new LpSessionRegistry();
        new IdleSessionReaper(registry, null, properties).reapIdleSessions();
        assertEquals(0, registry.all().size());
    }
}
