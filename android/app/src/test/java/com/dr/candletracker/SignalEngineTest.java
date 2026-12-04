package com.dr.candletracker;

import org.junit.Test;
import static org.junit.Assert.*;
import org.json.JSONArray;

public class SignalEngineTest {
    private static final long T = 1800000000000L;

    private JSONArray history(double[][] bars) throws Exception {
        StringBuilder s = new StringBuilder("[");
        // Unit fixtures with shorter patterns receive neutral historical padding,
        // so every signal test still exercises the production 15-candle window.
        int padding = Math.max(0, 15 - bars.length);
        double base = bars.length == 0 ? 1.0 : bars[0][0];
        for (int i = 0; i < padding; i++) {
            if (i > 0) s.append(",");
            long time = T - (padding - i) * 10000L;
            s.append("{\"time\":").append(time)
             .append(",\"open\":").append(base)
             .append(",\"close\":").append(base)
             .append(",\"high\":").append(base + 0.000001)
             .append(",\"low\":").append(base - 0.000001).append("}");
        }
        for (int i = 0; i < bars.length; i++) {
            if (padding + i > 0) s.append(",");
            double[] b = bars[i]; // open, close, high, low
            s.append("{\"time\":").append(T + i * 10000L)
             .append(",\"open\":").append(b[0])
             .append(",\"close\":").append(b[1])
             .append(",\"high\":").append(b[2])
             .append(",\"low\":").append(b[3]).append("}");
        }
        return new JSONArray(s.append("]").toString());
    }

    private double[][] bullishPullbackSetup() {
        // Fifteen completed 10-second candles: rising structure, a visible
        // three-candle pullback, then a fresh bullish continuation.
        return new double[][] {
            {1.1000,1.1002,1.1003,1.0999},
            {1.1002,1.1004,1.1005,1.1001},
            {1.1004,1.10035,1.1006,1.1003},
            {1.10035,1.10055,1.10065,1.1003},
            {1.10055,1.10075,1.10085,1.1005},
            {1.10075,1.10070,1.1009,1.10065},
            {1.10070,1.1009,1.1010,1.10065},
            {1.1009,1.10075,1.1010,1.1007},
            {1.10075,1.1006,1.1008,1.10055},
            {1.1006,1.10065,1.10075,1.10055},
            {1.10065,1.10085,1.10095,1.1006},
            {1.10085,1.1008,1.1010,1.1007},
            {1.1008,1.1010,1.1011,1.10075},
            {1.1010,1.1012,1.1013,1.10095},
            {1.1012,1.1015,1.10155,1.10115}
        };
    }


    // Seed five real quote events in the preceding expiry window so a signal
    // can only fire when the live micro-tape agrees with the completed OHLC setup.
    private void seedLiveTape(SignalEngine e, boolean up, double entryPrice) {
        seedLiveTapeFor(e, "EURUSD_otc", up, entryPrice);
    }

    private void seedLiveTapeFor(SignalEngine e, String asset, boolean up, double entryPrice) {
        for (int i = 0; i < 5; i++) {
            double offset = (4 - i) * 0.00002;
            double price = up ? entryPrice - offset : entryPrice + offset;
            e.acceptTick(asset, price, T + 470000L + i * 2000L, 10);
        }
    }

    @Test public void waitsForEightCompletedRealCandles() {
        SignalEngine e = new SignalEngine();
        e.acceptTick("EURUSD_otc", 1.1000, T, 60);
        e.acceptTick("EURUSD_otc", 1.1002, T + 60000, 60);
        assertEquals("WAIT", e.getSignal());
    }

    @Test public void refusesToSignalUntilFifteenCompletedCandlesAreAvailable() throws Exception {
        SignalEngine e = new SignalEngine();
        double[][] bars = new double[14][4];
        for (int i = 0; i < bars.length; i++) {
            double p = 1.1000 + i * 0.0001;
            bars[i] = new double[]{p, p + 0.0001, p + 0.0002, p - 0.00005};
        }
        // Deliberately pass only 14 real candles (without the helper padding).
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < bars.length; i++) {
            if (i > 0) json.append(",");
            double[] b = bars[i];
            json.append("{\"time\":").append(T + i * 10000L)
                .append(",\"open\":").append(b[0]).append(",\"close\":").append(b[1])
                .append(",\"high\":").append(b[2]).append(",\"low\":").append(b[3]).append("}");
        }
        e.acceptHistory("EURUSD_otc", 10, new JSONArray(json.append("]").toString()));
        e.acceptTick("EURUSD_otc", 1.1020, T + 140000L, 10);
        assertEquals("WAIT", e.getSignal());
        assertTrue(e.getReason().contains("ROLLING CANDLE MEMORY"));
    }

    @Test public void internalCandlesAreAlwaysTenSecondsRegardlessOfChartPeriodArgument() {
        SignalEngine e = new SignalEngine();
        e.acceptTick("EURUSD_otc",1.1000,T,60);
        e.acceptTick("EURUSD_otc",1.1001,T+9999,60);
        assertEquals(1,e.getCandleCount());
        e.acceptTick("EURUSD_otc",1.1002,T+10000,60);
        assertEquals(2,e.getCandleCount());
    }

    @Test public void buildsOhlcOnlyFromAcceptedTicks() {
        SignalEngine e = new SignalEngine();
        e.acceptTick("EURUSD_otc",1.1000,T);
        e.acceptTick("EURUSD_otc",1.1005,T+1000);
        e.acceptTick("EURUSD_otc",1.0995,T+2000);
        assertEquals(1.1000,e.getOpen(),0.0000001);
        assertEquals(1.1005,e.getHigh(),0.0000001);
        assertEquals(1.0995,e.getLow(),0.0000001);
        assertEquals(1.0995,e.getClose(),0.0000001);
    }

    @Test public void ignoresOlderTicks() {
        SignalEngine e = new SignalEngine();
        e.acceptTick("EURUSD_otc",1.1000,T);
        e.acceptTick("EURUSD_otc",1.1010,T+1000);
        e.acceptTick("EURUSD_otc",1.0900,T-1000);
        assertEquals(1.1010,e.getLastPrice(),0.0000001);
        assertEquals(1.1010,e.getClose(),0.0000001);
    }

    @Test public void ignoresDuplicateTimestampTicks() {
        SignalEngine e = new SignalEngine();
        e.acceptTick("EURUSD_otc",1.1000,T,10);
        e.acceptTick("EURUSD_otc",1.1050,T,10); // duplicate QX event timestamp
        assertEquals(1.1000,e.getLastPrice(),0.0000001);
        assertEquals(1.1000,e.getClose(),0.0000001);
    }


    @Test public void derivesDirectionFromPriceNotUndocumentedBrokerEnum() {
        SignalEngine e = new SignalEngine();
        e.acceptTick("EURUSD_otc", 1.1000, T, 10, 1);
        e.acceptTick("EURUSD_otc", 1.0990, T + 1000, 10, 1);
        assertEquals(0, e.getDirectionalUpTicks());
        assertEquals(1, e.getDirectionalDownTicks());
    }

    @Test public void rejectsInvalidInputs() {
        SignalEngine e = new SignalEngine();
        e.acceptTick("EURUSD_otc",-1,T);
        e.acceptTick("EURUSD_otc",1.1,0);
        e.acceptTick("bad asset",1.1,T);
        assertEquals(0,e.getCandleCount());
    }

    @Test public void threeCompletedBrokerCandlesCannotBypassFifteenCandleRequirement() throws Exception {
        SignalEngine e = new SignalEngine();
        // Only three genuine completed 10-second candles are supplied.
        String json = "["
            + "{\"time\":" + T + ",\"open\":1.1000,\"close\":1.1002,\"high\":1.1003,\"low\":1.0999},"
            + "{\"time\":" + (T + 10000L) + ",\"open\":1.1002,\"close\":1.1004,\"high\":1.1005,\"low\":1.1001},"
            + "{\"time\":" + (T + 20000L) + ",\"open\":1.1004,\"close\":1.1007,\"high\":1.1008,\"low\":1.1003}]";
        e.acceptHistory("EURUSD_otc",10,new JSONArray(json));
        e.acceptTick("EURUSD_otc",1.1007,T+180000,10);
        e.acceptTick("EURUSD_otc",1.1008,T+181000,10);
        e.acceptTick("EURUSD_otc",1.1009,T+182000,10);
        assertEquals("WAIT",e.getSignal());
        assertTrue(e.getReason().contains("ROLLING CANDLE MEMORY"));
    }

    @Test public void continuationNeedsPullbackAndFreshConfirmation() throws Exception {
        SignalEngine e = new SignalEngine();
        e.acceptHistory("EURUSD_otc",10,history(bullishPullbackSetup()));
        seedLiveTape(e, true, 1.1012);
        e.acceptTick("EURUSD_otc",1.1012,T+480000,60);
        e.acceptTick("EURUSD_otc",1.1018,T+481000,10);
        e.acceptTick("EURUSD_otc",1.1019,T+482000,10);
        assertEquals("Expected CALL; reason=" + e.getReason(), "CALL",e.getSignal());
        assertTrue(e.getReason().contains("PULLBACK / CONTINUATION") || e.getReason().contains("STRUCTURE BREAK / REVERSAL"));
    }

    // A mildly choppy tape can still confirm a strong completed-candle setup
    // when quote direction is net-positive and the final displacement is measurable.
    private void seedChoppyAlignedTape(SignalEngine e, double entryPrice) {
        double[] deltas = {
            0.0001,-0.000149, 0.0001,-0.000149,
            0.0001,-0.000149, 0.0001,-0.000149,
            0.000101,0.000101
        };
        double price = entryPrice - 0.000006;
        e.acceptTick("EURUSD_otc", price, T + 470000L, 10);
        for (int i = 0; i < deltas.length; i++) {
            price += deltas[i];
            e.acceptTick("EURUSD_otc", price, T + 470900L + i * 900L, 10);
        }
    }

    @Test public void mildlyChoppyAlignedQuoteTapeCanConfirmSetup() throws Exception {
        SignalEngine e = new SignalEngine();
        e.acceptHistory("EURUSD_otc",10,history(bullishPullbackSetup()));
        seedChoppyAlignedTape(e,1.1012);
        e.acceptTick("EURUSD_otc",1.1012,T+480000,60);
        e.acceptTick("EURUSD_otc",1.1018,T+481000,10);
        assertEquals("Expected a confirmed CALL on mildly choppy but net-positive tape; reason=" +
            e.getReason(),"CALL",e.getSignal());
    }

    @Test public void expirySelectorAcceptsOnlyTheFourSupportedDurations() {
        SignalEngine e = new SignalEngine();
        assertEquals(10, e.getExpirySeconds());
        assertTrue(e.setExpirySeconds(15)); assertEquals(15, e.getExpirySeconds());
        assertTrue(e.setExpirySeconds(30)); assertEquals(30, e.getExpirySeconds());
        assertTrue(e.setExpirySeconds(60)); assertEquals(60, e.getExpirySeconds());
        assertFalse(e.setExpirySeconds(45)); assertEquals(60, e.getExpirySeconds());
    }

    @Test public void selectedExpiryIsAppliedToNewSignalAndFrozenForOpenContract() throws Exception {
        SignalEngine e = new SignalEngine();
        e.setExpirySeconds(60);
        e.acceptHistory("EURUSD_otc",10,history(bullishPullbackSetup()));
        seedLiveTape(e, true, 1.1012);
        e.acceptTick("EURUSD_otc",1.1012,T+480000,10);
        e.acceptTick("EURUSD_otc",1.1018,T+481000,10);
        e.acceptTick("EURUSD_otc",1.1019,T+482000,10);
        assertEquals("CALL",e.getSignal());
        assertEquals(60,e.getPendingExpirySeconds());
        assertEquals(T+540000L,e.getPendingExpiryAt());
        assertTrue(e.setExpirySeconds(15));
        assertEquals(15,e.getExpirySeconds());
        assertEquals(60,e.getPendingExpirySeconds());
        e.acceptTick("EURUSD_otc",1.1020,T+490000,10);
        assertEquals(0,e.getWins());
        e.acceptTick("EURUSD_otc",1.1021,T+540000,10);
        assertEquals(1,e.getWins());
        assertEquals(0,e.getPendingExpirySeconds());
    }

    @Test public void entryPriceAndExpiryOutcomeAreRecordedAndRestored() throws Exception {
        SignalEngine e = new SignalEngine();
        e.setExpirySeconds(15);
        e.acceptHistory("EURUSD_otc",10,history(bullishPullbackSetup()));
        seedLiveTape(e, true, 1.1012);
        e.acceptTick("EURUSD_otc",1.1012,T+480000,10);
        e.acceptTick("EURUSD_otc",1.1018,T+481000,10);
        e.acceptTick("EURUSD_otc",1.1019,T+482000,10);
        assertEquals("CALL",e.getSignal());
        assertEquals(1.1012,e.getPendingEntryPrice(),0.00000001);
        assertEquals(T+480000,e.getPendingEntryAt());
        assertEquals(0,e.getTradeHistoryCount());
        e.acceptTick("EURUSD_otc",1.1021,T+497000,10);
        assertEquals(1,e.getWins());
        assertEquals(1,e.getTradeHistoryCount());
        org.json.JSONObject record=e.getTradeHistory().getJSONObject(0);
        assertEquals(1.1012,record.getDouble("entryPrice"),0.00000001);
        assertEquals(1.1021,record.getDouble("expiryPrice"),0.00000001);
        assertEquals(15,record.getInt("expirySeconds"));
        assertEquals("WIN",record.getString("result"));
        SignalEngine restored=new SignalEngine();
        restored.restoreTradeHistory(e.getTradeHistory());
        restored.restoreTradeTotals(5, 3, 2);
        assertEquals("Lifetime totals must survive even when the visible list is capped",
            5, restored.getWins());
        assertEquals(3, restored.getLosses());
        assertEquals(2, restored.getTies());
        assertEquals(1,restored.getTradeHistoryCount());
    }

    @Test public void sessionTickerResetsButCompletedTradeHistoryRemains() throws Exception {
        SignalEngine e = new SignalEngine();
        e.restoreTradeHistory(new JSONArray("[{\\"asset\\":\\"EURUSD_otc\\",\\"direction\\":\\"CALL\\",\\"entryPrice\\":1.1,\\"expiryPrice\\":1.2,\\"entryAt\\":1000,\\"scheduledExpiryAt\\":11000,\\"settledAt\\":11000,\\"expirySeconds\\":10,\\"result\\":\\"WIN\\"}]"));
        assertEquals(1,e.getWins());
        assertEquals(1,e.getTradeHistoryCount());
        e.resetSessionTradeTotals();
        assertEquals(0,e.getWins());
        assertEquals(0,e.getLosses());
        assertEquals(0,e.getTies());
        assertEquals("Resetting the ticker must not erase the audit history",1,e.getTradeHistoryCount());
    }

    @Test public void signalScoreIsExplicitlyAnEvidenceScoreNotAWinProbability() throws Exception {
        SignalEngine e = new SignalEngine();
        e.acceptHistory("EURUSD_otc",10,history(bullishPullbackSetup()));
        seedLiveTape(e, true, 1.1012);
        e.acceptTick("EURUSD_otc",1.1012,T+480000,60);
        e.acceptTick("EURUSD_otc",1.1018,T+481000,60);
        e.acceptTick("EURUSD_otc",1.1019,T+482000,60);
        assertEquals("Expected CALL; reason=" + e.getReason(), "CALL",e.getSignal());
        assertEquals(0.0,e.getSignalProbability(),0.0);
        assertTrue(e.getReason().contains("rule conditions confirmed"));
        assertTrue(e.getReason().contains("no weighted score/probability"));
    }

    @Test public void straightExtendedGreenRunDoesNotChaseWithCall() throws Exception {
        SignalEngine e = new SignalEngine();
        double[][] bars = new double[10][4];
        for (int i=0;i<bars.length;i++) {
            double o=1.1000+i*0.0003;
            bars[i]=new double[]{o,o+0.0003,o+0.0004,o-0.00005};
        }
        e.acceptHistory("EURUSD_otc",10,history(bars));
        e.acceptTick("EURUSD_otc",1.1030,T+600000,60);
        e.acceptTick("EURUSD_otc",1.1031,T+601000,60);
        e.acceptTick("EURUSD_otc",1.1032,T+602000,60);
        assertEquals("WAIT",e.getSignal());
        assertTrue(e.getReason().contains("extended") ||
            e.getReason().contains("no confirmed pullback"));
    }

    @Test public void structureBreakCanSignalPutAgainstEarlierRise() throws Exception {
        SignalEngine e = new SignalEngine();
        double[][] bars = new double[][] {
            {1.1000,1.1001,1.1004,1.0998},
            {1.1001,1.1002,1.1005,1.0999},
            {1.1002,1.1003,1.1006,1.1000},
            {1.1003,1.1004,1.1007,1.1001},
            {1.1004,1.1005,1.1008,1.1002},
            {1.1005,1.1000,1.1007,1.0999},
            {1.1000,1.0995,1.1002,1.0994},
            {1.0995,1.0985,1.0998,1.0984}
        };
        e.acceptHistory("EURUSD_otc",10,history(bars));
        seedLiveTape(e, false, 1.0988);
        e.acceptTick("EURUSD_otc",1.0988,T+480000,60);
        e.acceptTick("EURUSD_otc",1.0985,T+481000,10);
        e.acceptTick("EURUSD_otc",1.0983,T+482000,10);
        assertEquals("Expected PUT; actual=" + e.getSignal() + "; reason=" + e.getReason(), "PUT", e.getSignal());
    }

    @Test public void reboundIntoPriorHighWithUpperWickCanSignalPutReversal() throws Exception {
        SignalEngine e = new SignalEngine();
        double[][] bars = new double[][] {
            {1.1000,1.1003,1.1004,1.0999},
            {1.1003,1.1006,1.1007,1.1002},
            {1.1006,1.1009,1.1010,1.1005},
            {1.1009,1.1012,1.1013,1.1008},
            {1.1012,1.1015,1.1016,1.1011},
            {1.1015,1.1018,1.1019,1.1014},
            {1.1018,1.1021,1.1022,1.1017},
            {1.1021,1.1019,1.1028,1.1018}
        };
        e.acceptHistory("EURUSD_otc",10,history(bars));
        seedLiveTape(e, false, 1.1019);
        e.acceptTick("EURUSD_otc",1.1019,T+480000,60);
        e.acceptTick("EURUSD_otc",1.1028,T+480500,60);
        e.acceptTick("EURUSD_otc",1.1013,T+481000,60);
        e.acceptTick("EURUSD_otc",1.1012,T+481500,60);
        assertEquals("Expected PUT reversal; actual=" + e.getSignal() +
            "; reason=" + e.getReason(), "PUT", e.getSignal());
        assertTrue(e.getReason().contains("LEVEL REJECTION / REVERSAL"));
    }

    @Test public void selloffIntoPriorLowWithLowerWickCanSignalCallReversal() throws Exception {
        SignalEngine e = new SignalEngine();
        double[][] bars = new double[][] {
            {1.1021,1.1018,1.1022,1.1017},
            {1.1018,1.1015,1.1019,1.1014},
            {1.1015,1.1012,1.1016,1.1011},
            {1.1012,1.1009,1.1013,1.1008},
            {1.1009,1.1006,1.1010,1.1005},
            {1.1006,1.1003,1.1007,1.1002},
            {1.1003,1.1000,1.1004,1.0999},
            {1.1000,1.1002,1.1003,1.0992}
        };
        e.acceptHistory("EURUSD_otc",10,history(bars));
        seedLiveTape(e, true, 1.1002);
        e.acceptTick("EURUSD_otc",1.1002,T+480000,60);
        e.acceptTick("EURUSD_otc",1.0992,T+480500,60);
        e.acceptTick("EURUSD_otc",1.1008,T+481000,10);
        e.acceptTick("EURUSD_otc",1.1010,T+482000,10);
        assertEquals("CALL",e.getSignal());
        assertTrue(e.getReason().contains("LEVEL REJECTION / REVERSAL"));
    }

    @Test public void histogramSwitchesToLiveQuoteBarsWhenQxTicksArrive() throws Exception {
        SignalEngine e = new SignalEngine();
        e.acceptHistory("EURUSD_otc",10,history(bullishPullbackSetup()));
        assertEquals(8,e.getHistogramBars().length());
        e.acceptTick("EURUSD_otc",1.1012,T+420000,60);
        assertEquals(15,e.getAssetCandleCount());
        assertEquals("Once live quotes arrive, histogram must use the live quote candle, not frozen broker bars",
            1,e.getHistogramBars().length());
    }


    @Test public void createsHonestTickBarsWhenBrokerHistoryIsUnavailable() {
        SignalEngine e = new SignalEngine();
        for (int i = 0; i < 50; i++) {
            double price = 1.1000 + i * 0.0001;
            e.acceptTick("EURUSD_otc", price, T + i * 1000L, 60);
        }
        assertTrue(e.getAssetCandleCount() >= 3);
        assertTrue(e.getHistogramBars().length() >= 3);
        assertEquals(5, e.getCandleCount()); // 10-second internal candles, last one forming
    }


    @Test public void measuresPriceVelocityAndAccelerationBetweenEveryAcceptedTick() {
        SignalEngine e = new SignalEngine();
        e.acceptTick("EURUSD_otc", 1.10000, T, 10);
        double price = 1.10000;
        for (int i = 1; i <= 20; i++) {
            price += 0.00001;
            e.acceptTick("EURUSD_otc", price, T + i * 1000L, 10);
        }
        for (int i = 21; i <= 40; i++) {
            price += 0.00010;
            e.acceptTick("EURUSD_otc", price, T + i * 1000L, 10);
        }
        assertTrue("upward quote velocity must be positive", e.getTickVelocity() > 0.0);
        assertTrue("increasing upward speed must produce positive velocity acceleration",
            e.getTickVelocityAcceleration() > 0.0);
    }

    @Test public void measuresNegativeVelocityWhenRecentPriceFalls() {
        SignalEngine e = new SignalEngine();
        e.acceptTick("EURUSD_otc", 1.10000, T, 10);
        double price = 1.10000;
        for (int i = 1; i <= 30; i++) {
            price -= 0.00010;
            e.acceptTick("EURUSD_otc", price, T + i * 1000L, 10);
        }
        assertTrue("downward quote velocity must be negative", e.getTickVelocity() < 0.0);
    }

    @Test public void oneSignalPerCandleAndNoNextSignalBeforeExpiry() throws Exception {
        SignalEngine e = new SignalEngine();
        e.acceptHistory("EURUSD_otc",10,history(bullishPullbackSetup()));
        seedLiveTape(e, true, 1.1012);
        e.acceptTick("EURUSD_otc",1.1012,T+480000,10);
        e.acceptTick("EURUSD_otc",1.1018,T+481000,10);
        e.acceptTick("EURUSD_otc",1.1019,T+482000,10);
        assertEquals("Expected CALL; reason=" + e.getReason(), "CALL",e.getSignal());

        // No second signal while the first 10-second contract is unresolved.
        e.acceptTick("EURUSD_otc",1.1017,T+483000,10);
        e.acceptTick("EURUSD_otc",1.1016,T+489999,10);
        assertEquals("CALL",e.getSignal());

        // First genuine quote at entry+10 seconds settles the contract.
        e.acceptTick("EURUSD_otc",1.1020,T+490000,10);
        assertEquals(1,e.getWins());
        assertEquals("WAIT",e.getSignal());
    }

    @Test public void tenSecondSettlementUsesFirstRealTickAtOrAfterExpiry() throws Exception {
        SignalEngine e = new SignalEngine();
        e.acceptHistory("EURUSD_otc",10,history(bullishPullbackSetup()));
        seedLiveTape(e, true, 1.1012);
        e.acceptTick("EURUSD_otc",1.1012,T+480000,10);
        e.acceptTick("EURUSD_otc",1.1018,T+481000,10);
        e.acceptTick("EURUSD_otc",1.1019,T+482000,10);
        assertEquals("Expected CALL; reason=" + e.getReason(), "CALL",e.getSignal());
        e.acceptTick("EURUSD_otc",1.1013,T+489999,10);
        assertEquals(0,e.getWins());
        assertEquals(0,e.getLosses());
        e.acceptTick("EURUSD_otc",1.1020,T+490000,10);
        assertEquals(1,e.getWins());
        e.acceptTick("EURUSD_otc",1.1015,T+493000,10);
        assertEquals(1,e.getWins());
    }
    @Test public void sparseSingleQuoteBucketsCannotReplaceBrokerOhlcHistory() throws Exception {
        SignalEngine e = new SignalEngine();
        e.acceptHistory("EURUSD_otc",10,history(bullishPullbackSetup()));
        // Exactly one quote in each 10-second bucket is insufficient to build
        // a trustworthy OHLC candle; the richer broker history must be used.
        for (int i = 0; i < 15; i++) {
            double price = 1.10150 + i * 0.00001;
            e.acceptTick("EURUSD_otc", price, T + 330000L + i * 10000L, 10);
        }
        e.acceptTick("EURUSD_otc",1.1017,T+480000L,10);
        // A sparse quote stream must not manufacture a directional entry.
        // Compare completed-OHLC-derived metrics with a control engine that has
        // the same broker history and only the final live quote. If sparse tick
        // buckets had replaced broker candles, these values would differ.
        SignalEngine brokerOnly = new SignalEngine();
        brokerOnly.acceptHistory("EURUSD_otc",10,history(bullishPullbackSetup()));
        brokerOnly.acceptTick("EURUSD_otc",1.1017,T+480000L,10);

        assertEquals("Sparse ticks must not replace broker OHLC vector",
            brokerOnly.getVector(), e.getVector(), 0.000000001);
        assertEquals("Sparse ticks must not replace broker OHLC histogram",
            brokerOnly.getHistogram(), e.getHistogram(), 0.000000001);
        assertEquals("Sparse ticks must not replace broker OHLC displacement",
            brokerOnly.getDisplacement(), e.getDisplacement(), 0.000000001);
        assertEquals("Broker history should remain the 15 completed candles",
            15, e.getAssetCandleCount());
    }

    @Test public void acceptsOneMinuteBrokerHistoryWithoutRelabelingItAsTenSecondBars() throws Exception {
        SignalEngine e = new SignalEngine();
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < 16; i++) {
            if (i > 0) json.append(",");
            double open = 1.1000 + i * 0.00002;
            double close = open + (i % 3 == 0 ? -0.000005 : 0.000015);
            json.append("{\"time\":").append(T + i * 60000L)
                .append(",\"open\":").append(open)
                .append(",\"close\":").append(close)
                .append(",\"high\":").append(Math.max(open, close) + 0.00002)
                .append(",\"low\":").append(Math.min(open, close) - 0.00002).append("}");
        }
        e.acceptHistory("EURUSD_otc", 60, new JSONArray(json.append("]").toString()));
        // The quote at the final candle's opening keeps that 1m bar forming;
        // the next 10s quote triggers a scan against the 15 earlier closed 1m bars.
        e.acceptTick("EURUSD_otc", 1.1004, T + 900000L, 60);
        e.acceptTick("EURUSD_otc", 1.1005, T + 910000L, 60);
        assertEquals("The forming 1m candle must be excluded", 15, e.getAssetCandleCount());
        assertFalse("Available broker OHLC history must be used immediately",
            e.getReason().contains("ROLLING CANDLE MEMORY"));
    }

    @Test public void liveTickRetentionIsIndependentForEachSelectedPair() {
        SignalEngine e = new SignalEngine();
        for (int i = 0; i < 40; i++)
            e.acceptTick("EURUSD_otc", 1.1000 + i * 0.00001, T + i * 1000L, 10);
        for (int i = 0; i < 950; i++)
            e.acceptTick("GBPUSD_otc", 1.2500 + i * 0.000001, T + 41000L + i * 100L, 10);
        // Switching back to EURUSD must reveal its retained quote history;
        // GBPUSD traffic must not evict the first pair's tape.
        e.acceptTick("EURUSD_otc", 1.1005, T + 130000L, 10);
        assertTrue("EURUSD's own quote-direction history must still exist",
            e.getDirectionalUpTicks() > 0);
    }

    @Test public void otherPairTicksCannotOverwriteOpenContractsVisibleEntryPrice() throws Exception {
        SignalEngine e = new SignalEngine();
        e.acceptHistory("EURUSD_otc", 10, history(bullishPullbackSetup()));
        seedLiveTape(e, true, 1.1012);
        e.acceptTick("EURUSD_otc", 1.1012, T + 480000L, 10);
        e.acceptTick("EURUSD_otc", 1.1018, T + 481000L, 10);
        e.acceptTick("EURUSD_otc", 1.1019, T + 482000L, 10);
        assertEquals("CALL", e.getSignal());
        e.acceptTick("GBPUSD_otc", 1.3000, T + 483000L, 10);
        assertEquals("An unrelated pair must not replace the active pair's latest price",
            1.1019, e.getLastPrice(), 0.00000001);
        assertEquals("An unrelated pair must not change the open contract entry",
            1.1012, e.getPendingEntryPrice(), 0.00000001);
    }

    @Test public void feedQualityForOnePairDoesNotContaminateAnotherPair() throws Exception {
        SignalEngine e = new SignalEngine();
        e.acceptHistory("EURUSD_otc", 10, history(bullishPullbackSetup()));
        e.setFeedQuality("EURUSD_otc", 10, 0, 0, 250.0, 0, 20);
        e.acceptTick("EURUSD_otc", 1.1012, T + 480000L, 10);
        assertEquals("WAIT", e.getSignal());
        assertTrue(e.getReason().contains("feed quality below safe threshold"));

        e.acceptHistory("GBPUSD_otc", 10, history(bullishPullbackSetup()));
        e.setFeedQuality("GBPUSD_otc", 0, 0, 0, 0.0, 0, 20);
        seedLiveTapeFor(e, "GBPUSD_otc", true, 1.1012);
        e.acceptTick("GBPUSD_otc", 1.1012, T + 480000L, 10);
        e.acceptTick("GBPUSD_otc", 1.1018, T + 481000L, 10);
        assertEquals("A clean GBPUSD feed should not inherit EURUSD's errors; reason=" +
            e.getReason(), "CALL", e.getSignal());
    }

    @Test public void unreliableQxFeedBlocksOtherwiseValidEntry() throws Exception {
        SignalEngine e = new SignalEngine();
        e.acceptHistory("EURUSD_otc", 10, history(bullishPullbackSetup()));
        e.setFeedQuality(10, 0, 0, 250.0, 0, 20);
        e.acceptTick("EURUSD_otc", 1.1012, T + 480000L, 10);
        assertEquals("WAIT", e.getSignal());
        assertTrue(e.getReason().contains("feed quality below safe threshold"));
    }


    @Test public void histogramBarsFollowLiveQuotesEvenWhenBrokerHistoryExists() throws Exception {
        SignalEngine e = new SignalEngine();
        e.acceptHistory("EURUSD_otc", 10, history(bullishPullbackSetup()));
        e.acceptTick("EURUSD_otc", 1.10120, T + 480000L, 10);
        org.json.JSONArray beforeBars = e.getHistogramBars();
        double before = beforeBars.getDouble(beforeBars.length() - 1);
        e.acceptTick("EURUSD_otc", 1.10140, T + 481000L, 10);
        org.json.JSONArray afterBars = e.getHistogramBars();
        double after = afterBars.getDouble(afterBars.length() - 1);
        assertTrue("The live histogram must change with the forming QX candle", after > before);
        assertEquals("The live quote tape is the histogram source after quotes arrive", 1,
            afterBars.length());
    }

    @Test public void liveTickCandleCounterRequiresFifteenConsecutiveCompletedBuckets() {
        SignalEngine e = new SignalEngine();
        for (int bucket = 0; bucket < 15; bucket++) {
            long start = T + bucket * 10000L;
            e.acceptTick("EURUSD_otc", 1.1000 + bucket * 0.00001, start + 1000L, 10);
            e.acceptTick("EURUSD_otc", 1.1000 + bucket * 0.00001 + 0.000001, start + 2000L, 10);
        }
        e.acceptTick("EURUSD_otc", 1.1002, T + 151000L, 10); // starts the next bucket
        assertEquals(15, e.getLiveTickCandleCount());
    }
}