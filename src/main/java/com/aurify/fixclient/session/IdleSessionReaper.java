package com.aurify.fixclient.session;

import com.aurify.fixclient.config.SessionLifecycleProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Logs out sessions nobody has used for a while. Trading sessions are kept
 * logged on by default (trading-idle-timeout-minutes: 0), since a fresh logon
 * delays the next order by about two seconds; other roles close after
 * idle-timeout-minutes.
 *
 * Dropping a session is always safe: the order path calls ensureSession, which
 * rebuilds it. Sequence numbers survive in the file store.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IdleSessionReaper {

    private final LpSessionRegistry lpSessionRegistry;
    private final DynamicSessionManager sessionManager;
    private final SessionLifecycleProperties lifecycleProperties;

    @Scheduled(fixedDelayString = "${fix-gateway.session.reaper-interval-ms:60000}")
    public void reapIdleSessions() {
        for (LpSessionEntry entry : lpSessionRegistry.all()) {
            int idleMinutes = idleMinutesFor(entry.role());
            if (idleMinutes <= 0 || !entry.isIdleFor(idleMinutes * 60_000L)) {
                continue; // zero: this role is never reaped - it stays up until it fails
            }
            log.info("LP account {} [{}] idle for over {} minute(s) - closing session",
                    entry.lpAccountId(), entry.role(), idleMinutes);
            sessionManager.closeSession(entry.lpAccountId(), entry.role());
        }
    }

    int idleMinutesFor(SessionRole role) {
        return role == SessionRole.TRADING
                ? lifecycleProperties.getTradingIdleTimeoutMinutes()
                : lifecycleProperties.getIdleTimeoutMinutes();
    }
}
