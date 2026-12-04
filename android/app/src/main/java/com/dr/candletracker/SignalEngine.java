package com.dr.candletracker;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Video-style directional-evidence engine. It uses broker-supplied OHLC history
 * and validated live Market-QX quote events. No synthetic candles or legacy
 * EMA/RSI/MACD indicators are used.
 */
public final class SignalEngine {
    private static final int MAX_CANDLES = 900, MAX_TICKS = 900;
    private final List<Candle> candles = new ArrayList<>();
    // Keep broker OHLC isolated from locally aggregated tick candles. Mixing the
    // two streams can silently contaminate the 15-20 candle strategy window.
    private final Map<String, List<Candle>> brokerHistoryByAsset = new HashMap<>();
    // Preserve the broker chart timeframe; never relabel 1m/5m OHLC as 10s bars.
    private final Map<String, Long> brokerPeriodMillisByAsset = new HashMap<>();
    private final List<Tick> tape = new ArrayList<>();
    private final Map<String, Long> lastTimestampByAsset = new HashMap<>();
    private final Map<String, Long> liveBucketByAsset = new HashMap<>();
    // A setup may emit at most once per chart candle. Separately, only one
    // unresolved 10-second binary contract may exist at a time.
    private final Map<String, Long> issuedCandleBucketByAsset = new HashMap<>();
    private final List<Pending> pendingResults = new ArrayList<>();
    private final List<TradeRecord> tradeHistory = new ArrayList<>();
    private static final int MAX_TRADE_HISTORY = 200;
    // User-selected binary contract horizon; existing open contracts retain their own expiry.
    private int selectedExpirySeconds = 10;
    private int lastSettledExpirySeconds = 10;
    private int signalCount;
    private String asset = "WAITING FOR QX", signal = "WAIT";
    private String reason = "Waiting for real Market-QX candles.";
    private int wins, losses, ties;
    private long lastTimestamp;
    private double lastPrice = Double.NaN, signalProbability;
    private double lastHistogram, lastVector, lastDisplacement;
    private long feedGaps, feedOutOfOrder, feedDuplicates, feedAccepted, feedAgeMs;
    private double feedJitterMs;
    private final Map<String, FeedQuality> feedQualityByAsset = new HashMap<>();
    private double lastTickVelocity, lastTickVelocityAcceleration;

    /** Native bridge feed-integrity telemetry; never used as directional evidence. */
    public synchronized void setFeedQuality(long gaps, long outOfOrder, long duplicates,
            double jitterMs, long arrivalAgeMs, long acceptedTicks) {
        feedGaps = Math.max(0, gaps);
        feedOutOfOrder = Math.max(0, outOfOrder);
        feedDuplicates = Math.max(0, duplicates);
        feedJitterMs = Double.isFinite(jitterMs) ? Math.max(0, jitterMs) : 0;
        feedAgeMs = Math.max(0, arrivalAgeMs);
        feedAccepted = Math.max(0, acceptedTicks);
    }

    /** Feed integrity is tracked independently for every QX instrument. */
    public synchronized void setFeedQuality(String symbol, long gaps, long outOfOrder,
            long duplicates, double jitterMs, long arrivalAgeMs, long acceptedTicks) {
        if (symbol == null || !symbol.matches("[A-Za-z0-9_./-]{3,32}")) return;
        feedQualityByAsset.put(symbol, new FeedQuality(gaps, outOfOrder, duplicates,
            jitterMs, arrivalAgeMs, acceptedTicks));
    }

    private double feedReliability(String symbol) {
        FeedQuality q = feedQualityByAsset.get(symbol);
        long gaps = q == null ? feedGaps : q.gaps;
        long outOfOrder = q == null ? feedOutOfOrder : q.outOfOrder;
        long duplicates = q == null ? feedDuplicates : q.duplicates;
        double jitter = q == null ? feedJitterMs : q.jitterMs;
        long age = q == null ? feedAgeMs : q.ageMs;
        long accepted = q == null ? feedAccepted : q.accepted;
        double denominator = Math.max(1.0, accepted);
        double errorRate = (3.0*gaps + outOfOrder + duplicates) / denominator;
        double penalty = Math.min(0.28, errorRate * 4.0);
        if (jitter > 50.0) penalty += Math.min(0.12, (jitter-50.0)/1000.0);
        if (age > 500) penalty += 0.05;
        if (age > 1500) penalty += 0.10;
        return clamp(1.0-penalty, 0.60, 1.0);
    }

    public synchronized void acceptTick(String symbol, double price, long timestamp) {
        acceptTick(symbol, price, timestamp, 10L, null);
    }

    /** Consume a genuine QX quote using the chart's currently selected period. */
    public synchronized void acceptTick(String symbol, double price, long timestamp, long periodSeconds) {
        acceptTick(symbol, price, timestamp, periodSeconds, null);
    }

    /** The optional broker direction value is metadata only; directional math uses observed price deltas. */
    public synchronized void acceptTick(String symbol, double price, long timestamp,
            long periodSeconds, Integer brokerDirection) {
        if (symbol == null || !symbol.matches("[A-Za-z0-9_./-]{3,32}") ||
            !Double.isFinite(price) || price <= 0 || timestamp <= 0) return;
        // Internal quote micro-candles are intentionally 10 seconds; the
        // broker chart timeframe remains separately preserved in OHLC history.
        final long duration = 10_000L;
        Long previous = lastTimestampByAsset.get(symbol);
        // QX quote timestamps identify events: ignore duplicate and older frames.
        if (previous != null && timestamp <= previous) return;

        // Settle the active contract first. Until this exact expiry event arrives,
        // no new signal is allowed for any asset.
        boolean settled = settlePending(symbol, timestamp, price);
        if (settled && symbol.equals(asset)) {
            signal = "WAIT";
            signalProbability = 0;
            reason = "Previous " + lastSettledExpirySeconds + "-second signal completed; waiting for a fresh candle/setup.";
        }
        // Do not switch the visible asset away from an unresolved contract.
        // Once it settles, the next incoming asset can become the scan target.
        if (pendingResults.isEmpty() && !symbol.equals(asset)) {
            asset = symbol;
            signal = "WAIT";
            signalProbability = 0;
            reason = "Scanning real QX candle flow for " + symbol;
        }
        lastTimestampByAsset.put(symbol, timestamp);
        long bucket = timestamp / duration * duration;
        Candle current = lastCandle(symbol);
        if (current != null && bucket < current.bucket) return;
        // Evaluate only on the first genuine quote of a NEW candle. The prior
        // candle has just closed, so its OHLC is final; subsequent ticks inside
        // this candle cannot flip or repeat the decision.
        boolean firstTickOfNewCandle = current == null || bucket > current.bucket;
        liveBucketByAsset.put(symbol, bucket);
        if (firstTickOfNewCandle) {
            current = new Candle(symbol, bucket, price);
            candles.add(current);
            trimCandlesForAsset(symbol);
        }
        current.update(price);
        if (symbol.equals(asset)) {
            lastTimestamp = timestamp;
            lastPrice = price;
        }
        tape.add(new Tick(symbol, price, timestamp));
        trimTapeForAsset(symbol);
        // Refresh tick-speed telemetry for the visible asset only. A background
        // quote from another instrument must never overwrite its live readout.
        if (symbol.equals(asset)) {
            TickContext liveTickContext = analyzeTickContext(symbol);
            lastTickVelocity = liveTickContext.velocity;
            lastTickVelocityAcceleration = liveTickContext.velocityAcceleration;
        }

        // Signal lifecycle: one unresolved contract globally, and no more than
        // one emitted setup per chart candle for the selected asset. This avoids
        // repeated CALL/PUT alerts on every 10-second sub-window of one candle.
        Long issuedCandle = issuedCandleBucketByAsset.get(symbol);
        boolean candleAlreadyUsed = issuedCandle != null && issuedCandle.longValue() == bucket;
        if (firstTickOfNewCandle && !settled && pendingResults.isEmpty() && !candleAlreadyUsed) {
            int contractExpirySeconds = selectedExpirySeconds;
            Scan scan = scan(symbol, bucket, price, timestamp, contractExpirySeconds);
            signal = scan.signal;
            signalProbability = scan.probability;
            reason = scan.reason;
            if (!"WAIT".equals(scan.signal)) {
                signalCount++;
                pendingResults.add(new Pending(symbol, scan.signal, price, timestamp, timestamp + contractExpirySeconds * 1000L, contractExpirySeconds));
                issuedCandleBucketByAsset.put(symbol, bucket);
            } else {
                signalCount = 0;
                // WAIT is also a completed decision for this candle. Do not
                // re-evaluate against later intra-candle ticks.
                issuedCandleBucketByAsset.put(symbol, bucket);
            }
        }
    }

    /**
     * Broker history arrives from the JS bridge as objects {time,open,close,high,low}.
     * Array rows [time,open,close,high,low] are also accepted for protocol variants.
     */
    public synchronized void acceptHistory(String symbol, long periodSeconds, JSONArray rows) {
        if (symbol == null || !symbol.matches("[A-Za-z0-9_./-]{3,32}") || rows == null) return;
        // Keep the actual broker timeframe (10s, 1m, 5m, etc.). The scanner
        // excludes the still-forming candle using this duration, while live
        // 10-second tick bars remain a separate, validated microstructure source.
        if (periodSeconds < 1L || periodSeconds > 86400L) return;
        long duration = periodSeconds * 1000L;
        Map<Long, Candle> unique = new HashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            try {
                double rawTime, open, close, high, low;
                JSONObject object = rows.optJSONObject(i);
                if (object != null) {
                    rawTime = number(object, "time", "timestamp", "t");
                    open = number(object, "open", "o");
                    close = number(object, "close", "c");
                    high = number(object, "high", "h");
                    low = number(object, "low", "l");
                } else {
                    JSONArray row = rows.optJSONArray(i);
                    if (row == null || row.length() < 5) continue;
                    rawTime = row.getDouble(0);
                    open = row.getDouble(1); close = row.getDouble(2);
                    high = row.getDouble(3); low = row.getDouble(4);
                }
                long time = (long) rawTime;
                if (time > 0 && time < 100000000000L) time *= 1000L;
                if (time <= 0 || !Double.isFinite(open) || !Double.isFinite(close) ||
                    !Double.isFinite(high) || !Double.isFinite(low) || open <= 0 || close <= 0 ||
                    high < Math.max(open, close) || low > Math.min(open, close) || low <= 0) continue;
                long bucket = time / duration * duration;
                unique.put(bucket, new Candle(symbol, bucket, open, high, low, close));
            } catch (JSONException ignored) {}
        }
        if (unique.isEmpty()) return;
        List<Candle> imported = new ArrayList<>(unique.values());
        imported.sort((a, b) -> Long.compare(a.bucket, b.bucket));
        // Preserve the broker stream as its own authoritative history source;
        // live tick candles remain separate and are used only as a validated fallback.
        brokerHistoryByAsset.put(symbol, new ArrayList<>(imported));
        brokerPeriodMillisByAsset.put(symbol, duration);
        for (int i = candles.size() - 1; i >= 0; i--)
            if (candles.get(i).asset.equals(symbol)) candles.remove(i);
        candles.addAll(imported);
        while (candles.size() > MAX_CANDLES) candles.remove(0);
        if (pendingResults.isEmpty()) {
            asset = symbol;
            signal = "WAIT";
            signalCount = 0;
            signalProbability = 0;
            reason = "Loaded " + imported.size() + " genuine QX OHLC candles; scanning live flow.";
        }
        liveBucketByAsset.remove(symbol);
    }

    private void trimCandlesForAsset(String symbol) {
        int count = 0;
        for (Candle candle : candles) if (candle.asset.equals(symbol)) count++;
        while (count > MAX_CANDLES) {
            for (int i = 0; i < candles.size(); i++) {
                if (candles.get(i).asset.equals(symbol)) { candles.remove(i); count--; break; }
            }
        }
    }

    private void trimTapeForAsset(String symbol) {
        int count = 0;
        for (Tick tick : tape) if (tick.asset.equals(symbol)) count++;
        while (count > MAX_TICKS) {
            for (int i = 0; i < tape.size(); i++) {
                if (tape.get(i).asset.equals(symbol)) { tape.remove(i); count--; break; }
            }
        }
    }

    private static double number(JSONObject o, String... keys) {
        for (String key : keys) {
            Object v = o.opt(key);
            if (v instanceof Number) return ((Number) v).doubleValue();
            if (v instanceof String) {
                try { return Double.parseDouble((String) v); } catch (NumberFormatException ignored) {}
            }
        }
        return Double.NaN;
    }

    private Candle lastCandle(String symbol) {
        for (int i = candles.size() - 1; i >= 0; i--)
            if (candles.get(i).asset.equals(symbol)) return candles.get(i);
        return null;
    }

    private boolean settlePending(String symbol, long timestamp, double expiryPrice) {
        boolean settled = false;
        for (int i = pendingResults.size() - 1; i >= 0; i--) {
            Pending p = pendingResults.get(i);
            if (!p.asset.equals(symbol) || timestamp < p.expiresAt) continue;
            double delta = expiryPrice - p.entry;
            String outcome;
            if (Math.abs(delta) < Math.max(1e-12, Math.abs(p.entry) * 1e-12)) { ties++; outcome = "TIE"; }
            else if (("CALL".equals(p.signal) && delta > 0) || ("PUT".equals(p.signal) && delta < 0)) { wins++; outcome = "WIN"; }
            else { losses++; outcome = "LOSS"; }
            tradeHistory.add(new TradeRecord(p.asset, p.signal, p.entry, expiryPrice,
                p.entryAt, p.expiresAt, timestamp, p.expirySeconds, outcome));
            while (tradeHistory.size() > MAX_TRADE_HISTORY) tradeHistory.remove(0);
            lastSettledExpirySeconds = p.expirySeconds;
            pendingResults.remove(i);
            settled = true;
        }
        return settled;
    }

    /**
     * Price-action signal procedure inferred from the reference panel's OHLC
     * memory, directional histogram, vector and live feed.
     *
     * Direction alone is never an entry. A continuation needs a real pullback
     * followed by renewed candle confirmation. A reversal needs a decisive
     * close through the recent structure boundary. Extended moves, weak closes,
     * opposing live flow and choppy memory remain WAIT.
     */
    private Scan scan(String symbol, long currentBucket, double livePrice, long nowMillis, int expirySeconds) {
        // Entry decisions are based ONLY on closed broker candles.
        // The live/forming candle is deliberately excluded: its wick and body
        // can reverse before close, creating transient false CALL/PUT entries.
        // Rolling market context: consume up to the latest 20 already-available
        // completed candles. Fifteen is the minimum evidence window; this does
        // not create an extra 15/20-candle delay after startup/history delivery.
        final int minimumMemory = 15, maximumMemory = 20;
        List<Candle> recentMemory = new ArrayList<>();
        int count = 0;
        // Never mix broker OHLC with one-quote local tick buckets. If genuine
        // broker history exists, use that stream alone unless a complete,
        // validated 15-bar tick window explicitly qualifies below.
        List<Candle> historySource = brokerHistoryByAsset.get(symbol);
        if (historySource == null || historySource.isEmpty()) historySource = candles;
        long sourcePeriodMillis = brokerPeriodMillisByAsset.getOrDefault(symbol, 10_000L);
        long currentHistoryBucket = currentBucket / sourcePeriodMillis * sourcePeriodMillis;
        for (int i = historySource.size() - 1; i >= 0; i--) {
            Candle c = historySource.get(i);
            if (!c.asset.equals(symbol) || c.bucket >= currentHistoryBucket) continue;
            count++;
            recentMemory.add(0, c);
            if (recentMemory.size() >= maximumMemory) break;
        }
        boolean tickDerivedBars = false;
        // Prefer the latest closed 10-second bars aggregated from real QX ticks
        // for a 10-second expiry, regardless of the chart's selected timeframe.
        // Genuine broker OHLC remains the fallback while the live tick window warms.
        List<Candle> microBars = buildTickBars(symbol, nowMillis, 10_000L);
        if (microBars.size() >= 15) {
            recentMemory.clear();
            recentMemory.addAll(microBars);
            count = recentMemory.size();
            tickDerivedBars = true;
        }
        // Broker history is a structural fallback, not a perpetual live signal
        // source. If the broker has stopped refreshing its candles, block entries
        // rather than repeatedly trading from an old 15-bar snapshot.
        if (!tickDerivedBars && !recentMemory.isEmpty()) {
            Candle newestClosed = recentMemory.get(recentMemory.size() - 1);
            long historyAge = nowMillis - (newestClosed.bucket + sourcePeriodMillis);
            long staleLimit = Math.max(30_000L, sourcePeriodMillis * 2L);
            if (historyAge > staleLimit)
                return new Scan("WAIT", 0, "WAIT · broker OHLC history is stale (" +
                    (historyAge / 1000L) + "s old); waiting for refreshed history or 15 validated live tick candles.");
        }
        if (count < minimumMemory)
            return new Scan("WAIT", 0,
                "ROLLING CANDLE MEMORY · using available closed candles (" + count + "/" + minimumMemory + " minimum); waiting for sufficient history.");

        // Feed integrity is a safety gate, not a CALL/PUT direction score.
        // Do not enter when QX quote delivery is stale, gappy, or highly jittered.
        double reliability = feedReliability(symbol);
        if (reliability < 0.82)
            return new Scan("WAIT", 0, "WAIT · QX feed quality below safe threshold (" +
                signed(reliability) + ") · gaps " + feedGaps + " · out-of-order " +
                feedOutOfOrder + " · duplicates " + feedDuplicates + " · jitter " +
                signed(feedJitterMs) + "ms.");

        // Every signal must inspect the same 15 completed candles. The live/forming
        // candle is excluded from the visual read and is used only for tick-flow confirmation.
        int completedWindow = Math.min(maximumMemory, recentMemory.size());
        List<Candle> stream = new ArrayList<>(
            recentMemory.subList(recentMemory.size() - completedWindow, recentMemory.size()));
        int length = stream.size();
        Candle last = stream.get(length - 1);
        Candle previous = stream.get(length - 2);

        double atr = 0.0, histogram = 0.0, vectorBody = 0.0, vectorClose = 0.0;
        double barCount = 0.0, totalPath = 0.0;
        int bullishBars = 0, bearishBars = 0, reversals = 0, priorDirection = 0;
        for (int i = 0; i < length; i++) {
            Candle c = stream.get(i);
            double range = safeRange(c);
            double body = clamp((c.close - c.open) / range, -1.0, 1.0);
            double closePosition = clamp(((c.close - c.low) - (c.high - c.close)) / range, -1.0, 1.0);
            histogram += (body + closePosition) * 0.5;
            vectorBody += body;
            vectorClose += closePosition;
            barCount += 1.0;
            atr += range;
            int d = direction(c.close - c.open);
            if (d > 0) bullishBars++;
            else if (d < 0) bearishBars++;
            if (d != 0 && priorDirection != 0 && d != priorDirection) reversals++;
            if (d != 0) priorDirection = d;
            if (i > 0) totalPath += Math.abs(c.close - stream.get(i - 1).close);
        }
        atr /= length;
        histogram = clamp(histogram / barCount, -1, 1);
        double vector = clamp((vectorBody + vectorClose) / barCount, -1, 1);
        double displacement = totalPath <= 1e-12 ? 0 :
            clamp((last.close - stream.get(0).close) / totalPath, -1, 1);
        lastHistogram = histogram;
        lastVector = vector;
        lastDisplacement = displacement;

        // Regression slope across the completed candle closes, normalized by ATR.
        // This is price momentum from genuine QX OHLC, not a synthetic indicator.
        double meanX = (length - 1) * 0.5, meanY = 0.0, covariance = 0.0, varianceX = 0.0;
        for (int i = 0; i < length; i++) meanY += stream.get(i).close;
        meanY /= length;
        for (int i = 0; i < length; i++) {
            double dx = i - meanX;
            covariance += dx * (stream.get(i).close - meanY);
            varianceX += dx * dx;
        }
        double slopeMomentum = varianceX <= 0 ? 0 : clamp((covariance / varianceX) / Math.max(atr, 1e-12), -1, 1);
        int liveTickCount = recentTickCount(symbol);
        double liveTickMomentum = tickFlow(symbol);
        double momentum = liveTickCount >= 4 ? liveTickMomentum : slopeMomentum;

        // Compare the earlier and later halves for higher-high/higher-low
        // or lower-high/lower-low structure rather than following candle color.
        int half = length / 2;
        double earlyHigh = Double.NEGATIVE_INFINITY, earlyLow = Double.POSITIVE_INFINITY;
        double lateHigh = Double.NEGATIVE_INFINITY, lateLow = Double.POSITIVE_INFINITY;
        for (int i = 0; i < length; i++) {
            Candle c = stream.get(i);
            if (i < half) {
                earlyHigh = Math.max(earlyHigh, c.high);
                earlyLow = Math.min(earlyLow, c.low);
            } else {
                lateHigh = Math.max(lateHigh, c.high);
                lateLow = Math.min(lateLow, c.low);
            }
        }
        boolean bullishStructure = lateHigh > earlyHigh + atr * 0.08 &&
            lateLow > earlyLow - atr * 0.12;
        boolean bearishStructure = lateLow < earlyLow - atr * 0.08 &&
            lateHigh < earlyHigh + atr * 0.12;

        // Detect a pullback before continuation; a string of green/red candles
        // by itself cannot qualify as an entry.
        boolean bullishPullback = false, bearishPullback = false;
        int greenRun = 0, redRun = 0, maxGreenRun = 0, maxRedRun = 0;
        double highestBeforeLast = Double.NEGATIVE_INFINITY;
        double lowestBeforeLast = Double.POSITIVE_INFINITY;
        // A pullback must be recent (last four completed bars), not merely
        // any opposite-colour candle somewhere in the 15-20 bar history.
        for (int i = Math.max(0, length - 4); i < length - 1; i++) {
            Candle c = stream.get(i);
            if (c.close < c.open || (i > 0 &&
                c.low < stream.get(i - 1).low - atr * 0.08)) bullishPullback = true;
            if (c.close > c.open || (i > 0 &&
                c.high > stream.get(i - 1).high + atr * 0.08)) bearishPullback = true;
            if (c.close > c.open) { greenRun++; redRun = 0; }
            else if (c.close < c.open) { redRun++; greenRun = 0; }
            else { greenRun = 0; redRun = 0; }
            maxGreenRun = Math.max(maxGreenRun, greenRun);
            maxRedRun = Math.max(maxRedRun, redRun);
            highestBeforeLast = Math.max(highestBeforeLast, c.high);
            lowestBeforeLast = Math.min(lowestBeforeLast, c.low);
        }

        double lastRange = safeRange(last);
        double lastBody = Math.abs(last.close - last.open);
        double lastClosePosition = clamp(
            ((last.close - last.low) - (last.high - last.close)) / lastRange, -1, 1);
        boolean bullishConfirmation = last.close > last.open &&
            last.close > previous.close && lastBody >= atr * 0.28 &&
            lastClosePosition >= 0.28;
        boolean bearishConfirmation = last.close < last.open &&
            last.close < previous.close && lastBody >= atr * 0.28 &&
            lastClosePosition <= -0.28;

        // A confirmed structure break can qualify as a reversal even while the
        // older trend points the other way. It must close beyond prior structure.
        boolean bearishBreak = last.close < lowestBeforeLast - atr * 0.04 &&
            last.close < last.open && lastBody >= atr * 0.42 &&
            lastClosePosition <= -0.38;
        boolean bullishBreak = last.close > highestBeforeLast + atr * 0.04 &&
            last.close > last.open && lastBody >= atr * 0.42 &&
            lastClosePosition >= 0.38;

        // Video chart example: price rebounds into a prior high, rejects it,
        // and turns red. Treat this as a reversal only when the preceding
        // directional move is still visible in the candle-memory vector.
        double upperWick = last.high - Math.max(last.open, last.close);
        double lowerWick = Math.min(last.open, last.close) - last.low;
        int priorBullishBars = 0, priorBearishBars = 0;
        for (int i = 0; i < length - 1; i++) {
            Candle c = stream.get(i);
            if (c.close > c.open) priorBullishBars++;
            else if (c.close < c.open) priorBearishBars++;
        }
        // A wick alone is not a reversal. Require visible prior pressure in the
        // opposite direction and a rejection close beyond the previous close.
        boolean priorBullishPressure = previous.close > stream.get(0).close + atr * 0.20 ||
            priorBullishBars >= Math.max(2, (length - 1 + 1) / 2);
        boolean priorBearishPressure = previous.close < stream.get(0).close - atr * 0.20 ||
            priorBearishBars >= Math.max(2, (length - 1 + 1) / 2);
        boolean bearishRejection = priorBullishPressure &&
            last.high >= highestBeforeLast - atr * 0.18 &&
            upperWick >= Math.max(lastBody * 0.55, atr * 0.10) &&
            lastClosePosition <= 0.22 && last.close < last.open &&
            last.close < previous.close;
        boolean bullishRejection = priorBearishPressure &&
            last.low <= lowestBeforeLast + atr * 0.18 &&
            lowerWick >= Math.max(lastBody * 0.55, atr * 0.10) &&
            lastClosePosition >= -0.22 && last.close > last.open &&
            last.close > previous.close;

        // Full binary-price-action context, computed only from the already available
        // 15-candle completed OHLC window. This remains bounded (O(15)); it adds no
        // sleep, network request, or extra candle wait to the live signal cycle.
        BinaryContext binary = analyzeBinaryContext(stream, atr);
        double[] awarenessOpen = new double[length], awarenessHigh = new double[length];
        double[] awarenessLow = new double[length], awarenessClose = new double[length];
        for (int i = 0; i < length; i++) {
            Candle c = stream.get(i);
            awarenessOpen[i] = c.open; awarenessHigh[i] = c.high;
            awarenessLow[i] = c.low; awarenessClose[i] = c.close;
        }
        QxMarketAwareness.Context awareness = QxMarketAwareness.analyze(
            awarenessOpen, awarenessHigh, awarenessLow, awarenessClose);

        // Mathematical indicator state from completed 10-second OHLC only.
        // EMA(5/9), Wilder RSI(7), and ATR(7) are context checks, not weighted scores.
        IndicatorMath.Result indicators = IndicatorMath.calculate(stream);

        // Broker-feed liquidity proxy: repeated OHLC wick tests create local
        // support/resistance zones. This is NOT traded volume or a full order book.
        int supportTouches = 0, resistanceTouches = 0;
        for (int i = 0; i < length - 1; i++) {
            Candle c = stream.get(i);
            if (Math.abs(c.low - lowestBeforeLast) <= atr * 0.22) supportTouches++;
            if (Math.abs(c.high - highestBeforeLast) <= atr * 0.22) resistanceTouches++;
        }
        boolean supportHold = last.low <= lowestBeforeLast + atr * 0.24 &&
            last.close > lowestBeforeLast && lowerWick >= atr * 0.08;
        boolean resistanceReject = last.high >= highestBeforeLast - atr * 0.24 &&
            last.close < highestBeforeLast && upperWick >= atr * 0.08;
        boolean bullishLiquiditySweep = last.low < lowestBeforeLast - atr * 0.025 &&
            last.close > lowestBeforeLast && lowerWick >= atr * 0.08;
        boolean bearishLiquiditySweep = last.high > highestBeforeLast + atr * 0.025 &&
            last.close < highestBeforeLast && upperWick >= atr * 0.08;

        double recentLow = Double.POSITIVE_INFINITY;
        double recentHigh = Double.NEGATIVE_INFINITY;
        for (int i = Math.max(0, length - 6); i < length; i++) {
            recentLow = Math.min(recentLow, stream.get(i).low);
            recentHigh = Math.max(recentHigh, stream.get(i).high);
        }
        boolean overextendedUp = last.close - recentLow > atr * 3.6 || maxGreenRun >= 4;
        boolean overextendedDown = recentHigh - last.close > atr * 3.6 || maxRedRun >= 4;

        boolean chop = reversals >= length - 4 &&
            Math.abs(displacement) < 0.24 &&
            Math.abs(histogram) < 0.28 && Math.abs(vector) < 0.28;
        if (chop)
            return new Scan("WAIT", 0,
                "WAIT · alternating candles / weak directional structure; no clean setup.");

        int histDir = direction(histogram);
        int vectorDir = direction(vector);
        int displacementDir = direction(displacement);
        // Two-of-three OHLC evidence is sufficient; do not require every
        // derived measure to agree before accepting genuine broker candles.
        int bullishVotes = (histDir > 0 ? 1 : 0) +
            (vectorDir > 0 ? 1 : 0) + (displacementDir > 0 ? 1 : 0);
        int bearishVotes = (histDir < 0 ? 1 : 0) +
            (vectorDir < 0 ? 1 : 0) + (displacementDir < 0 ? 1 : 0);
        if (momentum > 0.12) bullishVotes++;
        else if (momentum < -0.12) bearishVotes++;
        // Require two independent directional reads, not one isolated vote.
        // A decisive structure break remains a separate valid reversal trigger.
        boolean alignedUp = bullishVotes >= 2 || bullishBreak;
        boolean alignedDown = bearishVotes >= 2 || bearishBreak;

        // Continuations need actual structure or a pullback; broad OHLC alignment
        // alone is not enough to chase a candle in the direction of the last move.
        boolean callContinuation = bullishConfirmation && bullishPullback &&
            last.close > previous.high + atr * 0.02 &&
            (bullishStructure || binary.bullishBreakout) && momentum > 0.05 &&
            !overextendedUp && !binary.blocksCallContinuation && !awareness.blocksCall;
        boolean putContinuation = bearishConfirmation && bearishPullback &&
            last.close < previous.low - atr * 0.02 &&
            (bearishStructure || binary.bearishBreakout) && momentum < -0.05 &&
            !overextendedDown && !binary.blocksPutContinuation && !awareness.blocksPut;
        // Reversals require prior opposite pressure plus a real reclaim/rejection.
        // A wick or a shallow support/resistance touch alone cannot create a trade.
        boolean callReversal = (bullishBreak && alignedUp && !overextendedUp) ||
            (bullishRejection && momentum > 0.05 && lastClosePosition > 0.25) ||
            (bullishLiquiditySweep && priorBearishPressure && momentum > 0.05) ||
            (binary.bullishFakeoutReclaim && priorBearishPressure && momentum > 0.05) ||
            (binary.bullishPinBar && priorBearishPressure && momentum > 0.05) ||
            (supportHold && priorBearishPressure && supportTouches >= 1 &&
            lastClosePosition > 0.25 && momentum > 0.05);
        boolean putReversal = (bearishBreak && alignedDown) ||
            (bearishRejection && momentum < -0.05 && lastClosePosition < -0.25) ||
            (bearishLiquiditySweep && priorBullishPressure && momentum < -0.05) ||
            (binary.bearishFakeoutReject && priorBullishPressure && momentum < -0.05) ||
            (binary.bearishPinBar && priorBullishPressure && momentum < -0.05) ||
            (resistanceReject && priorBullishPressure && resistanceTouches >= 1 &&
            lastClosePosition < -0.25 && momentum < -0.05);

        if ((callContinuation || callReversal) && (putContinuation || putReversal))
            return new Scan("WAIT", 0, "WAIT · CALL and PUT evidence conflict; no forced direction.");
        if (!callContinuation && !putContinuation && !callReversal && !putReversal) {
            String why = "WAIT · no confirmed pullback/continuation or structure-break reversal";
            if (overextendedUp || overextendedDown) why += " · move extended; do not chase";
            else if (binary.blocksCallContinuation || binary.blocksPutContinuation)
                why += " · opposing candle/level context blocks continuation";
            else if (!alignedUp && !alignedDown) why += " · slope/momentum/pressure disagree";
            else if (!(bullishConfirmation || bearishConfirmation)) why += " · candle confirmation missing";
            return new Scan("WAIT", 0, why + " · " + binary.summary +
                " · bull " + bullishBars + " / bear " + bearishBars + ".");
        }

        String result = (callContinuation || callReversal) ? "CALL" : "PUT";
        int expected = "CALL".equals(result) ? 1 : -1;
        boolean reversalEntry = callReversal || putReversal;
        // For continuation entries, require EMA direction and RSI momentum not
        // to contradict one another. A genuine structure-break/rejection reversal
        // is evaluated separately and is not blindly vetoed by lagging EMAs.
        if (!reversalEntry && indicators.ready) {
            boolean indicatorConflict = ("CALL".equals(result) && indicators.emaBear &&
                    indicators.rsiFalling) ||
                ("PUT".equals(result) && indicators.emaBull && indicators.rsiRising);
            if (indicatorConflict)
                return new Scan("WAIT", 0, "WAIT · EMA trend AND RSI momentum conflict with " +
                    result + " · " + indicators.summary());
            if ("CALL".equals(result) && indicators.rsi7 >= 88.0 &&
                    !binary.bullishBreakout)
                return new Scan("WAIT", 0, "WAIT · RSI7 stretched upward; continuation entry is late · " +
                    indicators.summary());
            if ("PUT".equals(result) && indicators.rsi7 <= 12.0 &&
                    !binary.bearishBreakout)
                return new Scan("WAIT", 0, "WAIT · RSI7 stretched downward; continuation entry is late · " +
                    indicators.summary());
        }
        if (!reversalEntry && awareness.bias * expected < -0.68)
            return new Scan("WAIT", 0, "WAIT · market-state bias strongly opposes " +
                result + " · " + awareness.summary);
        if (!reversalEntry && (("CALL".equals(result) && awareness.nearUpperRange) ||
                ("PUT".equals(result) && awareness.nearLowerRange)) &&
                !(binary.bullishBreakout || binary.bearishBreakout))
            return new Scan("WAIT", 0, "WAIT · entry would chase the wrong range extreme · " +
                awareness.summary);
        // The current quote is only a confirmation check, never a candle source.
        double liveAgainst = (livePrice - last.close) * expected;
        // Real quote tape is corroborating evidence, not a blanket veto.
        // Reject only when both price displacement and recent tick pressure
        // strongly oppose the broker-candle setup.
        double liveFlow = tickFlow(symbol);
        // Binary expiry is fixed at 10 seconds. Inspect only genuine quote events
        // from that same horizon; this adds computation, never a waiting delay.
        MicroContext micro = analyzeExpiryTape(symbol, nowMillis, livePrice, atr, expirySeconds * 1000L);
        if (liveAgainst < -atr * 0.85 && liveFlow * expected <= -0.70)
            return new Scan("WAIT", 0,
                "WAIT · completed-candle setup and live QX tick-flow both oppose entry.");
        // If the last ten seconds show a strong opposing impulse AND a reversal
        // in tick acceleration, do not enter against the live microstructure.
        if (micro.samples >= 6 && micro.directionalPressure * expected < -0.72 &&
            micro.displacementAtr * expected < -0.10 &&
            micro.acceleration * expected < -0.18)
            return new Scan("WAIT", 0,
                "WAIT · " + expirySeconds + "-second quote impulse/acceleration opposes " + result +
                " · " + micro.summary);

        double expectedDirection = "CALL".equals(result) ? 1.0 : -1.0;
        TickContext tickContext = analyzeTickContext(symbol);

        // Formula-driven rule evaluation over genuine quote deltas/timestamps.
        // No manually assigned weights, blended score, or probability threshold.
        boolean enoughTickHistory = tickContext.samples >= 3 &&
            tickContext.velocitySamples >= 2;
        boolean tickPressureConfirms = enoughTickHistory &&
            tickContext.pressure12 * expectedDirection > 0.0;
        boolean velocityConfirms = enoughTickHistory &&
            tickContext.velocity * expectedDirection > 0.0;
        boolean accelerationStronglyOpposes = tickContext.velocitySamples >= 6 &&
            tickContext.velocityAcceleration * expectedDirection < -0.20;
        boolean shortPressureStronglyOpposes = tickContext.samples >= 12 &&
            tickContext.pressure12 * expectedDirection < -0.55;
        // A choppy but slightly directional tape can have low path efficiency
        // even when quote pressure and the completed-candle setup agree. Keep a
        // real directional-pressure floor, but accept either modest path efficiency
        // OR a measurable ATR-normalized displacement. Strong opposing impulses
        // remain vetoed above; this is not a signal-on-every-candle fallback.
        boolean tapeConfirms = micro.samples >= 3 &&
            micro.directionalPressure * expectedDirection >= 0.12 &&
            (micro.pathEfficiency * expectedDirection >= 0.025 ||
             micro.displacementAtr * expectedDirection >= 0.015) &&
            micro.acceleration * expectedDirection >= -0.45;
        boolean tapeStronglyOpposes = micro.samples >= 6 &&
            micro.directionalPressure * expectedDirection < -0.55 &&
            micro.displacementAtr * expectedDirection < -0.08;

        // The first valid quote of a new candle is the intended entry point.
        // At that instant there may be only one live tick, so do not force an
        // artificial multi-tick warm-up after the completed OHLC history is ready.
        // Use live tick pressure/velocity as confirmation when available, and
        // apply opposition vetoes only after enough genuine samples exist.
        if (enoughTickHistory && accelerationStronglyOpposes && shortPressureStronglyOpposes)
            return new Scan("WAIT", 0,
                "WAIT · nested rule: tick acceleration AND short-window pressure oppose " +
                result + " · " + tickContext.summary);
        if (tapeStronglyOpposes)
            return new Scan("WAIT", 0,
                "WAIT · " + expirySeconds + "-second tick sequence and displacement oppose " + result +
                " · " + micro.summary);
        // If enough genuine tick samples already exist, require at least one
        // measured direction to corroborate the OHLC setup. Before that point
        // (especially on the first quote of a new candle), do not manufacture
        // a warm-up delay: the completed-candle structure is the available
        // evidence and live-flow opposition vetoes remain active above.
        if (enoughTickHistory && !tickPressureConfirms && !velocityConfirms)
            return new Scan("WAIT", 0,
                "WAIT · measured tick pressure and quote velocity do not confirm " +
                result + " · " + tickContext.summary);
        // Short-expiry entries require observed quote-flow confirmation.
        // If the feed has not supplied at least three real quotes in the selected
        // expiry window, skip this candle rather than guess from slow OHLC alone.
        if (micro.samples < 3 || !tapeConfirms)
            return new Scan("WAIT", 0,
                "WAIT · insufficient or opposing live quote confirmation for " + result +
                " · need >=3 quotes with aligned pressure/path · " + micro.summary);

        signalProbability = 0.0; // legacy field; not a probability or confidence score.
        boolean rejectionSetup = bullishRejection || bearishRejection || resistanceReject || supportHold;
        String setup = (callReversal || putReversal) ?
            (rejectionSetup ? "LEVEL REJECTION / REVERSAL" :
                ((bullishLiquiditySweep || bearishLiquiditySweep || supportHold || resistanceReject)
                    ? "LIQUIDITY SWEEP / LEVEL REVERSAL" : "STRUCTURE BREAK / REVERSAL"))
            : "PULLBACK / CONTINUATION";
        return new Scan(result, 0,
            result + " · " + setup + " · rule conditions confirmed · no weighted score/probability · " +
            tickContext.summary +
            " · histogram " + signed(histogram) +
            " · vector " + signed(vector) + " · slope " + signed(slopeMomentum) +
            " · live momentum " + signed(momentum) + " · S/R touches " + supportTouches + "/" +
            resistanceTouches + " · " + binary.summary +
            " · QX market awareness " + awareness.summary +
            " · trend efficiency " + signed(binary.trendEfficiency) +
            " · volatility " + signed(binary.volatilityRatio) +
            " · " + micro.summary +
            (tickDerivedBars ? " · 10s candles aggregated from genuine QX ticks" : " · broker OHLC bars") +
            " · bull " + bullishBars + " / bear " + bearishBars);
    }

    /**
     * Compact binary-trading context over completed candles:
     * candle anatomy, engulfing/pin/doji/inside patterns, swing levels,
     * breakout versus failed-break reclaim, trend efficiency and volatility.
     * It is deliberately deterministic and bounded to the current 15-candle stream.
     */
    private static BinaryContext analyzeBinaryContext(List<Candle> bars, double atr) {
        BinaryContext out = new BinaryContext();
        int n = bars.size();
        if (n < 3) return out;
        Candle last = bars.get(n - 1);
        Candle prev = bars.get(n - 2);
        double range = safeRange(last);
        double body = Math.abs(last.close - last.open);
        double upper = last.high - Math.max(last.open, last.close);
        double lower = Math.min(last.open, last.close) - last.low;
        double closePos = clamp(((last.close - last.low) -
            (last.high - last.close)) / range, -1.0, 1.0);
        // Confirmed local swing levels; ignore the current candle when deriving
        // the prior range so a breakout cannot move its own reference level.
        double support = Double.POSITIVE_INFINITY;
        double resistance = Double.NEGATIVE_INFINITY;
        int start = Math.max(1, n - 9);
        for (int i = start; i < n - 1; i++) {
            Candle c = bars.get(i);
            Candle left = bars.get(i - 1);
            Candle right = bars.get(Math.min(n - 1, i + 1));
            if (c.low <= left.low && c.low <= right.low) support = Math.min(support, c.low);
            if (c.high >= left.high && c.high >= right.high) resistance = Math.max(resistance, c.high);
        }
        if (!Double.isFinite(support)) {
            support = Double.POSITIVE_INFINITY;
            for (int i = Math.max(0, n - 7); i < n - 1; i++)
                support = Math.min(support, bars.get(i).low);
        }
        if (!Double.isFinite(resistance)) {
            resistance = Double.NEGATIVE_INFINITY;
            for (int i = Math.max(0, n - 7); i < n - 1; i++)
                resistance = Math.max(resistance, bars.get(i).high);
        }
        out.support = support;
        out.resistance = resistance;
        boolean bullEngulf = last.close > last.open && prev.close < prev.open &&
            last.open <= prev.close && last.close >= prev.open &&
            body >= Math.abs(prev.close - prev.open) * 0.85;
        boolean bearEngulf = last.close < last.open && prev.close > prev.open &&
            last.open >= prev.close && last.close <= prev.open &&
            body >= Math.abs(prev.close - prev.open) * 0.85;
        // A pin bar in the middle of a range is not a reversal signal.
        // Require the wick to probe a prior swing level and close back through it.
        out.bullishPinBar = lower >= Math.max(body * 2.0, atr * 0.12) &&
            closePos >= 0.30 && body / range <= 0.38 &&
            Double.isFinite(support) && last.low <= support + atr * 0.18 &&
            last.close > support;
        out.bearishPinBar = upper >= Math.max(body * 2.0, atr * 0.12) &&
            closePos <= -0.30 && body / range <= 0.38 &&
            Double.isFinite(resistance) && last.high >= resistance - atr * 0.18 &&
            last.close < resistance;
        boolean doji = body / range <= 0.10;
        boolean inside = last.high <= prev.high && last.low >= prev.low;
        out.pattern = bullEngulf ? "BULL ENGULF" : bearEngulf ? "BEAR ENGULF" :
            out.bullishPinBar ? "BULL PIN" : out.bearishPinBar ? "BEAR PIN" :
            doji ? "DOJI" : inside ? "INSIDE BAR" :
            last.close > last.open ? "BULL BODY" : last.close < last.open ? "BEAR BODY" : "NEUTRAL";
        out.bullishPattern = bullEngulf || out.bullishPinBar;
        out.bearishPattern = bearEngulf || out.bearishPinBar;

        double tol = Math.max(atr * 0.10, Math.abs(last.close) * 1e-8);
        boolean nearResistance = resistance >= last.close && resistance - last.close <= atr * 0.18;
        boolean nearSupport = support <= last.close && last.close - support <= atr * 0.18;
        out.bullishBreakout = last.close > resistance + tol &&
            last.close > last.open && body >= atr * 0.25 && closePos >= 0.25;
        out.bearishBreakout = last.close < support - tol &&
            last.close < last.open && body >= atr * 0.25 && closePos <= -0.25;
        out.bearishFakeoutReject = last.high > resistance + tol &&
            last.close < resistance && upper >= Math.max(body * 0.65, atr * 0.10);
        out.bullishFakeoutReclaim = last.low < support - tol &&
            last.close > support && lower >= Math.max(body * 0.65, atr * 0.10);
        out.blocksCallContinuation = doji || (out.bearishPattern && !out.bullishBreakout) ||
            (nearResistance && !out.bullishBreakout && !out.bearishFakeoutReject);
        out.blocksPutContinuation = doji || (out.bullishPattern && !out.bearishBreakout) ||
            (nearSupport && !out.bearishBreakout && !out.bullishFakeoutReclaim);

        double path = 0.0;
        for (int i = 1; i < n; i++)
            path += Math.abs(bars.get(i).close - bars.get(i - 1).close);
        out.trendEfficiency = path <= 1e-12 ? 0.0 :
            clamp((last.close - bars.get(0).close) / path, -1.0, 1.0);
        double recentRange = 0.0, baseRange = 0.0;
        int recentCount = 0, baseCount = 0;
        for (int i = 0; i < n; i++) {
            double r = safeRange(bars.get(i));
            if (i >= n - 3) { recentRange += r; recentCount++; }
            else { baseRange += r; baseCount++; }
        }
        double recentAvg = recentCount == 0 ? 0 : recentRange / recentCount;
        double baseAvg = baseCount == 0 ? recentAvg : baseRange / baseCount;
        out.volatilityRatio = baseAvg <= 1e-12 ? 1.0 : recentAvg / baseAvg;
        out.confluenceBonus = 0.0;
        if ((out.bullishPattern && !out.blocksCallContinuation) ||
            (out.bearishPattern && !out.blocksPutContinuation)) out.confluenceBonus += 2.0;
        if (out.bullishBreakout || out.bearishBreakout ||
            out.bullishFakeoutReclaim || out.bearishFakeoutReject) out.confluenceBonus += 2.0;
        if (Math.abs(out.trendEfficiency) >= 0.45) out.confluenceBonus += 1.0;
        if (out.volatilityRatio >= 1.15 && out.volatilityRatio <= 2.8) out.confluenceBonus += 1.0;
        out.summary = out.pattern + " · support " + signed(support) +
            " · resistance " + signed(resistance) +
            (out.bullishBreakout ? " · BULL BREAKOUT" : "") +
            (out.bearishBreakout ? " · BEAR BREAKOUT" : "") +
            (out.bullishFakeoutReclaim ? " · BULL SWEEP RECLAIM" : "") +
            (out.bearishFakeoutReject ? " · BEAR SWEEP REJECT" : "");
        return out;
    }

    private static final class BinaryContext {
        String pattern = "N/A", summary = "binary context warming";
        double support = Double.NaN, resistance = Double.NaN;
        double trendEfficiency, volatilityRatio = 1.0, confluenceBonus;
        boolean bullishPattern, bearishPattern, bullishPinBar, bearishPinBar;
        boolean bullishBreakout, bearishBreakout, bullishFakeoutReclaim, bearishFakeoutReject;
        boolean blocksCallContinuation, blocksPutContinuation;
    }

    /**
     * Ten-second binary-expiry tape context. Uses only genuine QX quote events:
     * directional pressure, first/second-half acceleration, displacement and
     * path efficiency. No volume, spread, order-book depth or synthetic ticks
     * are fabricated when the broker feed does not provide them.
     */
    private MicroContext analyzeExpiryTape(String symbol, long nowMillis,
            double livePrice, double atr, long horizonMillis) {
        List<Tick> window = new ArrayList<>();
        for (int i = tape.size() - 1; i >= 0; i--) {
            Tick tick = tape.get(i);
            if (!tick.asset.equals(symbol)) continue;
            if (nowMillis - tick.timestamp > horizonMillis) break;
            if (tick.timestamp <= nowMillis) window.add(0, tick);
        }
        MicroContext out = new MicroContext();
        out.samples = window.size();
        if (window.size() < 2) {
            out.summary = "10s tape warming " + window.size() + " quotes";
            return out;
        }
        int up = 0, down = 0;
        double path = 0.0;
        int split = Math.max(1, window.size() / 2);
        int firstHalfUp = 0, firstHalfDown = 0, secondHalfUp = 0, secondHalfDown = 0;
        for (int i = 1; i < window.size(); i++) {
            Tick a = window.get(i - 1), b = window.get(i);
            // Derive direction from the observed price delta. The fourth QX
            // quote field is retained as metadata but its semantics are unverified.
            int d = direction(b.price - a.price);
            path += Math.abs(b.price - a.price);
            if (d > 0) { up++; if (i < split) firstHalfUp++; else secondHalfUp++; }
            else if (d < 0) { down++; if (i < split) firstHalfDown++; else secondHalfDown++; }
        }
        int directional = up + down;
        out.directionalPressure = directional == 0 ? 0.0 :
            clamp((double) (up - down) / directional, -1.0, 1.0);
        Tick first = window.get(0);
        Tick last = window.get(window.size() - 1);
        double scale = Math.max(atr, Math.max(Math.abs(livePrice) * 1e-10, 1e-12));
        out.displacementAtr = (last.price - first.price) / scale;
        double firstPressure = firstHalfUp + firstHalfDown == 0 ? 0.0 :
            (double) (firstHalfUp - firstHalfDown) / (firstHalfUp + firstHalfDown);
        double secondPressure = secondHalfUp + secondHalfDown == 0 ? 0.0 :
            (double) (secondHalfUp - secondHalfDown) / (secondHalfUp + secondHalfDown);
        out.acceleration = secondPressure - firstPressure;
        out.pathEfficiency = path <= 1e-12 ? 0.0 :
            clamp((last.price - first.price) / path, -1.0, 1.0);
        out.summary = (horizonMillis / 1000L) + "s tape n=" + out.samples +
            " · pressure " + signed(out.directionalPressure) +
            " · impulse/ATR " + signed(out.displacementAtr) +
            " · acceleration " + signed(out.acceleration) +
            " · efficiency " + signed(out.pathEfficiency);
        return out;
    }

    private static final class MicroContext {
        int samples;
        double directionalPressure, displacementAtr, acceleration, pathEfficiency;
        String summary = "10s tape unavailable";
    }

    /** Build closed 10-second OHLC candles from genuine QX quotes; no price is interpolated. */
    private List<Candle> buildTickBars(String symbol, long nowMillis, long bucketMillis) {
        Map<Long, Candle> grouped = new java.util.TreeMap<>();
        Map<Long, Integer> samplesPerBucket = new HashMap<>();
        for (Tick tick : tape) {
            if (!tick.asset.equals(symbol)) continue;
            long bucket = tick.timestamp / bucketMillis * bucketMillis;
            if (bucket + bucketMillis > nowMillis) continue;
            Candle bar = grouped.get(bucket);
            if (bar == null) grouped.put(bucket, new Candle(symbol, bucket, tick.price));
            else bar.update(tick.price);
            samplesPerBucket.put(bucket, samplesPerBucket.getOrDefault(bucket, 0) + 1);
        }
        List<Candle> result = new ArrayList<>(grouped.values());
        if (result.size() < 15) return new ArrayList<>();
        List<Candle> recent = new ArrayList<>(result.subList(result.size() - 15, result.size()));
        // One quote per bucket is not an OHLC candle: it has no observed range
        // and can silently replace better broker-supplied history. Require at
        // least two real quotes in every bucket and no large missing intervals.
        for (int i = 0; i < recent.size(); i++) {
            Candle bar = recent.get(i);
            if (samplesPerBucket.getOrDefault(bar.bucket, 0) < 2) return new ArrayList<>();
            if (i > 0 && bar.bucket - recent.get(i - 1).bucket > bucketMillis * 2)
                return new ArrayList<>();
        }
        return recent;
    }

    /** Multi-horizon quote pressure over the complete retained 900-tick tape. */
    private TickContext analyzeTickContext(String symbol) {
        List<Tick> values = new ArrayList<>();
        for (Tick tick : tape) if (tick.asset.equals(symbol)) values.add(tick);
        TickContext out = new TickContext();
        int n = values.size();
        out.samples = n;
        out.pressure12 = pressure(values, Math.max(0,n-12));
        out.pressure36 = pressure(values, Math.max(0,n-36));
        out.pressure90 = pressure(values, Math.max(0,n-90));
        out.pressure300 = pressure(values, Math.max(0,n-300));
        out.pressure900 = pressure(values, Math.max(0,n-900));
        int split = Math.max(2, n/2);
        // Do not infer acceleration from a single quote-to-quote move.
        // With fewer than four samples, the two halves are too small to
        // represent a meaningful change in directional pressure.
        out.acceleration = n >= 4
            ? pressure(values, split, n) - pressure(values, 0, split)
            : 0.0;

        // Measure every quote-to-quote move as price velocity (price units/second).
        // Normalize against the median absolute velocity in the retained tape so
        // symbols with different quote scales remain comparable. Median is robust
        // to isolated spikes; tanh bounds the contribution to [-1, 1].
        List<Double> absoluteVelocities = new ArrayList<>();
        double[] velocities = new double[Math.max(0, n - 1)];
        int velocityCount = 0;
        for (int i = 1; i < n; i++) {
            Tick a = values.get(i - 1), b = values.get(i);
            long elapsed = b.timestamp - a.timestamp;
            if (elapsed <= 0) continue;
            double velocity = (b.price - a.price) / (elapsed / 1000.0);
            if (!Double.isFinite(velocity)) continue;
            velocities[velocityCount++] = velocity;
            if (Math.abs(velocity) > 1e-15) absoluteVelocities.add(Math.abs(velocity));
        }
        double baseline = median(absoluteVelocities);
        if (baseline > 1e-15 && velocityCount > 0) {
            int recentStart = Math.max(0, velocityCount - 12);
            double recentVelocity = meanNormalizedVelocity(velocities, recentStart, velocityCount, baseline);
            // Do not label the initial warm-up window as acceleration: a separate
            // prior window of at least three intervals is required for comparison.
            double priorVelocity = recentStart >= 3
                ? meanNormalizedVelocity(velocities, Math.max(0, recentStart - 12), recentStart, baseline)
                : 0.0;
            out.velocity = recentVelocity;
            out.velocityAcceleration = recentStart >= 3
                ? clamp(recentVelocity - priorVelocity, -1.0, 1.0) : 0.0;
            out.velocitySamples = velocityCount;
        }
        lastTickVelocity = out.velocity;
        lastTickVelocityAcceleration = out.velocityAcceleration;
        out.summary = "tick pressure 12/36/90/300/900=" +
            signed(out.pressure12) + "/" + signed(out.pressure36) + "/" +
            signed(out.pressure90) + "/" + signed(out.pressure300) + "/" +
            signed(out.pressure900) + " · pressure acceleration " + signed(out.acceleration) +
            " · tick velocity " + signed(out.velocity) +
            " · velocity acceleration " + signed(out.velocityAcceleration) +
            " · velocity samples " + out.velocitySamples +
            " · raw formula outputs; no assigned factor weights" + " · n=" + n;
        return out;
    }

    private static double median(List<Double> values) {
        if (values.isEmpty()) return 0.0;
        List<Double> sorted = new ArrayList<>(values);
        java.util.Collections.sort(sorted);
        int mid = sorted.size() / 2;
        return sorted.size() % 2 == 0
            ? (sorted.get(mid - 1) + sorted.get(mid)) * 0.5
            : sorted.get(mid);
    }

    private static double meanNormalizedVelocity(double[] velocities, int start,
            int end, double baseline) {
        if (end <= start || baseline <= 1e-15) return 0.0;
        double total = 0.0;
        int count = 0;
        for (int i = Math.max(0, start); i < Math.min(end, velocities.length); i++) {
            total += Math.tanh(velocities[i] / (2.0 * baseline));
            count++;
        }
        return count == 0 ? 0.0 : clamp(total / count, -1.0, 1.0);
    }

    private static double pressure(List<Tick> values, int start) {
        return pressure(values, start, values.size());
    }
    private static double pressure(List<Tick> values, int start, int end) {
        int up=0, down=0;
        for (int i=Math.max(1,start); i<Math.min(end,values.size()); i++) {
            Tick current=values.get(i), previous=values.get(i-1);
            // Use price movement, not the undocumented broker enum.
            int d=direction(current.price-previous.price);
            if (d>0) up++; else if (d<0) down++;
        }
        int total=up+down;
        return total==0?0.0:clamp((double)(up-down)/total,-1.0,1.0);
    }

    private static final class TickContext {
        int samples;
        double pressure12, pressure36, pressure90, pressure300, pressure900, acceleration;
        double velocity, velocityAcceleration;
        int velocitySamples;
        String summary = "tick context warming";
    }

    private int recentTickCount(String symbol) {
        int count = 0;
        for (int i = tape.size() - 1; i >= 0 && count < 12; i--)
            if (tape.get(i).asset.equals(symbol)) count++;
        return count;
    }

    private double tickFlow(String symbol) {
        List<Tick> recent = new ArrayList<>();
        for (int i = tape.size() - 1; i >= 0 && recent.size() < 12; i--)
            if (tape.get(i).asset.equals(symbol)) recent.add(0, tape.get(i));
        if (recent.size() < 4) return 0;
        int up = 0, down = 0;
        for (int i = 1; i < recent.size(); i++) {
            Tick current = recent.get(i);
            int d = direction(current.price - recent.get(i - 1).price);
            if (d > 0) up++; else if (d < 0) down++;
        }
        int total = up + down;
        return total == 0 ? 0 : clamp((double) (up - down) / total, -1, 1);
    }

    private static double safeRange(Candle c) {
        return Math.max(c.high - c.low, Math.max(Math.abs(c.close) * 1e-10, 1e-12));
    }
    private static int direction(double value) { return value > 0 ? 1 : value < 0 ? -1 : 0; }
    private static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }
    private static String signed(double v) { return (v >= 0 ? "+" : "") + String.format(java.util.Locale.US, "%.2f", v); }

    public synchronized String getAsset() { return asset; }
    public synchronized String getSignal() { return signal; }
    public synchronized String getReason() { return reason; }
    public synchronized int getWins() { return wins; }
    public synchronized int getLosses() { return losses; }
    public synchronized int getTies() { return ties; }
    public synchronized int getSignalCount() { return signalCount; }
    public synchronized int getExpirySeconds() { return selectedExpirySeconds; }
    public synchronized double getPendingEntryPrice() { return pendingResults.isEmpty() ? Double.NaN : pendingResults.get(0).entry; }
    public synchronized long getPendingEntryAt() { return pendingResults.isEmpty() ? 0L : pendingResults.get(0).entryAt; }
    public synchronized int getTradeHistoryCount() { return tradeHistory.size(); }
    public synchronized JSONArray getTradeHistory() {
        JSONArray out = new JSONArray();
        for (TradeRecord record : tradeHistory) out.put(record.toJson());
        return out;
    }
    /** Restore locally persisted completed contracts after an app restart. */
    /** Restore lifetime counters separately so the compact ticker survives a capped history list. */
    public synchronized void restoreTradeTotals(int savedWins, int savedLosses, int savedTies) {
        wins = Math.max(wins, Math.max(0, savedWins));
        losses = Math.max(losses, Math.max(0, savedLosses));
        ties = Math.max(ties, Math.max(0, savedTies));
    }
    public synchronized void restoreTradeHistory(JSONArray saved) {
        tradeHistory.clear(); wins = 0; losses = 0; ties = 0;
        if (saved == null) return;
        int start = Math.max(0, saved.length() - MAX_TRADE_HISTORY);
        for (int i = start; i < saved.length(); i++) {
            JSONObject row = saved.optJSONObject(i);
            if (row == null) continue;
            String result = row.optString("result", "");
            if (!"WIN".equals(result) && !"LOSS".equals(result) && !"TIE".equals(result)) continue;
            TradeRecord record = new TradeRecord(row.optString("asset", ""), row.optString("direction", ""),
                row.optDouble("entryPrice", Double.NaN), row.optDouble("expiryPrice", Double.NaN),
                row.optLong("entryAt", 0L), row.optLong("scheduledExpiryAt", 0L),
                row.optLong("settledAt", 0L), row.optInt("expirySeconds", 0), result);
            if (!record.isValid()) continue;
            tradeHistory.add(record);
            if ("WIN".equals(result)) wins++; else if ("LOSS".equals(result)) losses++; else ties++;
        }
    }
    public synchronized JSONObject getLatestTrade() {
        return tradeHistory.isEmpty() ? new JSONObject() : tradeHistory.get(tradeHistory.size() - 1).toJson();
    }
    public synchronized long getPendingExpiryAt() { return pendingResults.isEmpty() ? 0L : pendingResults.get(0).expiresAt; }
    public synchronized int getPendingExpirySeconds() { return pendingResults.isEmpty() ? 0 : pendingResults.get(0).expirySeconds; }
    /** Changes the next signal's expiry; any currently open contract is immutable. */
    public synchronized boolean setExpirySeconds(int seconds) {
        if (seconds != 10 && seconds != 15 && seconds != 30 && seconds != 60) return false;
        selectedExpirySeconds = seconds;
        return true;
    }
    /** Legacy compatibility only; this rule-based engine does not calculate a confidence score. */
    public synchronized double getSignalEvidenceScore() { return 0.0; }
    public synchronized double getSignalProbability() { return 0.0; }
    public synchronized double getHistogram() { return lastHistogram; }
    public synchronized double getVector() { return lastVector; }
    public synchronized double getDisplacement() { return lastDisplacement; }
    /** Median-normalized quote velocity; bounded [-1,1], not a win probability. */
    public synchronized double getTickVelocity() { return lastTickVelocity; }
    /** Change in normalized quote velocity between recent and prior tick windows. */
    public synchronized double getTickVelocityAcceleration() { return lastTickVelocityAcceleration; }
    private synchronized int countPriceDirections(int wanted) {
        List<Tick> recent = new ArrayList<>();
        for (int i=tape.size()-1; i>=0 && recent.size()<13; i--)
            if (tape.get(i).asset.equals(asset)) recent.add(0,tape.get(i));
        int count=0;
        for(int i=1;i<recent.size();i++)
            if(direction(recent.get(i).price-recent.get(i-1).price)==wanted)count++;
        return count;
    }
    public synchronized int getDirectionalUpTicks() { return countPriceDirections(1); }
    public synchronized int getDirectionalDownTicks() { return countPriceDirections(-1); }
    public synchronized int getDirectionalNeutralTicks() { return countPriceDirections(0); }
    public synchronized int getBrokerDirectionTickCount() {
        return getDirectionalUpTicks() + getDirectionalDownTicks() + getDirectionalNeutralTicks();
    }
    /** Normalized pressure bars derived from the last eight real QX OHLC candles. */
    public synchronized JSONArray getHistogramBars() {
        JSONArray bars = new JSONArray();
        List<Candle> recent = new ArrayList<>();
        Long forming = liveBucketByAsset.get(asset);
        long brokerPeriod = brokerPeriodMillisByAsset.getOrDefault(asset, 10_000L);
        long formingBrokerBucket = forming == null ? Long.MIN_VALUE : forming / brokerPeriod * brokerPeriod;
        List<Candle> displayHistory = brokerHistoryByAsset.get(asset);
        boolean hasBrokerHistory = displayHistory != null && !displayHistory.isEmpty();
        if (!hasBrokerHistory) displayHistory = candles;
        for (int i = displayHistory.size() - 1; i >= 0 && recent.size() < 8; i--) {
            Candle candle = displayHistory.get(i);
            if (candle.asset.equals(asset) && (forming == null || candle.bucket != formingBrokerBucket))
                recent.add(0, candle);
        }
        if (recent.size() < 3 && !hasBrokerHistory) {
            recent.clear();
            recent.addAll(buildTickBars(asset, lastTimestamp, 10_000L));
        }
        for (Candle candle : recent) {
            double range = safeRange(candle);
            double body = clamp((candle.close - candle.open) / range, -1, 1);
            double closePosition = clamp(((candle.close - candle.low) -
                (candle.high - candle.close)) / range, -1, 1);
            try { bars.put(clamp(0.5 * (body + closePosition), -1, 1)); }
            catch (JSONException ignored) { /* Skip an invalid telemetry bar. */ }
        }
        return bars;
    }
    /** Number of completed broker-supplied candles; this can remain unchanged between history refreshes. */
    public synchronized int getBrokerHistoryCandleCount() {
        Long forming = liveBucketByAsset.get(asset);
        long brokerPeriod = brokerPeriodMillisByAsset.getOrDefault(asset, 10_000L);
        long formingBrokerBucket = forming == null ? Long.MIN_VALUE : forming / brokerPeriod * brokerPeriod;
        List<Candle> history = brokerHistoryByAsset.get(asset);
        if (history == null) return 0;
        int count = 0;
        for (Candle candle : history)
            if (forming == null || candle.bucket != formingBrokerBucket) count++;
        return count;
    }

    /** Count real, completed 10-second quote buckets containing at least two observed prices. */
    public synchronized int getLiveTickCandleCount() {
        final long bucketMillis = 10_000L;
        Map<Long, Integer> samples = new HashMap<>();
        long now = lastTimestampByAsset.getOrDefault(asset, lastTimestamp);
        for (Tick tick : tape) {
            if (!tick.asset.equals(asset)) continue;
            long bucket = tick.timestamp / bucketMillis * bucketMillis;
            if (bucket + bucketMillis > now) continue;
            samples.put(bucket, samples.getOrDefault(bucket, 0) + 1);
        }
        int count = 0;
        for (Integer n : samples.values()) if (n >= 2) count++;
        return Math.min(15, count);
    }

    /** Completed broker candles for the currently selected asset; excludes its live forming bucket. */
    public synchronized int getAssetCandleCount() {
        Long forming = liveBucketByAsset.get(asset);
        long brokerPeriod = brokerPeriodMillisByAsset.getOrDefault(asset, 10_000L);
        long formingBrokerBucket = forming == null ? Long.MIN_VALUE : forming / brokerPeriod * brokerPeriod;
        List<Candle> brokerHistory = brokerHistoryByAsset.get(asset);
        if (brokerHistory != null && !brokerHistory.isEmpty()) {
            int brokerCount = 0;
            for (Candle candle : brokerHistory)
                if (forming == null || candle.bucket != formingBrokerBucket) brokerCount++;
            return brokerCount;
        }
        int count = 0;
        for (Candle candle : candles)
            if (candle.asset.equals(asset) && (forming == null || candle.bucket != forming.longValue())) count++;
        return Math.max(count, buildTickBars(asset, lastTimestampByAsset.getOrDefault(asset, lastTimestamp), 10_000L).size());
    }
    public synchronized int getCandleCount() {
        int count=0; for (Candle candle : candles) if (candle.asset.equals(asset)) count++; return count;
    }
    public synchronized String getAssetSymbol() { return asset; }
    public synchronized long getLastTimestamp() { return lastTimestampByAsset.getOrDefault(asset, lastTimestamp); }
    public synchronized double getLastPrice() { return lastPrice; }
    private Candle displayCandle() {
        Candle c = lastCandle(asset);
        if (c != null) return c;
        List<Candle> bars = buildTickBars(asset, lastTimestampByAsset.getOrDefault(asset, lastTimestamp), 10_000L);
        return bars.isEmpty() ? null : bars.get(bars.size()-1);
    }
    public synchronized double getOpen() { Candle c = displayCandle(); return c == null ? Double.NaN : c.open; }
    public synchronized double getHigh() { Candle c = displayCandle(); return c == null ? Double.NaN : c.high; }
    public synchronized double getLow() { Candle c = displayCandle(); return c == null ? Double.NaN : c.low; }
    public synchronized double getClose() { Candle c = displayCandle(); return c == null ? Double.NaN : c.close; }

    static final class Candle {
        final String asset; final long bucket; final double open; double high, low, close;
        Candle(String a, long b, double p) { this(a, b, p, p, p, p); }
        Candle(String a, long b, double o, double h, double l, double c) {
            asset = a; bucket = b; open = o; high = h; low = l; close = c;
        }
        void update(double p) { high = Math.max(high, p); low = Math.min(low, p); close = p; }
    }
    private static final class FeedQuality {
        final long gaps, outOfOrder, duplicates, ageMs, accepted;
        final double jitterMs;
        FeedQuality(long g, long o, long d, double j, long a, long n) {
            gaps=Math.max(0,g); outOfOrder=Math.max(0,o); duplicates=Math.max(0,d);
            jitterMs=Double.isFinite(j)?Math.max(0,j):0; ageMs=Math.max(0,a); accepted=Math.max(0,n);
        }
    }

    private static final class Tick {
        final String asset; final double price; final long timestamp;
        Tick(String a, double p, long t) { asset = a; price = p; timestamp = t; }
    }
    private static final class Pending {
        final String asset, signal; final double entry; final long entryAt, expiresAt; final int expirySeconds;
        Pending(String a, String s, double e, long entryTime, long expiryTime, int expiry) {
            asset = a; signal = s; entry = e; entryAt = entryTime; expiresAt = expiryTime; expirySeconds = expiry;
        }
    }
    private static final class TradeRecord {
        final String asset, direction, result;
        final double entryPrice, expiryPrice;
        final long entryAt, scheduledExpiryAt, settledAt;
        final int expirySeconds;
        TradeRecord(String a, String d, double entry, double exit, long entered, long due,
                long settled, int expiry, String outcome) {
            asset=a; direction=d; entryPrice=entry; expiryPrice=exit; entryAt=entered;
            scheduledExpiryAt=due; settledAt=settled; expirySeconds=expiry; result=outcome;
        }
        boolean isValid() {
            return asset != null && !asset.isEmpty() && ("CALL".equals(direction) || "PUT".equals(direction)) &&
                Double.isFinite(entryPrice) && entryPrice > 0 && Double.isFinite(expiryPrice) && expiryPrice > 0 &&
                entryAt > 0 && scheduledExpiryAt >= entryAt && settledAt >= scheduledExpiryAt &&
                (expirySeconds == 10 || expirySeconds == 15 || expirySeconds == 30 || expirySeconds == 60);
        }
        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("asset", asset); o.put("direction", direction);
                o.put("entryPrice", entryPrice); o.put("expiryPrice", expiryPrice);
                o.put("entryAt", entryAt); o.put("scheduledExpiryAt", scheduledExpiryAt);
                o.put("settledAt", settledAt); o.put("expirySeconds", expirySeconds); o.put("result", result);
            } catch (JSONException ignored) {}
            return o;
        }
    }
    private static final class Scan {
        final String signal, reason; final double probability;
        Scan(String s, double p, String r) { signal = s; probability = p; reason = r; }
    }
}