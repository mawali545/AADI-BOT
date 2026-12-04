package com.dr.candletracker;

import android.app.Activity;
import android.os.Bundle;
import android.os.Build;
import android.os.SystemClock;
import android.graphics.Color;
import android.net.Uri;
import android.net.http.SslError;
import android.view.Gravity;
import android.view.WindowManager;
import android.webkit.*;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebViewCompat.WebMessageListener;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;
import org.json.JSONArray;

public final class MainActivity extends Activity {
    private WebView web;
    private String trackerScript = "";
    private volatile SecureBridgeCrypto crypto;
    private volatile boolean secureBridgeReady = false;
    private volatile boolean cryptoHandshakeVerified = false;
    private volatile boolean qxDataConfirmed = false;
    private volatile String qxLoginState = "NOT VERIFIED";
    private volatile long qxLoginAt = 0;
    private volatile boolean pageReady = false;
    private volatile boolean documentStartScriptInstalled = false;
    private long tickCount = 0, lastTickAt = 0, lastTickReceivedAt = 0;
    private String currentAsset = "WAITING FOR MARKET";
    private String currentFingerprint = "";
    private int currentFrameBytes = 0;
    private double lastPrice = Double.NaN;
    private final SignalEngine signalEngine = new SignalEngine();
    private String persistedTradeHistoryJson = "[]";
    private final MarketScanner marketScanner = new MarketScanner();
    private volatile JSONObject signalScannerSnapshot = new JSONObject();
    private final FeedIntegrityMonitor feedMonitor = new FeedIntegrityMonitor();
    private final android.os.Handler tickHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final java.util.Map<String, java.util.TreeMap<Long, QueuedTick>> pendingTickQueues = new java.util.HashMap<>();
    private final java.util.Map<String, Runnable> pendingTickFlushes = new java.util.HashMap<>();
    private final java.util.Map<String, Long> lastProcessedArrivalByAsset = new java.util.HashMap<>();
    // QX quote frames can arrive out of timestamp order across the socket event queue.
    // Use a short reorder window to absorb minor socket scheduling jitter without
    // adding a full second of avoidable latency to 10-second signal entries.
    // Frames remain sorted by the broker timestamp inside this window.
    private static final long TICK_REORDER_WINDOW_MS = 120L;
    private static final int MAX_PENDING_TICKS_PER_ASSET = 64;
    private volatile double qxHeartbeatSendMs = Double.NaN, qxHttpResponseMs = Double.NaN;
    private volatile long qxHeartbeatWallAt = 0, qxHttpWallAt = 0;
    private final ExecutorService cryptoExecutor = Executors.newSingleThreadExecutor();

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        try {
            android.content.SharedPreferences tradePrefs = getSharedPreferences("dr_trade_history", MODE_PRIVATE);
            String saved = tradePrefs.getString("records", "[]");
            signalEngine.restoreTradeHistory(new JSONArray(saved));
            // Keep completed trade records for reference, but reset the visible
            // W/L/T ticker for this fresh app session.
            signalEngine.resetSessionTradeTotals();
            persistedTradeHistoryJson = signalEngine.getTradeHistory().toString();
            persistTradeHistoryIfChanged();
        } catch (Exception ignored) { persistedTradeHistoryJson = signalEngine.getTradeHistory().toString(); }
        getWindow().setStatusBarColor(Color.rgb(3, 12, 8));
        getWindow().setNavigationBarColor(Color.rgb(3, 12, 8));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        try {
            showStartup();
            loadTrackerScript();
            createWebView();
            setContentView(web, new FrameLayout.LayoutParams(-1, -1));
            web.loadUrl("https://market-qx.trade/en/trade");
            initializeCryptoOffMainThread();
        } catch (Throwable error) {
            showFatal("Startup error", error);
        }
    }

    @Override protected void onPause() {
        // Flush completed WIN/LOSS/TIE records before the WebView is paused or refreshed.
        persistTradeHistoryIfChanged();
        super.onPause();
    }

    private void showStartup() {
        TextView v = new TextView(this);
        v.setText("DR CANDLE TRACKER\\n\\nStarting secure Market-QX connection…");
        v.setTextColor(Color.rgb(150, 255, 185));
        v.setTextSize(16);
        v.setGravity(Gravity.CENTER);
        v.setBackgroundColor(Color.rgb(3, 12, 8));
        setContentView(v, new FrameLayout.LayoutParams(-1, -1));
    }

    private void loadTrackerScript() {
        try (InputStream in = getAssets().open("dr-tracker.js");
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            trackerScript = new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            trackerScript = "";
        }
    }

    private void createWebView() {
        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(3, 12, 8));
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP)
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try { settings.setSafeBrowsingEnabled(true); } catch (Throwable ignored) {}
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            try {
                WebViewCompat.addWebMessageListener(web, "DRSecure",
                    Collections.singleton("https://market-qx.trade"),
                    new WebMessageListener() {
                        @Override public void onPostMessage(WebView view, WebMessageCompat message,
                                Uri origin, boolean mainFrame, JavaScriptReplyProxy reply) {
                            SecureBridgeCrypto active = crypto;
                            if (!mainFrame || origin == null ||
                                !"https".equals(origin.getScheme()) ||
                                !"market-qx.trade".equals(origin.getHost()) ||
                                active == null || message == null) return;
                            try {
                                JSONObject tick = new JSONObject(active.decryptEnvelope(message.getData()));
                                String type = tick.optString("type", "tick");
                                if ("crypto_probe".equals(type)) {
                                    cryptoHandshakeVerified = "RSA-OAEP-256/AES-256-GCM".equals(tick.optString("suite", ""));
                                    runOnUiThread(() -> {
                                        if (web != null) web.evaluateJavascript(
                                            "window.DRUpdate && window.DRUpdate(" + snapshot().toString() + ")", null);
                                    });
                                    return;
                                }
                                if ("settings".equals(type)) {
                                    int expirySeconds = tick.optInt("expirySeconds", 0);
                                    if (!signalEngine.setExpirySeconds(expirySeconds)) return;
                                    runOnUiThread(() -> {
                                        if (web != null) web.evaluateJavascript(
                                            "window.DRUpdate && window.DRUpdate(" + snapshot().toString() + ")", null);
                                    });
                                    return;
                                }
                                if ("telemetry".equals(type)) {
                                    String loginState = tick.optString("qxLoginState", "");
                                    long loginAt = tick.optLong("qxLoginAt", 0);
                                    if (("VERIFIED".equals(loginState) || "LOGIN REQUIRED".equals(loginState) || "NOT VERIFIED".equals(loginState)) && loginAt > 0) {
                                        qxLoginState = loginState;
                                        qxLoginAt = loginAt;
                                    }
                                    double heartbeatMs = tick.optDouble("heartbeatSendMs", Double.NaN);
                                    long heartbeatAt = tick.optLong("heartbeatAt", 0);
                                    double httpMs = tick.optDouble("httpResponseMs", Double.NaN);
                                    long httpAt = tick.optLong("httpResponseAt", 0);
                                    if (Double.isFinite(heartbeatMs) && heartbeatMs >= 0 && heartbeatMs < 60000 && heartbeatAt > 0) {
                                        qxHeartbeatSendMs = heartbeatMs;
                                        qxHeartbeatWallAt = heartbeatAt;
                                    }
                                    if (Double.isFinite(httpMs) && httpMs >= 0 && httpMs < 60000 && httpAt > 0) {
                                        qxHttpResponseMs = httpMs;
                                        qxHttpWallAt = httpAt;
                                    }
                                    runOnUiThread(() -> {
                                        if (web != null) web.evaluateJavascript(
                                            "window.DRUpdate && window.DRUpdate(" + snapshot().toString() + ")", null);
                                    });
                                    return;
                                }
                                String source = tick.optString("source", "");
                                final double heartbeatMs = tick.optDouble("heartbeatSendMs", Double.NaN);
                                final long heartbeatAt = tick.optLong("heartbeatAt", 0);
                                final double httpMs = tick.optDouble("httpResponseMs", Double.NaN);
                                final long httpAt = tick.optLong("httpResponseAt", 0);
                                String asset = tick.optString("asset", "");
                                String fingerprint = tick.optString("frameFingerprint", "");
                                int frameBytes = tick.optInt("frameBytes", 0);
                                long period = tick.optLong("period", 10);
                                if (!asset.matches("[A-Za-z0-9_./-]{3,32}") ||
                                    !fingerprint.matches("(?i)[a-f0-9]{64}") ||
                                    frameBytes < 1 || frameBytes > 1048576 || period < 1 || period > 86400) return;
                                final String frameHash = fingerprint.toLowerCase(java.util.Locale.ROOT);
                                final int observedFrameBytes = frameBytes;
                                if ("history".equals(type)) {
                                    if (!("history/list/v2".equals(source) || "history/load".equals(source) ||
                                        "chart_notification/get".equals(source) || "loadHistoryPeriod".equals(source))) return;
                                    org.json.JSONArray candles = tick.optJSONArray("candles");
                                    if (candles == null || candles.length() == 0) return;
                                    runOnUiThread(() -> {
                                        if (!feedMonitor.recordHistory(asset, period, candles)) return;
                                        qxDataConfirmed = true;
                                        signalEngine.acceptHistory(asset, period, candles);
                                        // Keep the market-awareness panel aligned with the
                                        // engine's active contract asset while another pair
                                        // may still be streaming in the background.
                                        if (asset.equals(signalEngine.getAssetSymbol())) {
                                            if (!asset.equals(currentAsset)) {
                                                // Never display the previous pair's last quote under
                                                // a newly selected instrument while its first tick loads.
                                                lastPrice = Double.NaN;
                                                lastTickAt = 0;
                                                lastTickReceivedAt = 0;
                                            }
                                            currentAsset = asset;
                                            currentFingerprint = frameHash; currentFrameBytes = observedFrameBytes;
                                            marketScanner.acceptHistory(asset, candles);
                                            signalScannerSnapshot = marketScanner.snapshot();
                                        }
                                        if (web != null) web.evaluateJavascript(
                                            "window.DRUpdate && window.DRUpdate(" + snapshot().toString() + ")", null);
                                    });
                                    return;
                                }
                                double price = tick.optDouble("price", Double.NaN);
                                long stamp = tick.optLong("timestamp", 0);
                                Object rawDirection = tick.opt("tickDirection");
                                Integer brokerDirection = null;
                                if (rawDirection instanceof Number) {
                                    int d = ((Number) rawDirection).intValue();
                                    if (d >= -1 && d <= 1) brokerDirection = d;
                                }
                                final Integer tickDirection = brokerDirection;
                                if (!"tick".equals(type) || !source.matches("(?i).*(quote|tick|price|candle|market|instrument).*") ||
                                    !Double.isFinite(price) || price <= 0 || price >= 1e12 || stamp <= 0) return;
                                final long tickTime = stamp;
                                final long nativeArrivalElapsed = SystemClock.elapsedRealtime();
                                if (tickTime > System.currentTimeMillis() + 5000L) return;
                                runOnUiThread(() -> queueLiveTick(asset, price, tickTime, period,
                                    tickDirection, nativeArrivalElapsed, frameHash, observedFrameBytes,
                                    heartbeatMs, heartbeatAt, httpMs, httpAt));
                            } catch (Exception ignored) {
                                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                                    "Secure market message rejected.", Toast.LENGTH_SHORT).show());
                            }
                        }
                    });
                secureBridgeReady = true;
            } catch (Throwable listenerError) {
                secureBridgeReady = false;
            }
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) && !trackerScript.isEmpty()) {
            try {
                WebViewCompat.addDocumentStartJavaScript(web, trackerScript,
                    Collections.singleton("https://market-qx.trade"));
                documentStartScriptInstalled = true;
            } catch (Throwable ignored) {
                documentStartScriptInstalled = false;
            }
        }

        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                // A manual page refresh starts a fresh visible ticker session.
                // Keep saved trade history and any open contract; reset only W/L/T totals.
                if (pageReady && url != null && url.startsWith("https://market-qx.trade/")) {
                    signalEngine.resetSessionTradeTotals();
                    persistTradeHistoryIfChanged();
                }
                pageReady = false;
            }
            @Override public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageReady = true;
                // On WebViews without DOCUMENT_START_SCRIPT, the fallback injection is
                // asynchronous. Publishing the key immediately used to race the script:
                // DRSetPublicKey was still undefined, so the local bridge stayed pending
                // forever. Publish only after the tracker script has actually executed.
                if (!documentStartScriptInstalled && !trackerScript.isEmpty()) {
                    view.evaluateJavascript(trackerScript, value -> publishNativeKeyWithRetry(8));
                } else {
                    publishNativeKeyWithRetry(8);
                }
                view.evaluateJavascript("window.DRUpdate && window.DRUpdate(" + snapshot().toString() + ")", null);
            }
            @Override public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.cancel();
                Toast.makeText(MainActivity.this, "TLS validation failed. Secure connection blocked.", Toast.LENGTH_LONG).show();
            }
            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (view != null) view.destroy();
                web = null;
                showFatal("Market chart stopped", new RuntimeException("Android WebView renderer exited. Tap RESTART to reopen."));
                return true;
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) return false;
                String host = request.getUrl().getHost();
                return host == null || !(host.equals("market-qx.trade") || host.endsWith(".market-qx.trade"));
            }
        });
    }

    private void queueLiveTick(String asset, double price, long timestamp, long period,
            Integer direction, long arrivalElapsed, String fingerprint, int frameBytes,
            double heartbeatMs, long heartbeatAt, double httpMs, long httpAt) {
        java.util.TreeMap<Long, QueuedTick> queue = pendingTickQueues.get(asset);
        if (queue == null) { queue = new java.util.TreeMap<>(); pendingTickQueues.put(asset, queue); }
        // Keep one quote per broker timestamp; repeated timestamps are not new price events.
        if (queue.containsKey(timestamp)) return;
        queue.put(timestamp, new QueuedTick(price, timestamp, period, direction, arrivalElapsed,
            fingerprint, frameBytes, heartbeatMs, heartbeatAt, httpMs, httpAt));
        if (queue.size() >= MAX_PENDING_TICKS_PER_ASSET) {
            Runnable task = pendingTickFlushes.remove(asset);
            if (task != null) tickHandler.removeCallbacks(task);
            flushQueuedTicks(asset);
            return;
        }
        if (!pendingTickFlushes.containsKey(asset)) {
            Runnable task = () -> {
                pendingTickFlushes.remove(asset);
                flushQueuedTicks(asset);
            };
            pendingTickFlushes.put(asset, task);
            tickHandler.postDelayed(task, TICK_REORDER_WINDOW_MS);
        }
    }

    private void flushQueuedTicks(String asset) {
        java.util.TreeMap<Long, QueuedTick> queue = pendingTickQueues.get(asset);
        if (queue == null || queue.isEmpty()) return;
        java.util.List<QueuedTick> ordered = new java.util.ArrayList<>(queue.values());
        queue.clear();
        for (QueuedTick item : ordered) {
            long previousArrival = lastProcessedArrivalByAsset.containsKey(asset)
                ? lastProcessedArrivalByAsset.get(asset) : 0L;
            long orderedArrival = Math.max(item.arrivalElapsed, previousArrival + 1L);
            if (!feedMonitor.recordTick(asset, item.timestamp, orderedArrival, item.period)) continue;
            lastProcessedArrivalByAsset.put(asset, orderedArrival);
            JSONObject feedQuality = feedMonitor.snapshot(asset, SystemClock.elapsedRealtime());
            signalEngine.setFeedQuality(asset,
                feedQuality.optLong("tickGapCount", 0),
                feedQuality.optLong("outOfOrderCount", 0),
                feedQuality.optLong("duplicateTimestampCount", 0),
                feedQuality.optDouble("tickJitterMs", 0.0),
                feedQuality.optLong("nativeArrivalMs", 0),
                feedQuality.optLong("nativeAcceptedTicks", 0));
            qxDataConfirmed = true;
            tickCount++;
            signalEngine.acceptTick(asset, item.price, item.timestamp, item.period, item.direction);
            // Only the engine's active pair may update the visible market price,
            // feed age, fingerprint, and independent market-awareness scanner.
            if (asset.equals(signalEngine.getAssetSymbol())) {
                currentAsset = asset;
                lastPrice = item.price;
                lastTickAt = item.timestamp;
                lastTickReceivedAt = System.currentTimeMillis();
                if (Double.isFinite(item.heartbeatMs) && item.heartbeatMs >= 0 && item.heartbeatMs < 60000) {
                    qxHeartbeatSendMs = item.heartbeatMs; qxHeartbeatWallAt = item.heartbeatAt;
                }
                if (Double.isFinite(item.httpMs) && item.httpMs >= 0 && item.httpMs < 60000) {
                    qxHttpResponseMs = item.httpMs; qxHttpWallAt = item.httpAt;
                }
                currentFingerprint = item.fingerprint; currentFrameBytes = item.frameBytes;
                marketScanner.acceptTick(asset, item.price, item.timestamp);
                signalScannerSnapshot = marketScanner.snapshot();
            }
            persistTradeHistoryIfChanged();
        }
        if (web != null) web.evaluateJavascript(
            "window.DRUpdate && window.DRUpdate(" + snapshot().toString() + ")", null);
    }

    private void persistTradeHistoryIfChanged() {
        String records = signalEngine.getTradeHistory().toString();
        android.content.SharedPreferences prefs = getSharedPreferences("dr_trade_history", MODE_PRIVATE);
        boolean totalsMatch = prefs.getInt("wins", -1) == signalEngine.getWins() &&
            prefs.getInt("losses", -1) == signalEngine.getLosses() &&
            prefs.getInt("ties", -1) == signalEngine.getTies();
        if (records.equals(persistedTradeHistoryJson) && totalsMatch) return;
        // Completed contracts are rare writes. Commit synchronously so a rapid
        // app/WebView refresh cannot interrupt an outstanding async preference write.
        // On failure, retain the old marker so the next tick/pause retries.
        boolean saved = getSharedPreferences("dr_trade_history", MODE_PRIVATE)
            .edit()
            .putString("records", records)
            .putInt("wins", signalEngine.getWins())
            .putInt("losses", signalEngine.getLosses())
            .putInt("ties", signalEngine.getTies())
            .commit();
        if (saved) persistedTradeHistoryJson = records;
    }

    private static final class QueuedTick {
        final double price, heartbeatMs, httpMs;
        final long timestamp, period, arrivalElapsed, heartbeatAt, httpAt;
        final Integer direction;
        final String fingerprint;
        final int frameBytes;
        QueuedTick(double p, long t, long periodSeconds, Integer d, long arrival,
                String fp, int bytes, double heartbeat, long heartbeatTime, double http, long httpTime) {
            price=p; timestamp=t; period=periodSeconds; direction=d; arrivalElapsed=arrival;
            fingerprint=fp; frameBytes=bytes; heartbeatMs=heartbeat; heartbeatAt=heartbeatTime;
            httpMs=http; httpAt=httpTime;
        }
    }

    private void initializeCryptoOffMainThread() {
        cryptoExecutor.execute(() -> {
            try {
                SecureBridgeCrypto generated = new SecureBridgeCrypto(AndroidKeyStoreRsaKeyStore.loadOrCreate(MainActivity.this));
                crypto = generated;
                // Crypto may finish after onPageFinished while the document-start
                // tracker is still becoming available. Never publish only once: wait
                // for DRSetPublicKey to exist, then send the key and verify the probe.
                runOnUiThread(() -> publishNativeKeyWithRetry(30));
            } catch (Throwable e) {
                runOnUiThread(() -> Toast.makeText(this,
                    "Secure key initialization failed. Live feed remains locked.", Toast.LENGTH_LONG).show());
            }
        });
    }

    private void publishNativeKeyWithRetry(int attemptsRemaining) {
        WebView current = web;
        if (!pageReady || current == null || crypto == null || !secureBridgeReady) return;
        // Check that the injected page script has defined its crypto entry point.
        current.evaluateJavascript("(typeof window.DRSetPublicKey === 'function') ? 'ready' : 'missing'", value -> {
            if (web != current || current == null) return;
            if (value != null && value.contains("ready")) {
                publishNativeKey();
            } else if (attemptsRemaining > 0) {
                tickHandler.postDelayed(() -> publishNativeKeyWithRetry(attemptsRemaining - 1), 350L);
            }
        });
    }

    private void publishNativeKey() {
        WebView current = web;
        SecureBridgeCrypto active = crypto;
        if (!pageReady || current == null || active == null || !secureBridgeReady) return;
        try {
            String key = JSONObject.quote(active.publicKeyBase64());
            current.evaluateJavascript("window.DRSetPublicKey && window.DRSetPublicKey(" + key + ")", null);
        } catch (Throwable ignored) {}
    }

    private JSONObject snapshot() {
        JSONObject o = new JSONObject();
        try {
            o.put("ticks", tickCount); o.put("asset", currentAsset);
            o.put("price", Double.isFinite(lastPrice) ? lastPrice : JSONObject.NULL);
            o.put("lastTickAt", lastTickAt);
            o.put("lastTickReceivedAt", lastTickReceivedAt);
            o.put("connected", lastTickReceivedAt > 0 && System.currentTimeMillis() - lastTickReceivedAt < 8000);
            o.put("qxHeartbeatSendMs", Double.isFinite(qxHeartbeatSendMs) ? qxHeartbeatSendMs : JSONObject.NULL);
            o.put("qxHeartbeatAt", qxHeartbeatWallAt);
            o.put("qxHttpResponseMs", Double.isFinite(qxHttpResponseMs) ? qxHttpResponseMs : JSONObject.NULL);
            o.put("qxHttpResponseAt", qxHttpWallAt);
            o.put("qxLoginState", qxLoginState);
            o.put("qxLoginAt", qxLoginAt);
            JSONObject feed = feedMonitor.snapshot(currentAsset, SystemClock.elapsedRealtime());
            java.util.Iterator<String> feedKeys = feed.keys();
            while (feedKeys.hasNext()) { String key = feedKeys.next(); o.put(key, feed.opt(key)); }
            o.put("secureBridge", cryptoHandshakeVerified);
            o.put("qxDataConfirmed", qxDataConfirmed);
            o.put("secureBridgeAvailable", secureBridgeReady && crypto != null);
            o.put("fingerprint", currentFingerprint);
            o.put("frameBytes", currentFrameBytes);
            o.put("signal", signalEngine.getSignal());
            o.put("expirySeconds", signalEngine.getExpirySeconds());
            o.put("pendingExpiryAt", signalEngine.getPendingExpiryAt());
            o.put("pendingExpirySeconds", signalEngine.getPendingExpirySeconds());
            o.put("pendingEntryPrice", Double.isFinite(signalEngine.getPendingEntryPrice()) ? signalEngine.getPendingEntryPrice() : JSONObject.NULL);
            o.put("pendingEntryAt", signalEngine.getPendingEntryAt());
            o.put("latestTrade", signalEngine.getLatestTrade());
            o.put("tradeHistory", signalEngine.getTradeHistory());
            o.put("scanner", marketScanner.snapshot());
            o.put("signalScanner", new JSONObject(signalScannerSnapshot.toString()));
            o.put("qxDirectionalUpTicks", signalEngine.getDirectionalUpTicks());
            o.put("qxDirectionalDownTicks", signalEngine.getDirectionalDownTicks());
            o.put("qxDirectionalNeutralTicks", signalEngine.getDirectionalNeutralTicks());
            o.put("qxDirectionalTicks", signalEngine.getBrokerDirectionTickCount());
            o.put("signalCount", signalEngine.getSignalCount());
            o.put("signalProbability", signalEngine.getSignalProbability());
            o.put("signalEvidenceScore", signalEngine.getSignalEvidenceScore());
            o.put("histogram", signalEngine.getHistogram());
            o.put("vector", signalEngine.getVector());
            o.put("displacement", signalEngine.getDisplacement());
            o.put("histogramBars", signalEngine.getHistogramBars());
            o.put("signalReason", signalEngine.getReason());
            o.put("wins", signalEngine.getWins());
            o.put("losses", signalEngine.getLosses());
            o.put("ties", signalEngine.getTies());
            o.put("candleCount", signalEngine.getCandleCount());
            o.put("assetCandleCount", signalEngine.getAssetCandleCount());
            o.put("brokerHistoryCandleCount", signalEngine.getBrokerHistoryCandleCount());
            o.put("liveTickCandleCount", signalEngine.getLiveTickCandleCount());
            o.put("open", Double.isFinite(signalEngine.getOpen()) ? signalEngine.getOpen() : JSONObject.NULL);
            o.put("high", Double.isFinite(signalEngine.getHigh()) ? signalEngine.getHigh() : JSONObject.NULL);
            o.put("low", Double.isFinite(signalEngine.getLow()) ? signalEngine.getLow() : JSONObject.NULL);
            o.put("close", Double.isFinite(signalEngine.getClose()) ? signalEngine.getClose() : JSONObject.NULL);
        } catch (Exception ignored) {}
        return o;
    }

    private void showFatal(String heading, Throwable error) {
        String detail = error == null ? "Unknown startup failure" :
            error.getClass().getSimpleName() + ": " + String.valueOf(error.getMessage());
        TextView v = new TextView(this);
        v.setText("DR CANDLE TRACKER\\n\\n" + heading + "\\n\\n" + detail +
            "\\n\\nThe app protected the startup screen instead of closing.\\nTap to restart.");
        v.setTextColor(Color.rgb(160, 255, 190));
        v.setTextSize(14);
        v.setGravity(Gravity.CENTER);
        v.setPadding(28, 28, 28, 28);
        v.setBackgroundColor(Color.rgb(3, 12, 8));
        v.setOnClickListener(x -> recreate());
        setContentView(v, new FrameLayout.LayoutParams(-1, -1));
    }

    @Override public void onBackPressed() {
        if (web != null) web.evaluateJavascript("window.DRBack && window.DRBack()", null);
        else super.onBackPressed();
    }
    @Override protected void onDestroy() {
        persistTradeHistoryIfChanged();
        if (web != null) { web.destroy(); web = null; }
        cryptoExecutor.shutdownNow();
        super.onDestroy();
    }
}