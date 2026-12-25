package com.aurify.fixclient.grpc;

import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

/** Runs gRPC alongside Spring's HTTP server, on a separate port. */
@Slf4j
@Component
@RequiredArgsConstructor
public class GrpcServerLifecycle implements SmartLifecycle {
    /** Above the order timeout, below Spring's 30 s limit for one shutdown phase. */
    private static final long DRAIN_MS = 25_000L;

    private final LpHedgeGatewayService service;
    private final GrpcGatewayProperties properties;
    private volatile Server server;

    @Override
    public synchronized void start() {
        if (server != null) return;
        try {
            NettyServerBuilder builder = NettyServerBuilder.forPort(properties.getPort())
                    .addService(applyAuth(service))
                    // The backend pings an idle connection so it is never set up
                    // during an order. grpc-java's default (one ping per 5 minutes,
                    // none without a call open) would answer those pings by closing it.
                    .permitKeepAliveTime(10, TimeUnit.SECONDS)
                    .permitKeepAliveWithoutCalls(true);
            applyTls(builder);
            server = builder.build().start();
        } catch (IOException e) {
            throw new IllegalStateException("Unable to start gRPC server on port " + properties.getPort(), e);
        }
    }

    /**
     * Binds the shared-secret check in front of the service.
     *
     * <p>The caller has always sent {@code authorization: Bearer <token>}; until
     * a token is configured here the gateway ignores it, so a deployment with
     * neither this nor mTLS accepts orders - and LP credentials - from anyone
     * who can reach the port. That is why an unauthenticated start warns, and
     * why {@code auth.required} exists to make it fatal.
     */
    private ServerServiceDefinition applyAuth(LpHedgeGatewayService grpcService) {
        String token = properties.getAuth().getToken();
        if (token == null || token.isBlank()) {
            if (properties.getAuth().isRequired()) {
                throw new IllegalStateException(
                        "fix-gateway.grpc.auth.token must be set when fix-gateway.grpc.auth.required is true");
            }
            log.warn("gRPC auth token is not configured - the LP hedge port accepts any caller{}. "
                            + "Set fix-gateway.grpc.auth.token (LP_HEDGE_GRPC_AUTH_TOKEN) outside loopback development.",
                    properties.getTls().isEnabled() && properties.getTls().isRequireClientAuth()
                            ? " holding a trusted client certificate" : " that can reach the port");
            return grpcService.bindService();
        }
        log.info("gRPC auth token check is enabled on port {}", properties.getPort());
        return ServerInterceptors.intercept(grpcService, new AuthTokenServerInterceptor(token));
    }

    /**
     * Requests on this port carry LP FIX credentials, so client certificates are
     * how the gateway knows the caller is the backend and not something else.
     */
    private void applyTls(NettyServerBuilder builder) {
        GrpcGatewayProperties.Tls tls = properties.getTls();
        if (!tls.isEnabled()) {
            log.warn("gRPC TLS is disabled - the LP hedge port is plaintext. "
                    + "Acceptable for local development only: bind it to loopback and never expose it.");
            return;
        }

        require(tls.getCertChainPath(), "fix-gateway.grpc.tls.cert-chain-path");
        require(tls.getPrivateKeyPath(), "fix-gateway.grpc.tls.private-key-path");

        SslContextBuilder ssl = SslContextBuilder.forServer(
                new File(tls.getCertChainPath()), new File(tls.getPrivateKeyPath()));

        if (tls.isRequireClientAuth()) {
            require(tls.getTrustCertCollectionPath(),
                    "fix-gateway.grpc.tls.trust-cert-collection-path (required when client auth is on)");
            ssl.trustManager(new File(tls.getTrustCertCollectionPath()))
               .clientAuth(ClientAuth.REQUIRE);
        }

        try {
            builder.sslContext(GrpcSslContexts.configure(ssl).build());
            log.info("gRPC server on port {} secured with TLS (client auth: {})",
                    properties.getPort(), tls.isRequireClientAuth() ? "required" : "off");
        } catch (Exception e) {
            throw new IllegalStateException("Unable to configure gRPC TLS", e);
        }
    }

    private void require(String value, String settingName) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(settingName + " must be set when gRPC TLS is enabled");
        }
    }

    /** The bound port: differs from the configured one only when that is 0. */
    int port() { return server.getPort(); }

    /**
     * Refuses new calls, lets open orders answer, then cuts what is left (the
     * report and quote streams never end by themselves). The FIX sessions are
     * closed later, at bean destruction, so the LP's reports still arrive.
     */
    @Override
    public synchronized void stop() {
        if (server == null) return;
        server.shutdown();
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DRAIN_MS);
            while (service.openSubmits() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            if (service.openSubmits() > 0) {
                log.warn("Stopping with {} order(s) still unanswered", service.openSubmits());
            }
            server.shutdownNow();
            server.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            server.shutdownNow();
            Thread.currentThread().interrupt();
        }
        server = null;
    }

    @Override public boolean isRunning() { return server != null && !server.isShutdown(); }
    @Override public boolean isAutoStartup() { return true; }
    @Override public int getPhase() { return Integer.MAX_VALUE; }
    @Override public void stop(Runnable callback) { stop(); callback.run(); }

    @PreDestroy
    void close() { stop(); }
}
