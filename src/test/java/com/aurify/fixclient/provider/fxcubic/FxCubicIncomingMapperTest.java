package com.aurify.fixclient.provider.fxcubic;

import com.aurify.fixclient.canonical.enums.CanonicalExecType;
import com.aurify.fixclient.canonical.enums.CanonicalOrdStatus;
import com.aurify.fixclient.canonical.event.CanonicalExecutionReport;
import com.aurify.fixclient.grpc.PendingOrderRegistry;
import org.junit.jupiter.api.Test;
import quickfix.SessionID;
import quickfix.field.*;
import quickfix.fix43.ExecutionReport;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/** AES-3200: a partial fill or cancel read as UNKNOWN left the order to time out. */
class FxCubicIncomingMapperTest {

    private static final SessionID SESSION =
            new SessionID("FIX.4.3", "AURIFY_TR", "LP_TR", "acct-1-TRADING");

    private final FxCubicIncomingMapper mapper = new FxCubicIncomingMapper();

    private CanonicalExecutionReport mapped(char execType, char ordStatus, String cumQty) throws Exception {
        ExecutionReport report = new ExecutionReport();
        report.set(new OrderID("ORD-1"));
        report.set(new ExecID("EXEC-1"));
        report.set(new ExecType(execType));
        report.set(new OrdStatus(ordStatus));
        report.set(new ClOrdID("CL-1"));
        report.set(new Symbol("XAUUSD"));
        report.set(new Side(Side.BUY));
        report.set(new OrderQty(10));
        report.set(new LeavesQty(0));
        report.set(new CumQty(Double.parseDouble(cumQty)));
        report.set(new AvgPx(2400));
        return (CanonicalExecutionReport) mapper.map(report, SESSION);
    }

    @Test
    void everyFillExecTypeMapsToFill() throws Exception {
        for (char execType : new char[]{ExecType.TRADE, ExecType.FILL, ExecType.PARTIAL_FILL}) {
            assertEquals(CanonicalExecType.FILL,
                    mapped(execType, OrdStatus.FILLED, "10").getExecType(), "ExecType " + execType);
        }
    }

    @Test
    void cancelAndExpiryExecTypesMapToCancelled() throws Exception {
        for (char execType : new char[]{ExecType.CANCELED, ExecType.EXPIRED}) {
            assertEquals(CanonicalExecType.CANCELLED,
                    mapped(execType, OrdStatus.CANCELED, "0").getExecType(), "ExecType " + execType);
        }
    }

    @Test
    void rejectedAndStoppedExecTypesMapToRejected() throws Exception {
        for (char execType : new char[]{ExecType.REJECTED, ExecType.STOPPED}) {
            assertEquals(CanonicalExecType.REJECTED,
                    mapped(execType, OrdStatus.REJECTED, "0").getExecType(), "ExecType " + execType);
        }
    }

    @Test
    void partiallyFilledIsNotUnknown() throws Exception {
        assertEquals(CanonicalOrdStatus.PARTIALLY_FILLED,
                mapped(ExecType.TRADE, OrdStatus.PARTIALLY_FILLED, "4").getOrdStatus());
    }

    @Test
    void cancelledExpiredAndDoneForDayMapToCancelled() throws Exception {
        for (char status : new char[]{OrdStatus.CANCELED, OrdStatus.EXPIRED, OrdStatus.DONE_FOR_DAY}) {
            assertEquals(CanonicalOrdStatus.CANCELLED,
                    mapped(ExecType.CANCELED, status, "0").getOrdStatus(), "OrdStatus " + status);
        }
    }

    @Test
    void rejectedAndStoppedMapToRejected() throws Exception {
        for (char status : new char[]{OrdStatus.REJECTED, OrdStatus.STOPPED}) {
            assertEquals(CanonicalOrdStatus.REJECTED,
                    mapped(ExecType.REJECTED, status, "0").getOrdStatus(), "OrdStatus " + status);
        }
    }

    @Test
    void aPartialFillThenACancelAnswersTheOrderWithThePartialQuantity() throws Exception {
        PendingOrderRegistry pending = new PendingOrderRegistry();
        var future = pending.register("IDEMP-1", "CL-1").getFuture();

        pending.onExecutionReport(mapped(ExecType.TRADE, OrdStatus.PARTIALLY_FILLED, "4"));
        assertFalse(future.isDone());
        pending.onExecutionReport(mapped(ExecType.CANCELED, OrdStatus.CANCELED, "4"));

        assertEquals(CanonicalOrdStatus.CANCELLED, future.getNow(null).getOrdStatus());
        assertEquals(0, new BigDecimal("4").compareTo(future.getNow(null).getCumQty()));
    }
}
