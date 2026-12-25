package com.aurify.fixclient.persistence;

import com.aurify.fixclient.canonical.event.CanonicalEvent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import quickfix.SessionID;

import java.util.Deque;
import java.util.concurrent.ConcurrentLinkedDeque;

@Component
@ConditionalOnProperty(name = "fix-gateway.persistence.mode", havingValue = "in-memory", matchIfMissing = true)
public class InMemoryPersistenceAdapter implements PersistenceGateway {

    private static final int RING_BUFFER_SIZE = 5_000;
    private final Deque<String> ring = new ConcurrentLinkedDeque<>();

    @Override
    public void persistRawInbound(SessionID sessionId, String rawFix) {
        offer("IN  " + sessionId + " " + rawFix);
    }

    @Override
    public void persistRawOutbound(SessionID sessionId, String rawFix) {
        offer("OUT " + sessionId + " " + rawFix);
    }

    @Override
    public void persistCanonicalEvent(CanonicalEvent event) {
        offer("EVT " + event.provider() + " " + event);
    }

    private void offer(String entry) {
        ring.addLast(entry);
        while (ring.size() > RING_BUFFER_SIZE) {
            ring.pollFirst();
        }
    }
}
