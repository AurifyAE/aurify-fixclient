package com.aurify.fixclient.grpc;

import aurify.lphedge.v1.CloseSessionRequest;
import aurify.lphedge.v1.EnsureSessionRequest;
import aurify.lphedge.v1.ExecutionReport;
import aurify.lphedge.v1.FixSession;
import aurify.lphedge.v1.GetOrderExecutionsRequest;
import aurify.lphedge.v1.GetOrderExecutionsResponse;
import aurify.lphedge.v1.LpHedgeGatewayGrpc;
import aurify.lphedge.v1.Quote;
import aurify.lphedge.v1.SessionStatusRequest;
import aurify.lphedge.v1.SessionStatusResponse;
import aurify.lphedge.v1.StreamExecutionReportsRequest;
import aurify.lphedge.v1.StreamQuotesRequest;
import aurify.lphedge.v1.SubmitMarketOrderRequest;
import aurify.lphedge.v1.SubmitMarketOrderResponse;
import com.aurify.fixclient.canonical.enums.CanonicalOrdStatus;
import com.aurify.fixclient.canonical.enums.CanonicalSide;
import com.aurify.fixclient.canonical.event.CanonicalExecutionReport;
import com.aurify.fixclient.canonical.event.CanonicalMarketDataRequest;
import com.aurify.fixclient.provider.OutboundPolicy;
import com.aurify.fixclient.canonical.event.CanonicalOrderRequest;
import com.aurify.fixclient.canonical.enums.MarketDataRejectReason;
import com.aurify.fixclient.canonical.event.CanonicalReject;
import com.aurify.fixclient.dispatch.OutboundFixDispatchService;
import com.aurify.fixclient.journal.ExecutionJournal;
import com.aurify.fixclient.marketdata.LpQuoteRegistry;
import com.aurify.fixclient.marketdata.PricingSessionSubscribers;
import com.aurify.fixclient.session.DynamicSessionManager;
import com.aurify.fixclient.session.LpSessionEntry;
import com.aurify.fixclient.session.LpSessionException;
import com.aurify.fixclient.session.LpSessionSpec;
import com.aurify.fixclient.session.SessionRole;
import com.aurify.fixclient.session.SessionState;
import com.google.protobuf.TextFormat;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The gateway's only inbound contract.
 *
 * Every request carries its own LpSessionSpec: the gateway holds no LP
 * configuration, so the caller stays the source of truth and this service can
 * be pointed at any LP without a redeploy.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LpHedgeGatewayService extends LpHedgeGatewayGrpc.LpHedgeGatewayImplBase {

    /** Headroom kept back from the caller's deadline so our answer wins the race. */
    private static final long RESPONSE_MARGIN_MS = 500L;
    /** Less than this left on the caller's deadline and the order is not sent. */
    private static final long MIN_SEND_DEADLINE_MS = 1_000L;

    private final OutboundFixDispatchService dispatchService;
    private final PendingOrderRegistry pendingOrders;
    private final GrpcGatewayProperties properties;
    private final DynamicSessionManager sessionManager;
    private final ExecutionJournal executionJournal;
    private final LpQuoteRegistry quoteRegistry;
    private final PricingSessionSubscribers pricingSubscribers;
    private final OrderLatencyTracker latencyTracker;

    /** Orders not yet answered: a shutdown waits for these. */
    private final AtomicInteger openSubmits = new AtomicInteger();

    int openSubmits() {
        return openSubmits.get();
    }

    @Override
    public void submitMarketOrder(SubmitMarketOrderRequest request,
                                  StreamObserver<SubmitMarketOrderResponse> observer) {
        openSubmits.incrementAndGet();
        CompletionStage<?> answered = CompletableFuture.completedFuture(null);
        try {
            answered = submit(request, observer);
        } finally {
            // Also runs when writing the answer fails, e.g. the caller has gone.
            answered.whenComplete((ignored, error) -> openSubmits.decrementAndGet());
        }
    }

    /** The caller has cancelled, or has too little deadline left to hear an answer. */
    private static boolean callerGaveUp() {
        Deadline deadline = Context.current().getDeadline();
        return Context.current().isCancelled()
                || (deadline != null && deadline.timeRemaining(TimeUnit.MILLISECONDS) < MIN_SEND_DEADLINE_MS);
    }

    /** The returned stage completes once the answer has been written. */
    private CompletionStage<?> submit(SubmitMarketOrderRequest request,
                                      StreamObserver<SubmitMarketOrderResponse> observer) {
        long receivedNanos = System.nanoTime();
        long receivedEpochMs = System.currentTimeMillis();
        log.info("Received SubmitMarketOrder: {}", redacted(request));
        try {
            validate(request);
            BigDecimal orderQty = resolveOrderQty(request);
            LpSessionSpec spec = LpSessionSpecMapper.toDomain(request.getSession());
            assertMatchingAccount(request, spec);

            // Slow path on the first order for this account: logon happens here.
            LpSessionEntry session = sessionManager.ensureSession(spec, SessionRole.TRADING);
            session.touch();
            long sessionReadyNanos = System.nanoTime();
            boolean coldSession = session.loggedOnAtEpochMs() >= receivedEpochMs;

            String clOrdId = clOrdId(request);
            PendingOrderRegistry.Registration registration =
                    pendingOrders.register(request.getIdempotencyKey(), clOrdId);

            // Only the call that sends the order is timed; a duplicate submit
            // waits on the original and would only distort the stages.
            OrderLatencyTracker.Timeline timeline = null;
            if (registration.isOwner()) {
                // Checked by the owner only: a duplicate of an order already at
                // the LP must never be told it was not sent.
                if (callerGaveUp()) {
                    pendingOrders.discard(request.getIdempotencyKey(), clOrdId);
                    observer.onNext(failure("FIX_NOT_SENT", "Caller cancelled or out of time before the send"));
                    observer.onCompleted();
                    return CompletableFuture.completedFuture(null);
                }
                timeline = latencyTracker.start(clOrdId, spec.provider(), receivedNanos, sessionReadyNanos, coldSession);
                try {
                    dispatchService.dispatchOrThrow(
                            toCanonicalOrder(request, spec, clOrdId, orderQty),
                            spec.policy(),
                            session.sessionId(),
                            spec.lpAccountId());
                    timeline.markSent();
                } catch (RuntimeException e) {
                    pendingOrders.discard(request.getIdempotencyKey(), clOrdId);
                    observer.onNext(failure(e instanceof OutboundFixDispatchService.SendAttemptedException
                            ? "FIX_SEND_FAILED" : "FIX_NOT_SENT", e.getMessage()));
                    observer.onCompleted();
                    latencyTracker.finish(timeline, "send_failed");
                    return CompletableFuture.completedFuture(null);
                }
            }

            OrderLatencyTracker.Timeline ownTimeline = timeline;
            long timeoutMs = timeoutMs();
            return registration.getFuture().orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .whenComplete((report, error) -> {
                        if (error != null) {
                            log.warn("SubmitMarketOrder {} did not settle within {}ms: {}",
                                    clOrdId, timeoutMs, error.getMessage());
                            observer.onNext(withReports(toFailureResponse(
                                    error, clOrdId, timeoutMs, registration.getLastAck()), clOrdId));
                            observer.onCompleted();
                            latencyTracker.finish(ownTimeline, latencyOutcome(error));
                        } else {
                            log.info("SubmitMarketOrder {} settled: status={} avgPx={} cumQty={}",
                                    clOrdId, report.getOrdStatus(), report.getAvgPx(), report.getCumQty());
                            observer.onNext(withReports(toResponse(report), clOrdId));
                            observer.onCompleted();
                            latencyTracker.finish(ownTimeline, report.getOrdStatus().name().toLowerCase(Locale.ROOT));
                        }
                    });
        } catch (LpSessionException e) {
            log.warn("Session unavailable for order {}: {}", request.getOrderId(), e.getMessage());
            observer.onNext(failure(e.getCode(), e.getMessage()));
            observer.onCompleted();
        } catch (IllegalArgumentException e) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
        } catch (Exception e) {
            observer.onError(Status.INTERNAL.withDescription("Unable to submit market order")
                    .withCause(e).asRuntimeException());
        }
        return CompletableFuture.completedFuture(null);
    }

    /** Connectivity check: logs on without sending an order. */
    @Override
    public void ensureSession(EnsureSessionRequest request, StreamObserver<SessionStatusResponse> observer) {
        log.info("Received EnsureSession: {}", redacted(request));
        try {
            LpSessionSpec spec = LpSessionSpecMapper.toDomain(request.getSession());
            LpSessionEntry entry = sessionManager.ensureSession(spec, SessionRole.TRADING);
            observer.onNext(sessionStatus(entry, spec.lpAccountId()));
            observer.onCompleted();
        } catch (LpSessionException e) {
            observer.onNext(sessionFailure(request.getSession().getLpAccountId(), e.getCode(), e.getMessage()));
            observer.onCompleted();
        } catch (IllegalArgumentException e) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
        }
    }

    @Override
    public void getSessionStatus(SessionStatusRequest request, StreamObserver<SessionStatusResponse> observer) {
        log.info("Received GetSessionStatus: {}", TextFormat.printer().shortDebugString(request));
        LpSessionEntry entry = sessionManager.statusOf(request.getLpAccountId(), SessionRole.TRADING);
        observer.onNext(entry != null
                ? sessionStatus(entry, request.getLpAccountId())
                : SessionStatusResponse.newBuilder()
                        .setSuccess(true)
                        .setLpAccountId(request.getLpAccountId())
                        .setState(SessionState.ABSENT.name())
                        .build());
        observer.onCompleted();
    }

    /**
     * Feeds the caller's execution ledger.
     *
     * A subscriber that reconnects passes the instant it last recorded, and the
     * journal replays what it holds from there before going live, so a dropped
     * connection costs nothing as long as it is re-established inside the
     * journal's retention window.
     */
    @Override
    public void streamExecutionReports(StreamExecutionReportsRequest request,
                                       StreamObserver<ExecutionReport> observer) {
        log.info("Received StreamExecutionReports: {}", TextFormat.printer().shortDebugString(request));
        Instant since = request.getSinceEpochMs() > 0
                ? Instant.ofEpochMilli(request.getSinceEpochMs())
                : null;

        ServerCallStreamObserver<ExecutionReport> serverObserver =
                (ServerCallStreamObserver<ExecutionReport>) observer;

        Disposable subscription = executionJournal.stream(since)
                .subscribe(
                        journaled -> {
                            // The client can go away between an emission and its
                            // delivery; writing to a cancelled call throws.
                            if (!serverObserver.isCancelled()) {
                                serverObserver.onNext(ExecutionReportMapper.toProto(journaled));
                            }
                        },
                        error -> {
                            log.error("Execution report stream failed", error);
                            serverObserver.onError(Status.INTERNAL
                                    .withDescription("Execution report stream failed")
                                    .withCause(error).asRuntimeException());
                        });

        // Without this the Reactor subscription outlives the call and the journal
        // keeps a subscriber for every client that ever connected.
        serverObserver.setOnCancelHandler(subscription::dispose);
    }

    /**
     * Top-of-book quotes for one LP account's pricing session.
     *
     * Logging on to the pricing session (distinct from the trading session
     * used by SubmitMarketOrder) happens here, on first subscriber; the
     * session's post-logon startup workflow does the actual FIX-level
     * subscribe once it is logged on. Every subscriber for the same LP
     * account shares the one underlying FIX session and quote stream -
     * PricingSessionSubscribers tracks how many are left and closes the
     * session once none remain, since a pricing session exists only to serve
     * subscribers.
     */
    @Override
    public void streamQuotes(StreamQuotesRequest request, StreamObserver<Quote> observer) {
        log.info("Received StreamQuotes: {}", redacted(request));
        LpSessionSpec requested;
        try {
            requested = LpSessionSpecMapper.toDomain(request.getSession());
        } catch (IllegalArgumentException e) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
            return;
        }

        if (requested.pricing() == null) {
            observer.onError(Status.FAILED_PRECONDITION
                    .withDescription("LP account " + requested.lpAccountId() + " has no pricing session configured")
                    .asRuntimeException());
            return;
        }

        Set<String> symbols = new LinkedHashSet<>(
                request.getSymbolsList().isEmpty() ? List.copyOf(requested.allowedSymbols()) : request.getSymbolsList());
        if (symbols.isEmpty()) {
            observer.onError(Status.INVALID_ARGUMENT
                    .withDescription("symbols is required when the session has no allowed_symbols")
                    .asRuntimeException());
            return;
        }

        // The session subscribes to the LP from the spec's symbol list, not from
        // this request's - so a caller that names symbols here but sends no
        // allowed_symbols would log on, hold the stream open and never ask the
        // venue for a single price.
        LpSessionSpec spec = requested.allowedSymbols().isEmpty()
                ? requested.withAllowedSymbols(symbols) : requested;

        LpSessionEntry pricingEntry;
        try {
            pricingEntry = sessionManager.ensureSession(spec, SessionRole.PRICING);
        } catch (LpSessionException e) {
            observer.onError(Status.UNAVAILABLE.withDescription(e.getMessage()).asRuntimeException());
            return;
        }

        // A session that was already logged on was subscribed at its own logon,
        // to whatever symbols it had then. Anything this call adds has to be
        // requested now.
        Set<String> newlySubscribed = pricingEntry.addSymbols(symbols);
        subscribeMarketData(pricingEntry, newlySubscribed);
        log.info("StreamQuotes for LP account {}: symbols={} newly subscribed={}",
                spec.lpAccountId(), symbols, newlySubscribed);

        pricingSubscribers.register(spec.lpAccountId());
        // Guards against unregistering twice - a server-side error and a
        // client cancel arriving close together must still decrement once.
        AtomicBoolean unregistered = new AtomicBoolean();
        Runnable unregisterOnce = () -> {
            if (unregistered.compareAndSet(false, true)) {
                pricingSubscribers.unregister(spec.lpAccountId());
            }
        };

        ServerCallStreamObserver<Quote> serverObserver = (ServerCallStreamObserver<Quote>) observer;
        Disposable subscription = quoteRegistry.streamFor(spec.lpAccountId(), symbols)
                .subscribe(
                        attributed -> {
                            if (!serverObserver.isCancelled()) {
                                serverObserver.onNext(QuoteMapper.toProto(attributed));
                            }
                        },
                        error -> {
                            log.error("Quote stream failed for LP account {}", spec.lpAccountId(), error);
                            unregisterOnce.run();
                            serverObserver.onError(Status.INTERNAL
                                    .withDescription("Quote stream failed")
                                    .withCause(error).asRuntimeException());
                        });

        // The venue refusing the subscription (35=Y) is terminal for this call:
        // no price is coming, so ending it with the LP's own words is the only
        // way the caller can tell "not entitled" from "market is quiet". Sent
        // as FAILED_PRECONDITION so the caller knows not to retry - a
        // permission or symbol problem is not fixed by reconnecting.
        Disposable rejectSubscription = quoteRegistry.rejectsFor(spec.lpAccountId())
                .subscribe(attributed -> {
                    if (serverObserver.isCancelled()) {
                        return;
                    }
                    unregisterOnce.run();
                    serverObserver.onError(Status.FAILED_PRECONDITION
                            .withDescription(describeReject(attributed.reject()))
                            .asRuntimeException());
                });

        serverObserver.setOnCancelHandler(() -> {
            subscription.dispose();
            rejectSubscription.dispose();
            unregisterOnce.run();
        });
    }

    /** One MarketDataRequest per symbol (both LPs' specs ask for that). A failure
     *  gives the symbol back to the entry so the next StreamQuotes retries it. */
    private void subscribeMarketData(LpSessionEntry pricing, Set<String> symbols) {
        for (String symbol : symbols) {
            CanonicalMarketDataRequest mdRequest = CanonicalMarketDataRequest.builder()
                    .provider(pricing.provider())
                    .mdReqId(UUID.randomUUID().toString())
                    .symbols(List.of(symbol))
                    .subscriptionRequestType(CanonicalMarketDataRequest.SubscriptionRequestType.SNAPSHOT_PLUS_UPDATES)
                    .marketDepth(1)
                    .deliverToCompId(pricing.deliverToCompId())
                    .build();
            try {
                dispatchService.dispatchOrThrow(mdRequest,
                        new OutboundPolicy(pricing.allowedSymbols(), 0L, 0D, 0D),
                        pricing.sessionId(), pricing.lpAccountId());
                log.info("Subscribed to market data for LP account {} symbol {}", pricing.lpAccountId(), symbol);
            } catch (RuntimeException e) {
                pricing.removeSymbol(symbol);
                log.warn("Failed to subscribe market data for LP account {} symbol {}",
                        pricing.lpAccountId(), symbol, e);
            }
        }
    }

    /** The venue's own wording where it gave any, so the operator sees what the
     *  LP actually said rather than a code they then have to look up. */
    private String describeReject(CanonicalReject reject) {
        String code = blankToNull(reject.getReasonCode());
        // The venue's Text(58) when it sent one; otherwise the standard meaning
        // of the code, because a bare "reason 3" tells the operator nothing.
        String text = blankToNull(reject.getText());
        if (text == null) {
            text = MarketDataRejectReason.describe(code);
        }

        StringBuilder message = new StringBuilder("LP refused the market data subscription");
        if (text != null) {
            message.append(": ").append(text);
        }
        if (code != null) {
            message.append(" (MDReqRejReason ").append(code).append(")");
        }
        return message.toString();
    }

    @Override
    public void getOrderExecutions(GetOrderExecutionsRequest request,
                                   StreamObserver<GetOrderExecutionsResponse> observer) {
        log.info("Received GetOrderExecutions: {}", TextFormat.printer().shortDebugString(request));
        String clOrdId = blankToNull(request.getClOrdId());
        if (clOrdId == null) {
            observer.onError(Status.INVALID_ARGUMENT
                    .withDescription("cl_ord_id is required").asRuntimeException());
            return;
        }

        GetOrderExecutionsResponse.Builder response = GetOrderExecutionsResponse.newBuilder().setSuccess(true);
        executionJournal.reportsFor(clOrdId)
                .forEach(journaled -> response.addReports(ExecutionReportMapper.toProto(journaled)));
        observer.onNext(response.build());
        observer.onCompleted();
    }

    @Override
    public void closeSession(CloseSessionRequest request, StreamObserver<SessionStatusResponse> observer) {
        log.info("Received CloseSession: {}", TextFormat.printer().shortDebugString(request));
        boolean closed = sessionManager.closeSession(request.getLpAccountId(), SessionRole.TRADING);
        if (request.getAllRoles()) {
            closed |= sessionManager.closeSession(request.getLpAccountId(), SessionRole.PRICING);
        }
        if (!request.getSenderCompId().isBlank() && !request.getTargetCompId().isBlank()) {
            closed |= sessionManager.closeByCompIds(request.getSenderCompId(), request.getTargetCompId());
        }
        observer.onNext(SessionStatusResponse.newBuilder()
                .setSuccess(closed)
                .setLpAccountId(request.getLpAccountId())
                .setState(SessionState.ABSENT.name())
                .build());
        observer.onCompleted();
    }

    CanonicalOrderRequest toCanonicalOrder(SubmitMarketOrderRequest request,
                                           LpSessionSpec spec, String clOrdId, BigDecimal orderQty) {
        return CanonicalOrderRequest.builder()
                .provider(spec.provider())
                .clOrdId(clOrdId)
                // Tag 1 must be the account at the LP; our lp_account_id means
                // nothing to the venue and gets the order rejected.
                .account(spec.accountOrNull())
                .ticketId(request.getOrderId())
                .group(blankToNull(request.getBranchId()) != null ? request.getBranchId() : request.getOrganizationId())
                .symbol(request.getSymbol())
                .side("SELL".equalsIgnoreCase(request.getSide()) ? CanonicalSide.SELL : CanonicalSide.BUY)
                .orderQty(orderQty)
                .ordType(ordTypeOf(request))
                .price(limitPriceOf(request))
                .timeInForce(resolveTimeInForce(request.getTimeInForce()))
                .partyId(spec.partyIdOrNull())
                .deliverToCompId(spec.deliverToCompIdOrNull())
                .build();
    }

    /**
     * The venue quantity to trade, in venue units.
     *
     * {@code quantity_decimal} (a decimal string, e.g. "3.21" troy oz) is
     * preferred whenever the caller sends a non-empty value; the legacy
     * {@code quantity} int64 field is the fallback for callers that predate
     * decimal quantities. {@code max_quantity}, when non-empty, is a
     * per-symbol venue-unit cap the gateway enforces as a backstop to Node's
     * own check - provider-neutral, so it runs here rather than inside an
     * adapter.
     *
     * Package-private and static so it can be unit-tested directly without
     * standing up the rest of the service.
     */
    static BigDecimal resolveOrderQty(SubmitMarketOrderRequest request) {
        BigDecimal quantity;
        String decimalRaw = request.getQuantityDecimal();
        if (decimalRaw != null && !decimalRaw.isBlank()) {
            try {
                quantity = new BigDecimal(decimalRaw.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "INVALID_QUANTITY: quantity_decimal '" + decimalRaw + "' is not a valid decimal number");
            }
        } else {
            quantity = BigDecimal.valueOf(request.getQuantity());
        }

        if (quantity.scale() > 8) {
            throw new IllegalArgumentException(
                    "INVALID_QUANTITY: quantity " + quantity.toPlainString()
                            + " has scale " + quantity.scale() + ", which exceeds the maximum of 8 decimal places");
        }
        if (quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("INVALID_QUANTITY: quantity must be greater than zero");
        }

        String maxRaw = request.getMaxQuantity();
        if (maxRaw != null && !maxRaw.isBlank()) {
            BigDecimal max;
            try {
                max = new BigDecimal(maxRaw.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "INVALID_QUANTITY: max_quantity '" + maxRaw + "' is not a valid decimal number");
            }
            if (quantity.compareTo(max) > 0) {
                throw new IllegalArgumentException(
                        "QUANTITY_ABOVE_MAX: quantity " + quantity.toPlainString()
                                + " exceeds max_quantity " + max.toPlainString());
            }
        }

        return quantity;
    }

    /** Blank means MARKET, matching every caller before LIMIT existed. */
    static CanonicalOrderRequest.OrdType ordTypeOf(SubmitMarketOrderRequest request) {
        String raw = request.getOrderType().trim();
        if (raw.isEmpty() || raw.equalsIgnoreCase("MARKET")) return CanonicalOrderRequest.OrdType.MARKET;
        if (raw.equalsIgnoreCase("LIMIT")) return CanonicalOrderRequest.OrdType.LIMIT;
        throw new IllegalArgumentException("INVALID_ORDER_TYPE order_type must be MARKET or LIMIT");
    }

    /**
     * The limit price, or null for a market order.
     *
     * A price on a market order is refused rather than ignored: the caller
     * believes it has capped the fill, and silently dropping that cap would
     * send the order at whatever the market is.
     */
    static BigDecimal limitPriceOf(SubmitMarketOrderRequest request) {
        String raw = request.getLimitPrice().trim();
        if (ordTypeOf(request) == CanonicalOrderRequest.OrdType.MARKET) {
            if (!raw.isEmpty()) {
                throw new IllegalArgumentException("INVALID_LIMIT_PRICE limit_price is only valid on a LIMIT order");
            }
            return null;
        }
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("INVALID_LIMIT_PRICE limit_price is required for a LIMIT order");
        }
        BigDecimal price;
        try {
            price = new BigDecimal(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("INVALID_LIMIT_PRICE limit_price is not a number");
        }
        if (price.signum() <= 0) {
            throw new IllegalArgumentException("INVALID_LIMIT_PRICE limit_price must be greater than zero");
        }
        return price;
    }

    /** Blank means "provider default" - IOC, matching every caller before this field existed. */
    private CanonicalOrderRequest.TimeInForce resolveTimeInForce(String raw) {
        if (raw == null || raw.isBlank()) {
            return CanonicalOrderRequest.TimeInForce.IOC;
        }
        try {
            return CanonicalOrderRequest.TimeInForce.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return CanonicalOrderRequest.TimeInForce.IOC;
        }
    }

    /* A deterministic ID lets a retry match the original outbound FIX order. */
    private String clOrdId(SubmitMarketOrderRequest request) {
        return blankToNull(request.getCorrelationId()) != null ? request.getCorrelationId() : request.getOrderId();
    }

    /**
     * How long to wait for the ExecutionReport.
     *
     * Deliberately finishes before the caller's deadline: matching it exactly
     * means the caller times out first and sees a bare DEADLINE_EXCEEDED
     * instead of the reason the gateway would have reported.
     */
    long timeoutMs() {
        if (Context.current().getDeadline() == null) return properties.getOrderTimeoutMs();
        long remaining = TimeUnit.NANOSECONDS.toMillis(
                Context.current().getDeadline().timeRemaining(TimeUnit.NANOSECONDS));
        return Math.max(1, Math.min(properties.getOrderTimeoutMs(), remaining - RESPONSE_MARGIN_MS));
    }

    void validate(SubmitMarketOrderRequest request) {
        required(request.getIdempotencyKey(), "idempotency_key");
        required(request.getOrderId(), "order_id");
        required(request.getLpAccountId(), "lp_account_id");
        required(request.getSymbol(), "symbol");
        if (!request.hasSession()) throw new IllegalArgumentException("session is required");
        // Quantity itself (legacy int vs. quantity_decimal, plus max_quantity)
        // is validated by resolveOrderQty, called right after this method.
        String side = request.getSide().toUpperCase(Locale.ROOT);
        if (!side.equals("BUY") && !side.equals("SELL")) throw new IllegalArgumentException("side must be BUY or SELL");
        limitPriceOf(request); // also checks order_type
    }

    /** Guards against an order being routed down another account's session. */
    private void assertMatchingAccount(SubmitMarketOrderRequest request, LpSessionSpec spec) {
        if (!request.getLpAccountId().equals(spec.lpAccountId())) {
            throw new IllegalArgumentException(
                    "lp_account_id does not match session.lp_account_id");
        }
    }

    private void required(String value, String field) { if (blankToNull(value) == null) throw new IllegalArgumentException(field + " is required"); }
    private String blankToNull(String value) { return value == null || value.isBlank() ? null : value; }

    /** The request as received, minus the FIX password(s) carried in its
     *  session - this channel requires mTLS, but logs are read by more people
     *  than the channel is, and a plaintext LP password in a log file is
     *  exactly the leak mTLS was meant to prevent. */
    private static String redacted(SubmitMarketOrderRequest request) {
        return TextFormat.printer().shortDebugString(
                request.hasSession()
                        ? request.toBuilder().setSession(redactSession(request.getSession())).build()
                        : request);
    }

    private static String redacted(EnsureSessionRequest request) {
        return TextFormat.printer().shortDebugString(
                request.hasSession()
                        ? request.toBuilder().setSession(redactSession(request.getSession())).build()
                        : request);
    }

    private static String redacted(StreamQuotesRequest request) {
        return TextFormat.printer().shortDebugString(
                request.hasSession()
                        ? request.toBuilder().setSession(redactSession(request.getSession())).build()
                        : request);
    }

    private static aurify.lphedge.v1.LpSessionSpec redactSession(aurify.lphedge.v1.LpSessionSpec session) {
        aurify.lphedge.v1.LpSessionSpec.Builder builder = session.toBuilder();
        if (builder.hasTrading()) {
            builder.setTrading(redactFixSession(builder.getTrading()));
        }
        if (builder.hasPricing()) {
            builder.setPricing(redactFixSession(builder.getPricing()));
        }
        return builder.build();
    }

    private static FixSession redactFixSession(FixSession fixSession) {
        return fixSession.getPassword().isEmpty()
                ? fixSession
                : fixSession.toBuilder().setPassword("***").build();
    }

    private SessionStatusResponse sessionStatus(LpSessionEntry entry, String lpAccountId) {
        return SessionStatusResponse.newBuilder()
                .setSuccess(entry.state() == SessionState.LOGGED_ON)
                .setLpAccountId(lpAccountId)
                .setState(entry.state().name())
                .setSessionId(entry.sessionId().toString())
                .setLoggedOnAtEpochMs(entry.loggedOnAtEpochMs())
                .setLastUsedAtEpochMs(entry.lastUsedAtEpochMs())
                .build();
    }

    private SessionStatusResponse sessionFailure(String lpAccountId, String code, String message) {
        return SessionStatusResponse.newBuilder()
                .setSuccess(false)
                .setLpAccountId(nullToEmpty(lpAccountId))
                .setState(SessionState.FAILED.name())
                .setErrorCode(code)
                .setErrorMessage(nullToEmpty(message))
                .build();
    }

    private SubmitMarketOrderResponse toResponse(CanonicalExecutionReport report) {
        boolean success = report.getOrdStatus() != CanonicalOrdStatus.REJECTED;
        return SubmitMarketOrderResponse.newBuilder().setSuccess(success).setClOrdId(report.getClOrdId())
                .setOrderId(nullToEmpty(report.getOrderId())).setStatus(report.getOrdStatus().name())
                .setAvgPx(decimal(report.getAvgPx())).setCumQty(decimal(report.getCumQty()))
                .setLeavesQty(decimal(report.getLeavesQty())).setTerminal(isTerminal(report.getOrdStatus()))
                .setErrorCode(success ? "" : "FIX_ORDER_REJECTED")
                .setErrorMessage(success ? "" : nullToEmpty(report.getRejectText())).build();
    }

    /** The outcome tag for an order that did not settle normally. */
    static String latencyOutcome(Throwable error) {
        Throwable cause = error instanceof CompletionException && error.getCause() != null
                ? error.getCause() : error;
        if (cause instanceof PendingOrderRegistry.OrderRejectedException) return "lp_reject";
        if (cause instanceof TimeoutException) return "timeout";
        return "error";
    }

    /** An LP reject is a definite answer, not a timeout - report it as such. */
    private SubmitMarketOrderResponse toFailureResponse(Throwable error, String clOrdId,
                                                        long timeoutMs, CanonicalExecutionReport lastAck) {
        Throwable cause = error instanceof CompletionException && error.getCause() != null
                ? error.getCause() : error;

        if (cause instanceof PendingOrderRegistry.OrderRejectedException rejected) {
            return SubmitMarketOrderResponse.newBuilder()
                    .setSuccess(false)
                    .setClOrdId(nullToEmpty(clOrdId))
                    .setStatus(CanonicalOrdStatus.REJECTED.name())
                    .setTerminal(true)
                    .setErrorCode("FIX_ORDER_REJECTED")
                    .setErrorMessage(nullToEmpty(rejected.getMessage()))
                    .build();
        }

        // The LP acknowledged but never settled the order. Report the ack and
        // its status, flagged non-terminal: the caller must not book this as a
        // completed hedge, and must not assume it failed either.
        if (lastAck != null) {
            return SubmitMarketOrderResponse.newBuilder()
                    .setSuccess(false)
                    .setClOrdId(nullToEmpty(lastAck.getClOrdId()))
                    .setOrderId(nullToEmpty(lastAck.getOrderId()))
                    .setStatus(lastAck.getOrdStatus().name())
                    .setTerminal(false)
                    .setErrorCode("FIX_ORDER_NOT_TERMINAL")
                    .setErrorMessage("Order was acknowledged as " + lastAck.getOrdStatus()
                            + " but no final execution report arrived within " + timeoutMs
                            + " ms - its outcome at the LP is unknown")
                    .build();
        }

        return SubmitMarketOrderResponse.newBuilder()
                .setSuccess(false)
                .setClOrdId(nullToEmpty(clOrdId))
                .setTerminal(false)
                .setErrorCode("FIX_EXECUTION_REPORT_TIMEOUT")
                .setErrorMessage("No FIX execution report received within " + timeoutMs + " ms")
                .build();
    }

    /**
     * Attaches the order's full execution history to the summary fields.
     *
     * The caller keeps a ledger of every report, not just the outcome, and the
     * journal already holds them - including the intermediate acknowledgements
     * and any partial fills that led to this answer. Safe to read here because
     * the pipeline journals a report before publishing the event that settles
     * the call, so the report being answered is always present.
     */
    private SubmitMarketOrderResponse withReports(SubmitMarketOrderResponse response, String clOrdId) {
        SubmitMarketOrderResponse.Builder builder = response.toBuilder();
        executionJournal.reportsFor(clOrdId)
                .forEach(journaled -> builder.addReports(ExecutionReportMapper.toProto(journaled)));
        return builder.build();
    }

    private SubmitMarketOrderResponse failure(String code, String message) { return SubmitMarketOrderResponse.newBuilder().setSuccess(false).setErrorCode(code).setErrorMessage(nullToEmpty(message)).build(); }
    private double decimal(BigDecimal value) { return value == null ? 0D : value.doubleValue(); }
    private String nullToEmpty(String value) { return value == null ? "" : value; }
    private boolean isTerminal(CanonicalOrdStatus status) { return status == CanonicalOrdStatus.FILLED || status == CanonicalOrdStatus.REJECTED || status == CanonicalOrdStatus.CANCELLED; }
}
