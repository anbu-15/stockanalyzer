package in.livetrade.marketdata;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import in.livetrade.holdings.HoldingEntity;
import in.livetrade.holdings.HoldingRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;

@Component
public class YahooFinanceMarketDataProvider implements MarketDataProvider {
    private static final Logger log = LoggerFactory.getLogger(YahooFinanceMarketDataProvider.class);
    private static final Pattern VALID_SYMBOL = Pattern.compile("^[A-Z0-9][A-Z0-9.&-]{0,19}$");
    private static final int QUOTE_BATCH_SIZE = 50;
    private static final int SPARK_BATCH_SIZE = 20;
    private static final Duration UNIVERSE_TTL = Duration.ofHours(12);
    private static final Duration CRUMB_TTL = Duration.ofMinutes(30);
    private static final Duration FUNDAMENTALS_TTL = Duration.ofHours(6);
    private static final String USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private final HttpClient httpClient;
    private final CookieManager cookieManager;
    private final ObjectMapper objectMapper;
    private final FundamentalsEvaluator evaluator;
    private final HoldingRepository holdingRepository;
    private final ScreenerFallbackClient screenerClient;
    private final String yahooBaseUrl;
    private final String nseUniverseUrl;
    private final int concurrency;

    private final Map<String, StockMeta> universeBySymbol = new ConcurrentHashMap<>();
    private volatile List<StockMeta> orderedUniverse = List.of();
    private volatile Instant universeLoadedAt = Instant.EPOCH;

    private final Map<String, MarketTick> lastKnown = new ConcurrentHashMap<>();
    private final Map<String, Instant> fundamentalsFetchedAt = new ConcurrentHashMap<>();
    private final Map<String, StockEvaluation> evaluationsBySymbol = new ConcurrentHashMap<>();

    private volatile Map<String, Double> peerMedianPe = Map.of();
    private volatile Map<String, Integer> peerCounts = Map.of();
    private volatile Double marketMedianPe = null;

    private volatile String crumb;
    private volatile Instant crumbLoadedAt = Instant.EPOCH;
    private volatile boolean crumbBlocked = false;
    private volatile String lastError;

    public YahooFinanceMarketDataProvider(
        ObjectMapper objectMapper,
        FundamentalsEvaluator evaluator,
        HoldingRepository holdingRepository,
        ScreenerFallbackClient screenerClient,
        @Value("${market-data.yahoo-base-url:https://query1.finance.yahoo.com}") String yahooBaseUrl,
        @Value("${market-data.nse-universe-url:https://nsearchives.nseindia.com/content/equities/EQUITY_L.csv}") String nseUniverseUrl,
        @Value("${market-data.batch-concurrency:4}") int concurrency
    ) {
        this.objectMapper = objectMapper;
        this.evaluator = evaluator;
        this.holdingRepository = holdingRepository;
        this.screenerClient = screenerClient;
        this.yahooBaseUrl = yahooBaseUrl.endsWith("/") ? yahooBaseUrl.substring(0, yahooBaseUrl.length() - 1) : yahooBaseUrl;
        this.nseUniverseUrl = nseUniverseUrl;
        this.concurrency = Math.max(1, Math.min(concurrency, 6));
        this.cookieManager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        this.httpClient = HttpClient.newBuilder()
            .cookieHandler(this.cookieManager)
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    }

    @Override
    public int refreshAll(Consumer<List<MarketTick>> batchConsumer) {
        ensureUniverseLoaded();
        List<StockMeta> stocks = mergeHoldingsIntoUniverse(orderedUniverse);
        if (stocks.isEmpty()) {
            this.lastError = "NSE equity universe could not be loaded.";
            return 0;
        }

        ensureCrumb(false);
        boolean v7Allowed = (crumb != null && !crumb.isBlank());
        if (v7Allowed && !stocks.isEmpty()) {
            try {
                List<MarketTick> probe = fetchV7QuoteBatch(stocks.subList(0, Math.min(QUOTE_BATCH_SIZE, stocks.size())));
                if (!probe.isEmpty()) {
                    List<MarketTick> evaluatedProbe = new ArrayList<>(probe.size());
                    for (MarketTick raw : probe) {
                        evaluatedProbe.add(evaluateAndStore(raw).compactCopy());
                    }
                    batchConsumer.accept(evaluatedProbe);
                }
            } catch (CrumbUnauthorizedException ex) {
                log.warn("Yahoo v7 returned HTTP 401/403 ({}); switching to crumb-free /v8/finance/spark feed.", ex.getMessage());
                this.crumbBlocked = true;
                v7Allowed = false;
            } catch (Exception ex) {
                log.warn("Yahoo v7 probe failed ({}); switching to crumb-free /v8/finance/spark feed.", ex.getMessage());
                v7Allowed = false;
            }
        }

        final boolean useV7 = v7Allowed;
        List<StockMeta> remainingStocks = useV7 && stocks.size() > QUOTE_BATCH_SIZE
            ? stocks.subList(QUOTE_BATCH_SIZE, stocks.size())
            : (useV7 ? List.of() : stocks);
        List<List<StockMeta>> batches = partition(remainingStocks, useV7 ? QUOTE_BATCH_SIZE : SPARK_BATCH_SIZE);
        AtomicInteger totalUpdated = new AtomicInteger(useV7 ? Math.min(QUOTE_BATCH_SIZE, stocks.size()) : 0);
        AtomicInteger failedBatches = new AtomicInteger();
        AtomicReference<String> recentError = new AtomicReference<>();

        ExecutorService pool = Executors.newFixedThreadPool(concurrency, r -> {
            Thread t = new Thread(r, "yf-quote-worker");
            t.setDaemon(true);
            return t;
        });

        try {
            List<Future<?>> futures = new ArrayList<>(batches.size());
            for (List<StockMeta> batch : batches) {
                futures.add(pool.submit(() -> {
                    try {
                        List<MarketTick> rawTicks = useV7 ? fetchV7QuoteBatch(batch) : fetchSparkBatch(batch);
                        if (!rawTicks.isEmpty()) {
                            List<MarketTick> evaluated = new ArrayList<>(rawTicks.size());
                            for (MarketTick raw : rawTicks) {
                                MarketTick enriched = evaluateAndStore(raw);
                                evaluated.add(enriched.compactCopy());
                            }
                            totalUpdated.addAndGet(evaluated.size());
                            batchConsumer.accept(evaluated);
                        }
                        Thread.sleep(60L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } catch (CrumbUnauthorizedException ex) {
                        try {
                            List<MarketTick> fallback = fetchSparkBatch(batch);
                            if (!fallback.isEmpty()) {
                                List<MarketTick> evaluated = new ArrayList<>(fallback.size());
                                for (MarketTick raw : fallback) {
                                    evaluated.add(evaluateAndStore(raw).compactCopy());
                                }
                                totalUpdated.addAndGet(evaluated.size());
                                batchConsumer.accept(evaluated);
                            }
                        } catch (Exception sparkEx) {
                            failedBatches.incrementAndGet();
                            recentError.set(sparkEx.getMessage());
                        }
                    } catch (Exception ex) {
                        failedBatches.incrementAndGet();
                        recentError.set(ex.getMessage());
                        log.warn("Yahoo Finance quote batch failed ({} symbols): {}", batch.size(), ex.getMessage());
                    }
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception ex) {
                    failedBatches.incrementAndGet();
                    recentError.set(ex.getMessage());
                }
            }
        } finally {
            pool.shutdownNow();
        }

        // Recompute live peer/market median P/E and re-score all loaded stocks against updated medians.
        recomputeSectorBenchmarks();
        List<MarketTick> rescored = new ArrayList<>(lastKnown.size());
        for (MarketTick tick : List.copyOf(lastKnown.values())) {
            MarketTick updated = evaluateAndStore(tick);
            rescored.add(updated.compactCopy());
        }
        if (!rescored.isEmpty()) {
            for (List<MarketTick> chunk : partition(rescored, 25)) {
                batchConsumer.accept(chunk);
            }
        }

        int failed = failedBatches.get();
        if (totalUpdated.get() == 0 && failed > 0) {
            this.lastError = "Yahoo Finance unavailable: " + recentError.get();
        } else if (failed > 0) {
            this.lastError = failed + " of " + batches.size() + " batches failed during refresh.";
        } else {
            this.lastError = null;
        }

        log.info("Refreshed {} / {} NSE equities with live P/E & valuation signals ({} failed batches, market median P/E={}).",
            totalUpdated.get(), stocks.size(), failed, marketMedianPe);
        return totalUpdated.get();
    }

    @Override
    public int enrichTopStocks(int maxStocks, Consumer<List<MarketTick>> batchConsumer) {
        if (maxStocks <= 0 || lastKnown.isEmpty()) {
            return 0;
        }
        Instant cutoff = Instant.now().minus(FUNDAMENTALS_TTL);
        List<String> holdingSymbols = loadHoldingSymbols();
        Set<String> holdingSet = Set.copyOf(holdingSymbols);
        List<MarketTick> candidates = new ArrayList<>(lastKnown.values());
        candidates.sort((a, b) -> {
            boolean ha = holdingSet.contains(a.symbol());
            boolean hb = holdingSet.contains(b.symbol());
            if (ha && !hb) return -1;
            if (!ha && hb) return 1;
            long ma = a.marketCap() != null ? a.marketCap() : 0L;
            long mb = b.marketCap() != null ? b.marketCap() : 0L;
            return Long.compare(mb, ma);
        });

        int effectiveMax = crumbBlocked ? Math.min(maxStocks, Math.max(25, holdingSet.size() + 10)) : maxStocks;
        List<String> targets = new ArrayList<>(effectiveMax);
        for (MarketTick t : candidates) {
            Instant lastFetched = fundamentalsFetchedAt.get(t.symbol());
            if (lastFetched == null || lastFetched.isBefore(cutoff)) {
                targets.add(t.symbol());
                if (targets.size() >= effectiveMax) {
                    break;
                }
            }
        }

        int enrichedCount = 0;
        List<MarketTick> batch = new ArrayList<>(10);
        for (String symbol : targets) {
            try {
                Optional<MarketTick> full = fetchFundamentalsQuote(symbol);
                if (full.isPresent()) {
                    enrichedCount++;
                    batch.add(full.get().compactCopy());
                }
                if (batch.size() >= 10) {
                    recomputeSectorBenchmarks();
                    List<MarketTick> updatedBatch = new ArrayList<>(batch.size());
                    for (MarketTick item : batch) {
                        MarketTick current = lastKnown.getOrDefault(item.symbol(), item);
                        updatedBatch.add(evaluateAndStore(current).compactCopy());
                    }
                    batchConsumer.accept(updatedBatch);
                    batch.clear();
                }
                Thread.sleep(200L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ex) {
                log.debug("Fundamental enrichment skipped for {}: {}", symbol, ex.getMessage());
            }
        }

        if (!batch.isEmpty()) {
            recomputeSectorBenchmarks();
            List<MarketTick> updatedBatch = new ArrayList<>(batch.size());
            for (MarketTick item : batch) {
                MarketTick current = lastKnown.getOrDefault(item.symbol(), item);
                updatedBatch.add(evaluateAndStore(current).compactCopy());
            }
            batchConsumer.accept(updatedBatch);
        }

        if (enrichedCount > 0) {
            log.info("Enriched {} stocks with full Yahoo Finance fundamentals (sector peer P/E count={}).",
                enrichedCount, peerMedianPe.size());
        }
        return enrichedCount;
    }

    @Override
    public Optional<MarketTick> fetchQuote(String symbol) {
        String normalized = normalizeSymbol(symbol);
        if (normalized == null) {
            return Optional.empty();
        }
        try {
            Optional<MarketTick> tick = fetchFundamentalsQuote(normalized);
            if (tick.isPresent()) {
                recomputeSectorBenchmarks();
                return Optional.of(evaluateAndStore(tick.get()));
            }
            // Fall back to cached tick if available.
            MarketTick cached = lastKnown.get(normalized);
            return Optional.ofNullable(cached);
        } catch (Exception ex) {
            log.warn("Yahoo Finance detail lookup failed for {}: {}", normalized, ex.getMessage());
            return Optional.ofNullable(lastKnown.get(normalized));
        }
    }

    @Override
    public Optional<StockEvaluation> evaluateSymbol(String symbol) {
        String normalized = normalizeSymbol(symbol);
        if (normalized == null) {
            return Optional.empty();
        }
        String displaySymbol = stripNsSuffix(normalized);
        MarketTick tick = lastKnown.get(displaySymbol);
        Instant fetchedAt = fundamentalsFetchedAt.get(displaySymbol);
        if (tick == null || fetchedAt == null || fetchedAt.isBefore(Instant.now().minus(FUNDAMENTALS_TTL))) {
            Optional<MarketTick> fetched = fetchQuote(displaySymbol);
            if (fetched.isPresent()) {
                tick = fetched.get();
            }
        }
        if (tick == null) {
            return Optional.empty();
        }
        StockEvaluation existingEval = evaluationsBySymbol.get(displaySymbol);
        if (existingEval != null) {
            return Optional.of(existingEval);
        }
        StockEvaluation computed = evaluator.evaluate(tick, peerMedianPe, peerCounts, marketMedianPe);
        evaluationsBySymbol.put(displaySymbol, computed);
        return Optional.of(computed);
    }

    @Override
    public List<StockMeta> universe() {
        return orderedUniverse;
    }

    @Override
    public int universeSize() {
        return orderedUniverse.size();
    }

    @Override
    public Double marketMedianPe() {
        return marketMedianPe;
    }

    @Override
    public Map<String, Double> sectorPeBenchmarks() {
        return peerMedianPe;
    }

    @Override
    public String providerName() {
        return "YAHOO_FINANCE";
    }

    @Override
    public String universeSource() {
        return "NSE EQUITY_L.csv";
    }

    @Override
    public String lastError() {
        return lastError;
    }

    private MarketTick evaluateAndStore(MarketTick tick) {
        StockEvaluation eval = evaluator.evaluate(tick, peerMedianPe, peerCounts, marketMedianPe);
        Double derivedPeg = null;
        if (tick.pegRatio() == null && eval.checks() != null) {
            for (StockEvaluation.CheckItem c : eval.checks()) {
                if (c.label().startsWith("PEG")) {
                    try {
                        derivedPeg = Double.parseDouble(c.value().trim());
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        MarketTick scored = tick.withEvaluation(eval.sectoralPe(), eval.sectoralPeSource(), derivedPeg, eval);
        lastKnown.put(scored.symbol(), scored);
        evaluationsBySymbol.put(scored.symbol(), eval);
        return scored;
    }

    private synchronized void recomputeSectorBenchmarks() {
        List<Double> allPes = new ArrayList<>();
        Map<String, List<Double>> bySector = new HashMap<>();

        for (MarketTick t : lastKnown.values()) {
            Double pe = t.trailingPe();
            if (pe == null || pe <= 0 || pe >= 150) {
                continue;
            }
            allPes.add(pe);
            if (t.sector() != null && !t.sector().isBlank()) {
                bySector.computeIfAbsent(t.sector(), k -> new ArrayList<>()).add(pe);
            }
        }

        if (!allPes.isEmpty()) {
            this.marketMedianPe = round2(median(allPes));
        }

        Map<String, Double> newMedians = new HashMap<>();
        Map<String, Integer> newCounts = new HashMap<>();
        for (Map.Entry<String, List<Double>> entry : bySector.entrySet()) {
            List<Double> values = entry.getValue();
            if (!values.isEmpty()) {
                newMedians.put(entry.getKey(), round2(median(values)));
                newCounts.put(entry.getKey(), values.size());
            }
        }
        this.peerMedianPe = Map.copyOf(newMedians);
        this.peerCounts = Map.copyOf(newCounts);
    }

    private synchronized String ensureCrumb(boolean forceRefresh) {
        if (!forceRefresh && crumb != null && !crumb.isBlank()
            && Duration.between(crumbLoadedAt, Instant.now()).compareTo(CRUMB_TTL) < 0) {
            return crumb;
        }
        if (!forceRefresh && crumbBlocked
            && Duration.between(crumbLoadedAt, Instant.now()).compareTo(Duration.ofMinutes(10)) < 0) {
            return null;
        }

        String[][] attempts = new String[][]{
            {"https://fc.yahoo.com/", yahooBaseUrl + "/v1/test/getcrumb"},
            {"https://finance.yahoo.com/", "https://query2.finance.yahoo.com/v1/test/getcrumb"}
        };
        for (String[] pair : attempts) {
            try {
                cookieManager.getCookieStore().removeAll();
                HttpRequest cookieReq = HttpRequest.newBuilder(URI.create(pair[0]))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "text/html,*/*")
                    .GET()
                    .build();
                httpClient.send(cookieReq, HttpResponse.BodyHandlers.discarding());

                HttpRequest crumbReq = HttpRequest.newBuilder(URI.create(pair[1]))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "text/plain,*/*")
                    .GET()
                    .build();
                HttpResponse<String> crumbResp = httpClient.send(crumbReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (crumbResp.statusCode() == 200) {
                    String body = crumbResp.body().trim();
                    if (!body.isEmpty() && body.length() < 64 && !body.contains("{") && !body.contains("<")) {
                        this.crumb = body;
                        this.crumbLoadedAt = Instant.now();
                        this.crumbBlocked = false;
                        log.info("Obtained Yahoo Finance session crumb via {}.", pair[1]);
                        return this.crumb;
                    }
                }
            } catch (Exception ex) {
                log.debug("Crumb attempt failed via {}: {}", pair[1], ex.getMessage());
            }
        }
        this.crumb = null;
        this.crumbLoadedAt = Instant.now();
        this.crumbBlocked = true;
        log.warn("Yahoo Finance crumb unavailable on this host; using crumb-free endpoints.");
        return null;
    }

    private HttpResponse<String> sendYahooAuthenticated(String urlWithoutCrumb) throws Exception {
        String currentCrumb = ensureCrumb(false);
        String sep = urlWithoutCrumb.contains("?") ? "&" : "?";
        String encodedCrumb = currentCrumb != null ? URLEncoder.encode(currentCrumb, StandardCharsets.UTF_8) : "";
        URI uri = URI.create(urlWithoutCrumb + (encodedCrumb.isEmpty() ? "" : sep + "crumb=" + encodedCrumb));

        HttpRequest request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(12))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .GET()
            .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() == 401 || response.statusCode() == 403) {
            String refreshed = ensureCrumb(true);
            String enc = refreshed != null ? URLEncoder.encode(refreshed, StandardCharsets.UTF_8) : "";
            URI retryUri = URI.create(urlWithoutCrumb + (enc.isEmpty() ? "" : sep + "crumb=" + enc));
            HttpRequest retryReq = HttpRequest.newBuilder(retryUri)
                .timeout(Duration.ofSeconds(12))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .GET()
                .build();
            response = httpClient.send(retryReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } else if (response.statusCode() == 429) {
            Thread.sleep(1500L);
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
        return response;
    }

    private List<MarketTick> fetchV7QuoteBatch(List<StockMeta> batch) throws Exception {
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < batch.size(); i++) {
            if (i > 0) {
                joined.append(',');
            }
            String sym = batch.get(i).symbol();
            String yahooSym = sym.contains(".") ? sym : sym + ".NS";
            joined.append(URLEncoder.encode(yahooSym, StandardCharsets.UTF_8));
        }

        String url = yahooBaseUrl + "/v7/finance/quote?symbols=" + joined;
        HttpResponse<String> response = sendYahooAuthenticated(url);
        if (response.statusCode() == 401 || response.statusCode() == 403) {
            throw new CrumbUnauthorizedException("HTTP " + response.statusCode());
        }
        if (response.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + response.statusCode());
        }

        JsonNode root = objectMapper.readTree(response.body());
        JsonNode results = root.path("quoteResponse").path("result");
        if (!results.isArray()) {
            return List.of();
        }

        Instant now = Instant.now();
        List<MarketTick> out = new ArrayList<>(results.size());
        for (JsonNode q : results) {
            String rawSym = q.path("symbol").asText("");
            if (rawSym.isBlank()) {
                continue;
            }
            String displaySymbol = stripNsSuffix(rawSym);
            BigDecimal price = bigDecimalOrNull(q, "regularMarketPrice");
            if (price == null) {
                continue;
            }

            BigDecimal previousClose = bigDecimalOrNull(q, "regularMarketPreviousClose");
            if (previousClose == null) {
                previousClose = price;
            }
            BigDecimal change = bigDecimalOrNull(q, "regularMarketChange");
            if (change == null) {
                change = price.subtract(previousClose).setScale(2, RoundingMode.HALF_UP);
            }
            BigDecimal changePct = bigDecimalOrNull(q, "regularMarketChangePercent");
            if (changePct == null) {
                changePct = previousClose.signum() == 0
                    ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP)
                    : change.multiply(BigDecimal.valueOf(100)).divide(previousClose, 2, RoundingMode.HALF_UP);
            }

            StockMeta meta = universeBySymbol.get(displaySymbol);
            MarketTick existing = lastKnown.get(displaySymbol);
            String name = textOrDefault(q, "longName",
                textOrDefault(q, "shortName", meta != null ? meta.name() : displaySymbol));
            String series = meta != null ? meta.series() : (existing != null ? existing.series() : "");
            String isin = meta != null ? meta.isin() : (existing != null ? existing.isin() : "");
            String exchange = textOrDefault(q, "fullExchangeName", "NSE");
            String currency = textOrDefault(q, "currency", "INR");
            long marketEpoch = q.path("regularMarketTime").asLong(0L);
            Instant marketTime = marketEpoch > 0 ? Instant.ofEpochSecond(marketEpoch) : now;

            Double dividendYield = doubleOrNull(q, "dividendYield");
            if (dividendYield != null) {
                // v7 returns dividendYield as percentage (e.g. 0.48 = 0.48%). Convert to decimal ratio for consistency.
                dividendYield = dividendYield / 100.0;
            }

            out.add(new MarketTick(
                displaySymbol,
                name,
                series,
                isin,
                exchange,
                currency,
                existing != null ? existing.sector() : null,
                existing != null ? existing.industry() : null,
                price,
                previousClose,
                change,
                changePct,
                bigDecimalOrNull(q, "regularMarketDayHigh"),
                bigDecimalOrNull(q, "regularMarketDayLow"),
                bigDecimalOrNull(q, "fiftyTwoWeekHigh"),
                bigDecimalOrNull(q, "fiftyTwoWeekLow"),
                bigDecimalOrNull(q, "fiftyDayAverage"),
                bigDecimalOrNull(q, "twoHundredDayAverage"),
                longOrNull(q, "regularMarketVolume"),
                longOrNull(q, "marketCap"),
                round2OrNull(doubleOrNull(q, "trailingPE")),
                round2OrNull(doubleOrNull(q, "forwardPE")),
                existing != null ? existing.sectoralPe() : null,
                existing != null ? existing.sectoralPeSource() : null,
                existing != null ? existing.pegRatio() : null,
                round2OrNull(doubleOrNull(q, "priceToBook")),
                existing != null ? existing.evToEbitda() : null,
                round2OrNull(doubleOrNull(q, "epsTrailingTwelveMonths")),
                round2OrNull(doubleOrNull(q, "epsForward")),
                dividendYield,
                existing != null ? existing.roe() : null,
                existing != null ? existing.roce() : null,
                existing != null ? existing.roa() : null,
                existing != null ? existing.debtToEquity() : null,
                existing != null ? existing.revenueGrowth() : null,
                existing != null ? existing.earningsGrowth() : null,
                existing != null ? existing.currentRatio() : null,
                existing != null ? existing.freeCashflow() : null,
                existing != null ? existing.operatingCashflow() : null,
                existing != null ? existing.netIncome() : null,
                existing != null ? existing.operatingMargin() : null,
                existing != null ? existing.profitMargin() : null,
                existing != null ? existing.heldByInsiders() : null,
                cleanAnalystRating(textOrDefault(q, "averageAnalystRating", existing != null ? existing.analystRating() : null)),
                existing != null ? existing.businessSummary() : null,
                existing != null && existing.fundamentalsLoaded(),
                existing != null ? existing.signal() : "N/A",
                existing != null ? existing.score() : null,
                existing != null ? existing.evaluationMode() : "VALUATION_ONLY",
                marketTime,
                now,
                "YAHOO_FINANCE"
            ));
        }
        return out;
    }

    private Optional<MarketTick> fetchFundamentalsQuote(String inputSymbol) throws Exception {
        String yahooSymbol = inputSymbol.contains(".") ? inputSymbol : inputSymbol + ".NS";
        String displaySymbol = stripNsSuffix(inputSymbol);
        if (!crumbBlocked) {
            String encoded = URLEncoder.encode(yahooSymbol, StandardCharsets.UTF_8);
            String url = yahooBaseUrl + "/v10/finance/quoteSummary/" + encoded
                + "?modules=assetProfile,summaryDetail,defaultKeyStatistics,financialData,price";

            HttpResponse<String> response = sendYahooAuthenticated(url);
            if (response.statusCode() == 200) {
                Optional<MarketTick> parsed = parseQuoteSummaryResponse(displaySymbol, response.body());
                if (parsed.isPresent()) {
                    return parsed;
                }
            } else if (response.statusCode() == 401 || response.statusCode() == 403) {
                this.crumbBlocked = true;
                log.info("Yahoo quoteSummary returned HTTP {}; falling back to crumb-free chart + Screener for {}.",
                    response.statusCode(), displaySymbol);
            } else if (response.statusCode() != 404) {
                log.debug("Yahoo quoteSummary HTTP {} for {}; trying crumb-free fallback.", response.statusCode(), displaySymbol);
            }
        }
        return fetchChartAndScreenerFallback(yahooSymbol, displaySymbol);
    }

    private Optional<MarketTick> parseQuoteSummaryResponse(String displaySymbol, String jsonBody) throws Exception {
        JsonNode root = objectMapper.readTree(jsonBody);
        JsonNode result = root.path("quoteSummary").path("result");
        if (!result.isArray() || result.isEmpty()) {
            return Optional.empty();
        }

        JsonNode r = result.get(0);
        JsonNode profile = r.path("assetProfile");
        JsonNode summary = r.path("summaryDetail");
        JsonNode stats = r.path("defaultKeyStatistics");
        JsonNode fin = r.path("financialData");
        JsonNode priceNode = r.path("price");

        MarketTick existing = lastKnown.get(displaySymbol);
        StockMeta meta = universeBySymbol.get(displaySymbol);

        BigDecimal price = rawBigDecimal(fin, "currentPrice");
        if (price == null) price = rawBigDecimal(priceNode, "regularMarketPrice");
        if (price == null && existing != null) price = existing.price();
        if (price == null) return Optional.empty();

        BigDecimal prevClose = rawBigDecimal(summary, "previousClose");
        if (prevClose == null) prevClose = rawBigDecimal(priceNode, "regularMarketPreviousClose");
        if (prevClose == null && existing != null) prevClose = existing.previousClose();
        if (prevClose == null) prevClose = price;

        BigDecimal change = price.subtract(prevClose).setScale(2, RoundingMode.HALF_UP);
        BigDecimal changePct = prevClose.signum() == 0
            ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP)
            : change.multiply(BigDecimal.valueOf(100)).divide(prevClose, 2, RoundingMode.HALF_UP);

        String sector = textOrNull(profile, "sector");
        String industry = textOrNull(profile, "industry");
        String businessSummary = textOrNull(profile, "longBusinessSummary");

        Double trailingPe = round2OrNull(rawDouble(summary, "trailingPE"));
        if (trailingPe == null && existing != null) trailingPe = existing.trailingPe();
        Double forwardPe = round2OrNull(rawDouble(summary, "forwardPE"));
        if (forwardPe == null) forwardPe = round2OrNull(rawDouble(stats, "forwardPE"));
        if (forwardPe == null && existing != null) forwardPe = existing.forwardPe();

        Double pegRatio = round2OrNull(rawDouble(stats, "pegRatio"));
        Double priceToBook = round2OrNull(rawDouble(stats, "priceToBook"));
        if (priceToBook == null && existing != null) priceToBook = existing.priceToBook();
        Double evToEbitda = round2OrNull(rawDouble(stats, "enterpriseToEbitda"));

        Double roe = rawDouble(fin, "returnOnEquity");
        Double roa = rawDouble(fin, "returnOnAssets");
        Double debtToEquityPct = rawDouble(fin, "debtToEquity");
        // IMPORTANT: Yahoo financialData.debtToEquity is expressed as percentage (e.g. 44.33 => 0.44 ratio).
        Double debtToEquity = debtToEquityPct != null ? round2OrNull(debtToEquityPct / 100.0) : null;

        Double revenueGrowth = rawDouble(fin, "revenueGrowth");
        Double earningsGrowth = rawDouble(fin, "earningsGrowth");
        if (earningsGrowth == null) earningsGrowth = rawDouble(stats, "earningsQuarterlyGrowth");

        Double currentRatio = round2OrNull(rawDouble(fin, "currentRatio"));
        Long freeCashflow = rawLong(fin, "freeCashflow");
        Long operatingCashflow = rawLong(fin, "operatingCashflow");
        Long netIncome = rawLong(stats, "netIncomeToCommon");
        Double operatingMargin = rawDouble(fin, "operatingMargins");
        Double profitMargin = rawDouble(fin, "profitMargins");
        Double heldByInsiders = rawDouble(stats, "heldPercentInsiders");

        // Estimate ROCE = EBIT / (Total Debt + Total Equity) when inputs are available.
        Double roce = null;
        Long totalRevenue = rawLong(fin, "totalRevenue");
        Long totalDebt = rawLong(fin, "totalDebt");
        Double bookValue = rawDouble(stats, "bookValue");
        Long sharesOut = rawLong(stats, "sharesOutstanding");
        if (totalRevenue != null && operatingMargin != null && bookValue != null && sharesOut != null
            && bookValue > 0 && sharesOut > 0) {
            double ebit = totalRevenue * operatingMargin;
            double totalEquity = bookValue * sharesOut;
            double capitalEmployed = (totalDebt != null ? totalDebt : 0L) + totalEquity;
            if (capitalEmployed > 0) {
                roce = ebit / capitalEmployed;
            }
        }

        String analystRating = cleanAnalystRating(existing != null ? existing.analystRating() : null);
        if (analystRating == null) {
            String recKey = textOrNull(fin, "recommendationKey");
            Double recMean = rawDouble(fin, "recommendationMean");
            if (recKey != null && !recKey.equalsIgnoreCase("none")) {
                String pretty = recKey.replace('_', ' ');
                pretty = Character.toUpperCase(pretty.charAt(0)) + pretty.substring(1);
                analystRating = recMean != null
                    ? String.format(Locale.ROOT, "%.1f - %s", recMean, pretty)
                    : pretty;
            }
        }

        long marketEpoch = rawLongVal(priceNode, "regularMarketTime");
        Instant marketTime = marketEpoch > 0
            ? Instant.ofEpochSecond(marketEpoch)
            : (existing != null ? existing.marketTime() : Instant.now());

        MarketTick tick = new MarketTick(
            displaySymbol,
            textOrDefault(priceNode, "longName",
                textOrDefault(priceNode, "shortName", meta != null ? meta.name() : (existing != null ? existing.name() : displaySymbol))),
            meta != null ? meta.series() : (existing != null ? existing.series() : ""),
            meta != null ? meta.isin() : (existing != null ? existing.isin() : ""),
            textOrDefault(priceNode, "exchangeName", "NSE").equals("NSI") ? "NSE" : textOrDefault(priceNode, "exchangeName", "NSE"),
            textOrDefault(summary, "currency", "INR"),
            sector,
            industry,
            price,
            prevClose,
            change,
            changePct,
            rawBigDecimal(summary, "dayHigh") != null ? rawBigDecimal(summary, "dayHigh") : (existing != null ? existing.dayHigh() : null),
            rawBigDecimal(summary, "dayLow") != null ? rawBigDecimal(summary, "dayLow") : (existing != null ? existing.dayLow() : null),
            rawBigDecimal(summary, "fiftyTwoWeekHigh") != null ? rawBigDecimal(summary, "fiftyTwoWeekHigh") : (existing != null ? existing.fiftyTwoWeekHigh() : null),
            rawBigDecimal(summary, "fiftyTwoWeekLow") != null ? rawBigDecimal(summary, "fiftyTwoWeekLow") : (existing != null ? existing.fiftyTwoWeekLow() : null),
            rawBigDecimal(summary, "fiftyDayAverage") != null ? rawBigDecimal(summary, "fiftyDayAverage") : (existing != null ? existing.fiftyDayAverage() : null),
            rawBigDecimal(summary, "twoHundredDayAverage") != null ? rawBigDecimal(summary, "twoHundredDayAverage") : (existing != null ? existing.twoHundredDayAverage() : null),
            rawLong(summary, "volume") != null ? rawLong(summary, "volume") : (existing != null ? existing.volume() : null),
            rawLong(summary, "marketCap") != null ? rawLong(summary, "marketCap") : (existing != null ? existing.marketCap() : null),
            trailingPe,
            forwardPe,
            existing != null ? existing.sectoralPe() : null,
            existing != null ? existing.sectoralPeSource() : null,
            pegRatio,
            priceToBook,
            evToEbitda,
            round2OrNull(rawDouble(stats, "trailingEps")) != null ? round2OrNull(rawDouble(stats, "trailingEps")) : (existing != null ? existing.epsTtm() : null),
            round2OrNull(rawDouble(stats, "forwardEps")) != null ? round2OrNull(rawDouble(stats, "forwardEps")) : (existing != null ? existing.epsForward() : null),
            rawDouble(summary, "dividendYield") != null ? rawDouble(summary, "dividendYield") : (existing != null ? existing.dividendYield() : null),
            roe,
            roce,
            roa,
            debtToEquity,
            revenueGrowth,
            earningsGrowth,
            currentRatio,
            freeCashflow,
            operatingCashflow,
            netIncome,
            operatingMargin,
            profitMargin,
            heldByInsiders,
            analystRating,
            businessSummary,
            true,
            existing != null ? existing.signal() : "HOLD",
            existing != null ? existing.score() : null,
            "FUNDAMENTAL",
            marketTime,
            Instant.now(),
            "YAHOO_FINANCE"
        );

        fundamentalsFetchedAt.put(displaySymbol, Instant.now());
        lastKnown.put(displaySymbol, tick);
        return Optional.of(tick);
    }

    private List<MarketTick> fetchSparkBatch(List<StockMeta> batch) throws Exception {
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < batch.size(); i++) {
            if (i > 0) joined.append(',');
            String sym = batch.get(i).symbol();
            String yahooSym = sym.contains(".") ? sym : sym + ".NS";
            joined.append(URLEncoder.encode(yahooSym, StandardCharsets.UTF_8));
        }

        String path = "/v8/finance/spark?symbols=" + joined + "&range=1d&interval=1d";
        HttpResponse<String> response = sendCrumbFreeYahoo(path);
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Spark HTTP " + response.statusCode());
        }

        JsonNode root = objectMapper.readTree(response.body());
        if (!root.isObject()) {
            return List.of();
        }

        Instant now = Instant.now();
        List<MarketTick> ticks = new ArrayList<>(batch.size());
        Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            JsonNode node = entry.getValue();
            if (node == null || !node.isObject()) continue;

            String rawSym = node.path("symbol").asText(entry.getKey());
            String displaySymbol = stripNsSuffix(rawSym);
            BigDecimal price = bigDecimalOrNull(node, "fulldayPrice");
            if (price == null) price = lastNumericElement(node.path("close"));
            if (price == null) continue;

            BigDecimal previousClose = bigDecimalOrNull(node, "previousClose");
            if (previousClose == null) previousClose = bigDecimalOrNull(node, "chartPreviousClose");
            if (previousClose == null) previousClose = price;

            BigDecimal change = bigDecimalOrNull(node, "fulldayChange");
            if (change == null) change = price.subtract(previousClose).setScale(2, RoundingMode.HALF_UP);

            BigDecimal changePercent = bigDecimalOrNull(node, "fulldayChangePercent");
            if (changePercent == null) {
                changePercent = previousClose.signum() == 0
                    ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP)
                    : change.multiply(BigDecimal.valueOf(100)).divide(previousClose, 2, RoundingMode.HALF_UP);
            }

            long marketEpoch = lastLongElement(node.path("timestamp"));
            Instant marketTime = marketEpoch > 0 ? Instant.ofEpochSecond(marketEpoch) : now;

            StockMeta meta = universeBySymbol.get(displaySymbol);
            MarketTick existing = lastKnown.get(displaySymbol);

            ticks.add(new MarketTick(
                displaySymbol,
                meta != null ? meta.name() : (existing != null ? existing.name() : displaySymbol),
                meta != null ? meta.series() : (existing != null ? existing.series() : ""),
                meta != null ? meta.isin() : (existing != null ? existing.isin() : ""),
                existing != null ? existing.exchange() : "NSE",
                existing != null ? existing.currency() : "INR",
                existing != null ? existing.sector() : null,
                existing != null ? existing.industry() : null,
                price,
                previousClose,
                change,
                changePercent,
                existing != null ? existing.dayHigh() : null,
                existing != null ? existing.dayLow() : null,
                existing != null ? existing.fiftyTwoWeekHigh() : null,
                existing != null ? existing.fiftyTwoWeekLow() : null,
                existing != null ? existing.fiftyDayAverage() : null,
                existing != null ? existing.twoHundredDayAverage() : null,
                existing != null ? existing.volume() : null,
                existing != null ? existing.marketCap() : null,
                existing != null ? existing.trailingPe() : null,
                existing != null ? existing.forwardPe() : null,
                existing != null ? existing.sectoralPe() : null,
                existing != null ? existing.sectoralPeSource() : null,
                existing != null ? existing.pegRatio() : null,
                existing != null ? existing.priceToBook() : null,
                existing != null ? existing.evToEbitda() : null,
                existing != null ? existing.epsTtm() : null,
                existing != null ? existing.epsForward() : null,
                existing != null ? existing.dividendYield() : null,
                existing != null ? existing.roe() : null,
                existing != null ? existing.roce() : null,
                existing != null ? existing.roa() : null,
                existing != null ? existing.debtToEquity() : null,
                existing != null ? existing.revenueGrowth() : null,
                existing != null ? existing.earningsGrowth() : null,
                existing != null ? existing.currentRatio() : null,
                existing != null ? existing.freeCashflow() : null,
                existing != null ? existing.operatingCashflow() : null,
                existing != null ? existing.netIncome() : null,
                existing != null ? existing.operatingMargin() : null,
                existing != null ? existing.profitMargin() : null,
                existing != null ? existing.heldByInsiders() : null,
                existing != null ? existing.analystRating() : null,
                existing != null ? existing.businessSummary() : null,
                existing != null && existing.fundamentalsLoaded(),
                existing != null ? existing.signal() : "N/A",
                existing != null ? existing.score() : null,
                existing != null ? existing.evaluationMode() : "INSUFFICIENT",
                marketTime,
                now,
                "YAHOO_SPARK"
            ));
        }
        return ticks;
    }

    private Optional<MarketTick> fetchChartAndScreenerFallback(String yahooSymbol, String displaySymbol) throws Exception {
        String encoded = URLEncoder.encode(yahooSymbol, StandardCharsets.UTF_8);
        HttpResponse<String> chartResp = sendCrumbFreeYahoo("/v8/finance/chart/" + encoded + "?interval=1m&range=1d");

        MarketTick existing = lastKnown.get(displaySymbol);
        StockMeta meta = universeBySymbol.get(displaySymbol);

        BigDecimal price = existing != null ? existing.price() : null;
        BigDecimal prevClose = existing != null ? existing.previousClose() : null;
        BigDecimal dayHigh = existing != null ? existing.dayHigh() : null;
        BigDecimal dayLow = existing != null ? existing.dayLow() : null;
        BigDecimal high52 = existing != null ? existing.fiftyTwoWeekHigh() : null;
        BigDecimal low52 = existing != null ? existing.fiftyTwoWeekLow() : null;
        Long volume = existing != null ? existing.volume() : null;
        String name = meta != null ? meta.name() : (existing != null ? existing.name() : displaySymbol);
        String exchange = existing != null ? existing.exchange() : "NSE";
        String currency = existing != null ? existing.currency() : "INR";
        Instant marketTime = existing != null ? existing.marketTime() : Instant.now();

        if (chartResp.statusCode() == 200) {
            JsonNode root = objectMapper.readTree(chartResp.body());
            JsonNode result = root.path("chart").path("result");
            if (result.isArray() && !result.isEmpty()) {
                JsonNode chartMeta = result.get(0).path("meta");
                BigDecimal p = bigDecimalOrNull(chartMeta, "regularMarketPrice");
                if (p != null) price = p;
                BigDecimal pc = bigDecimalOrNull(chartMeta, "previousClose");
                if (pc == null) pc = bigDecimalOrNull(chartMeta, "chartPreviousClose");
                if (pc != null) prevClose = pc;
                if (bigDecimalOrNull(chartMeta, "regularMarketDayHigh") != null) dayHigh = bigDecimalOrNull(chartMeta, "regularMarketDayHigh");
                if (bigDecimalOrNull(chartMeta, "regularMarketDayLow") != null) dayLow = bigDecimalOrNull(chartMeta, "regularMarketDayLow");
                if (bigDecimalOrNull(chartMeta, "fiftyTwoWeekHigh") != null) high52 = bigDecimalOrNull(chartMeta, "fiftyTwoWeekHigh");
                if (bigDecimalOrNull(chartMeta, "fiftyTwoWeekLow") != null) low52 = bigDecimalOrNull(chartMeta, "fiftyTwoWeekLow");
                if (longOrNull(chartMeta, "regularMarketVolume") != null) volume = longOrNull(chartMeta, "regularMarketVolume");
                name = textOrDefault(chartMeta, "longName", textOrDefault(chartMeta, "shortName", name));
                String ex = textOrDefault(chartMeta, "fullExchangeName", textOrDefault(chartMeta, "exchangeName", exchange));
                exchange = ex.equals("NSI") ? "NSE" : ex;
                currency = textOrDefault(chartMeta, "currency", currency);
                long epoch = chartMeta.path("regularMarketTime").asLong(0L);
                if (epoch > 0) marketTime = Instant.ofEpochSecond(epoch);
            }
        }

        if (price == null) {
            return Optional.empty();
        }
        if (prevClose == null) {
            prevClose = price;
        }
        BigDecimal change = price.subtract(prevClose).setScale(2, RoundingMode.HALF_UP);
        BigDecimal changePct = prevClose.signum() == 0
            ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP)
            : change.multiply(BigDecimal.valueOf(100)).divide(prevClose, 2, RoundingMode.HALF_UP);

        Optional<ScreenerFallbackClient.ScreenerMetrics> screenerOpt = screenerClient.fetch(displaySymbol, price);
        ScreenerFallbackClient.ScreenerMetrics sm = screenerOpt.orElse(null);

        String dbSector = holdingRepository.findBySymbolIgnoreCase(displaySymbol)
            .map(HoldingEntity::getSector)
            .orElse(null);
        String sector = existing != null && existing.sector() != null ? existing.sector() : dbSector;

        boolean hasFundamentals = sm != null || (existing != null && existing.fundamentalsLoaded());

        MarketTick tick = new MarketTick(
            displaySymbol,
            name,
            meta != null ? meta.series() : (existing != null ? existing.series() : ""),
            meta != null ? meta.isin() : (existing != null ? existing.isin() : ""),
            exchange,
            currency,
            sector,
            existing != null ? existing.industry() : null,
            price,
            prevClose,
            change,
            changePct,
            dayHigh,
            dayLow,
            high52,
            low52,
            existing != null ? existing.fiftyDayAverage() : null,
            existing != null ? existing.twoHundredDayAverage() : null,
            volume,
            sm != null && sm.marketCap() != null ? sm.marketCap() : (existing != null ? existing.marketCap() : null),
            sm != null && sm.trailingPe() != null ? sm.trailingPe() : (existing != null ? existing.trailingPe() : null),
            existing != null ? existing.forwardPe() : null,
            existing != null ? existing.sectoralPe() : null,
            existing != null ? existing.sectoralPeSource() : null,
            existing != null ? existing.pegRatio() : null,
            sm != null && sm.priceToBook() != null ? sm.priceToBook() : (existing != null ? existing.priceToBook() : null),
            existing != null ? existing.evToEbitda() : null,
            existing != null ? existing.epsTtm() : null,
            existing != null ? existing.epsForward() : null,
            sm != null && sm.dividendYield() != null ? sm.dividendYield() : (existing != null ? existing.dividendYield() : null),
            sm != null && sm.roe() != null ? sm.roe() : (existing != null ? existing.roe() : null),
            sm != null && sm.roce() != null ? sm.roce() : (existing != null ? existing.roce() : null),
            existing != null ? existing.roa() : null,
            existing != null ? existing.debtToEquity() : null,
            sm != null && sm.revenueGrowth() != null ? sm.revenueGrowth() : (existing != null ? existing.revenueGrowth() : null),
            sm != null && sm.earningsGrowth() != null ? sm.earningsGrowth() : (existing != null ? existing.earningsGrowth() : null),
            existing != null ? existing.currentRatio() : null,
            existing != null ? existing.freeCashflow() : null,
            existing != null ? existing.operatingCashflow() : null,
            existing != null ? existing.netIncome() : null,
            existing != null ? existing.operatingMargin() : null,
            existing != null ? existing.profitMargin() : null,
            sm != null && sm.heldByInsiders() != null ? sm.heldByInsiders() : (existing != null ? existing.heldByInsiders() : null),
            existing != null ? existing.analystRating() : null,
            existing != null ? existing.businessSummary() : null,
            hasFundamentals,
            existing != null ? existing.signal() : "N/A",
            existing != null ? existing.score() : null,
            hasFundamentals ? "FUNDAMENTAL" : "INSUFFICIENT",
            marketTime,
            Instant.now(),
            sm != null ? "YAHOO_CHART+SCREENER" : "YAHOO_CHART"
        );

        fundamentalsFetchedAt.put(displaySymbol, Instant.now());
        lastKnown.put(displaySymbol, tick);
        return Optional.of(tick);
    }

    private HttpResponse<String> sendCrumbFreeYahoo(String pathAndQuery) throws Exception {
        String[] hosts = new String[]{"https://query2.finance.yahoo.com", yahooBaseUrl};
        HttpResponse<String> lastResp = null;
        for (String host : hosts) {
            HttpRequest req = HttpRequest.newBuilder(URI.create(host + pathAndQuery))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .GET()
                .build();
            lastResp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (lastResp.statusCode() == 200) {
                return lastResp;
            }
            if (lastResp.statusCode() == 429) {
                Thread.sleep(1200L);
            }
        }
        return lastResp;
    }

    private static BigDecimal lastNumericElement(JsonNode array) {
        if (!array.isArray()) return null;
        for (int i = array.size() - 1; i >= 0; i--) {
            JsonNode item = array.get(i);
            if (item != null && item.isNumber()) {
                return BigDecimal.valueOf(item.asDouble()).setScale(2, RoundingMode.HALF_UP);
            }
        }
        return null;
    }

    private static long lastLongElement(JsonNode array) {
        if (!array.isArray()) return 0L;
        for (int i = array.size() - 1; i >= 0; i--) {
            JsonNode item = array.get(i);
            if (item != null && item.isNumber()) {
                return item.asLong();
            }
        }
        return 0L;
    }

    private static final class CrumbUnauthorizedException extends RuntimeException {
        CrumbUnauthorizedException(String message) {
            super(message);
        }
    }

    private synchronized void ensureUniverseLoaded() {
        if (!orderedUniverse.isEmpty() && Duration.between(universeLoadedAt, Instant.now()).compareTo(UNIVERSE_TTL) < 0) {
            return;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(nseUniverseUrl))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/csv,*/*")
                .GET()
                .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IllegalStateException("NSE EQUITY_L.csv returned HTTP " + response.statusCode());
            }

            Map<String, StockMeta> parsed = new LinkedHashMap<>();
            String[] lines = response.body().split("\\R");
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.isEmpty()) {
                    continue;
                }
                List<String> cols = parseCsvLine(line);
                if (cols.size() < 3) {
                    continue;
                }
                String symbol = cols.get(0).trim().toUpperCase(Locale.ROOT);
                if (!VALID_SYMBOL.matcher(symbol).matches()) {
                    continue;
                }
                String name = cols.get(1).trim();
                String series = cols.get(2).trim().toUpperCase(Locale.ROOT);
                String isin = cols.size() > 6 ? cols.get(6).trim() : "";
                parsed.putIfAbsent(symbol, new StockMeta(symbol, name.isEmpty() ? symbol : name, series, isin));
            }

            if (parsed.isEmpty()) {
                throw new IllegalStateException("NSE EQUITY_L.csv contained no valid symbols.");
            }

            List<StockMeta> ordered = new ArrayList<>(parsed.size());
            Set<String> seen = new LinkedHashSet<>();
            for (String hSym : loadHoldingSymbols()) {
                StockMeta meta = parsed.get(hSym);
                if (meta != null && seen.add(hSym)) {
                    ordered.add(meta);
                }
            }
            for (StockMeta meta : parsed.values()) {
                if (seen.add(meta.symbol())) {
                    ordered.add(meta);
                }
            }

            universeBySymbol.clear();
            universeBySymbol.putAll(parsed);
            orderedUniverse = List.copyOf(ordered);
            universeLoadedAt = Instant.now();
            log.info("Loaded {} NSE equity symbols from EQUITY_L.csv (in-memory only).", orderedUniverse.size());
        } catch (Exception ex) {
            log.warn("Failed to load NSE EQUITY_L.csv: {}", ex.getMessage());
            this.lastError = "Failed to load NSE EQUITY_L.csv: " + ex.getMessage();
        }
    }

    private static double median(List<Double> values) {
        Collections.sort(values);
        int n = values.size();
        if (n % 2 == 1) {
            return values.get(n / 2);
        }
        return (values.get(n / 2 - 1) + values.get(n / 2)) / 2.0;
    }

    private static String normalizeSymbol(String raw) {
        if (raw == null) return null;
        String cleaned = raw.trim().toUpperCase(Locale.ROOT);
        return VALID_SYMBOL.matcher(cleaned).matches() ? cleaned : null;
    }

    private static String stripNsSuffix(String raw) {
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return upper.endsWith(".NS") ? upper.substring(0, upper.length() - 3) : upper;
    }

    private static List<String> parseCsvLine(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                if (inQuotes && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    current.append('"');
                    i++;
                } else {
                    inQuotes = !inQuotes;
                }
            } else if (ch == ',' && !inQuotes) {
                fields.add(current.toString());
                current.setLength(0);
            } else {
                current.append(ch);
            }
        }
        fields.add(current.toString());
        return fields;
    }

    private static <T> List<List<T>> partition(List<T> items, int size) {
        List<List<T>> result = new ArrayList<>((items.size() + size - 1) / size);
        for (int i = 0; i < items.size(); i += size) {
            result.add(items.subList(i, Math.min(i + size, items.size())));
        }
        return result;
    }

    private static BigDecimal bigDecimalOrNull(JsonNode node, String field) {
        JsonNode c = node.path(field);
        return (!c.isMissingNode() && !c.isNull() && c.isNumber())
            ? BigDecimal.valueOf(c.asDouble()).setScale(2, RoundingMode.HALF_UP) : null;
    }

    private static Double doubleOrNull(JsonNode node, String field) {
        JsonNode c = node.path(field);
        return (!c.isMissingNode() && !c.isNull() && c.isNumber()) ? c.asDouble() : null;
    }

    private static Long longOrNull(JsonNode node, String field) {
        JsonNode c = node.path(field);
        return (!c.isMissingNode() && !c.isNull() && c.isNumber()) ? c.asLong() : null;
    }

    private static Double rawDouble(JsonNode node, String field) {
        JsonNode c = node.path(field);
        if (c.isObject()) c = c.path("raw");
        return (!c.isMissingNode() && !c.isNull() && c.isNumber()) ? c.asDouble() : null;
    }

    private static Long rawLong(JsonNode node, String field) {
        JsonNode c = node.path(field);
        if (c.isObject()) c = c.path("raw");
        return (!c.isMissingNode() && !c.isNull() && c.isNumber()) ? c.asLong() : null;
    }

    private static long rawLongVal(JsonNode node, String field) {
        Long val = rawLong(node, field);
        return val != null ? val : 0L;
    }

    private static BigDecimal rawBigDecimal(JsonNode node, String field) {
        Double val = rawDouble(node, field);
        return val != null ? BigDecimal.valueOf(val).setScale(2, RoundingMode.HALF_UP) : null;
    }

    private static Double round2OrNull(Double v) {
        return v != null && Double.isFinite(v) ? round2(v) : null;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String textOrDefault(JsonNode node, String field, String fallback) {
        JsonNode c = node.path(field);
        return (!c.isMissingNode() && !c.isNull() && !c.asText().isBlank()) ? c.asText().trim() : fallback;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode c = node.path(field);
        return (!c.isMissingNode() && !c.isNull() && !c.asText().isBlank()) ? c.asText().trim() : null;
    }

    private static String cleanAnalystRating(String rating) {
        if (rating == null || rating.isBlank()) {
            return null;
        }
        String trimmed = rating.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return (lower.equals("none") || lower.equals("n/a") || lower.equals("null")) ? null : trimmed;
    }

    private List<String> loadHoldingSymbols() {
        try {
            return holdingRepository.findAllByOrderBySymbolAsc().stream()
                .map(HoldingEntity::getSymbol)
                .map(s -> s.trim().toUpperCase(Locale.ROOT))
                .toList();
        } catch (Exception ex) {
            log.warn("Could not read holding symbols from DB: {}", ex.getMessage());
            return List.of();
        }
    }

    private List<StockMeta> mergeHoldingsIntoUniverse(List<StockMeta> baseUniverse) {
        List<StockMeta> merged = new ArrayList<>(baseUniverse);
        Set<String> seen = new LinkedHashSet<>();
        for (StockMeta m : baseUniverse) {
            seen.add(m.symbol());
        }
        try {
            for (HoldingEntity h : holdingRepository.findAllByOrderBySymbolAsc()) {
                String sym = h.getSymbol().trim().toUpperCase(Locale.ROOT);
                if (seen.add(sym)) {
                    // Include ETFs / symbols stored in DB even if absent from EQUITY_L.csv (e.g. GOLDBEES)
                    StockMeta extra = new StockMeta(sym, h.getDisplayName(), "ETF", "");
                    universeBySymbol.putIfAbsent(sym, extra);
                    merged.add(0, extra);
                }
            }
        } catch (Exception ex) {
            log.warn("Could not merge DB holdings into quote universe: {}", ex.getMessage());
        }
        return merged;
    }
}
