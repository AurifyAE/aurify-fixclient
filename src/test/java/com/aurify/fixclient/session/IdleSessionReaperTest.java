package com.aurify.fixclient.session;

import com.aurify.fixclient.config.SessionLifecycleProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import quickfix.SessionID;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Trading sessions stay logged on by default: a fresh logon delays the next
 * order by about two seconds. Other sessions still close when idle.
 */
class IdleSessionReaperTest {

    private LpSessionRegistry registry;
    private DynamicSessionManager manager;
    private SessionLifecycleProperties properties;
    private IdleSessionReaper reaper;

    @BeforeEach
    void setUp() {
        registry = mock(LpSessionRegistry.class);
        manager = mock(DynamicSessionManager.class);
        properties = new SessionLifecycleProperties();
        reaper = new IdleSessionReaper(registry, manager, properties);
    }

    private LpSessionEntry idle(String lpAccountId, SessionRole role) {
        LpSessionEntry entry = mock(LpSessionEntry.class);
        when(entry.lpAccountId()).thenReturn(lpAccountId);
        when(entry.role()).thenReturn(role);
        when(entry.sessionId()).thenReturn(new SessionID("FIX.4.4", "US", "THEM"));
        when(entry.isIdleFor(anyLong())).thenReturn(true);
        return entry;
    }

    @Test
    void anIdleTradingSessionStaysLoggedOnByDefault() {
        when(registry.all()).thenReturn(List.of(idle("lp-1", SessionRole.TRADING)));

        reaper.reapIdleSessions();

        verify(manager, never()).closeSession(anyString(), any());
    }

    @Test
    void anIdlePricingSessionStillCloses() {
        when(registry.all()).thenReturn(List.of(
                idle("lp-1", SessionRole.TRADING),
                idle("lp-1", SessionRole.PRICING)));

        reaper.reapIdleSessions();

        verify(manager).closeSession("lp-1", SessionRole.PRICING);
        verify(manager, never()).closeSession("lp-1", SessionRole.TRADING);
    }

    @Test
    void aTradingTimeoutCanBeSetAgain() {
        properties.setTradingIdleTimeoutMinutes(30);
        when(registry.all()).thenReturn(List.of(idle("lp-1", SessionRole.TRADING)));

        reaper.reapIdleSessions();

        verify(manager).closeSession("lp-1", SessionRole.TRADING);
    }

    @Test
    void zeroForOtherRolesStillDisablesTheirReaping() {
        properties.setIdleTimeoutMinutes(0);
        when(registry.all()).thenReturn(List.of(idle("lp-1", SessionRole.PRICING)));

        reaper.reapIdleSessions();

        verify(manager, never()).closeSession(anyString(), any());
    }
}
