package in.livetrade.suggestions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Fetches 1-year daily OHLCV candles from Yahoo Finance /v8/finance/chart
 * and analyst target price consensus (targetMeanPrice / targetHighPrice / targetLowPrice)
 * from /v10/finance/quoteSummary?modules=financialData when available.
 */
@Component
public class YahooChartHistoryClient {
    private static final Logger log = LoggerFactory.getLogger(YahooChartHistoryClient.class);
    private static final String USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    public record DailyCandle(
        Instant date,
        double open,
        double high,
        double low,
        double close,
        long volume
    ) {}

    public record ChartHistoryResult(
        String symbol,
        String exchange,
        String currency,
        BigDecimal regularMarketPrice,
        BigDecimal previousClose,
        BigDecimal fiftyTwoWeekLow,
        BigDecimal fiftyTwoWeekHigh,
        Instant marketTime,
        List<DailyCandle> candles,
        Instant fetchedAt,
        String source,
        String errorReason
    ) {
        public boolean hasCandles() {
            return candles != null && !candles.isEmpty();
        }
    }

    public record AnalystTargetConsensus(
        BigDecimal targetMeanPrice,
        BigDecimal targetLowPrice,
        BigDecimal targetHighPrice,
        Integer analystCount,
        String recommendationKey,
        Instant fetchedAt,
        String source,
        String errorReason
    ) {
        public boolean hasTarget() {
            return targetMeanPrice != null;
        }
    }

    private final ObjectMapper objectMapper;
    private final String yahooBaseUrl;
    private final CookieManager cookieManager;
    private final HttpClient httpClient;

    private volatile String crumb;
    private volatile Instant crumbLoadedAt = Instant.EPOCH;
    private volatile boolean crumbBlocked = false;

    public YahooChartHistoryClient(
        ObjectMapper objectMapper,
        @Value("${market-data.yahoo-base-url:https://query1.finance.yahoo.com}") String yahooBaseUrl
    ) {
        this.objectMapper = objectMapper;
        this.yahooBaseUrl = yahooBaseUrl.endsWith("/") ? yahooBaseUrl.substring(0, yahooBaseUrl.length() - 1) : yahooBaseUrl;
        this.cookieManager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        this.httpClient = HttpClient.newBuilder()
            .cookieHandler(this.cookieManager)
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    }

    public ChartHistoryResult fetchDailyHistory(String symbol) {
        String sym = symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
        if (sym.isBlank()) {
            return new ChartHistoryResult(sym, null, null, null, null, null, null, null, List.of(), Instant.now(), null, "Blank symbol");
        }
        String yahooSym = sym.contains(".") ? sym : sym + ".NS";
        String encoded = URLEncoder.encode(yahooSym, StandardCharsets.UTF_8);
        String path = "/v8/finance/chart/" + encoded + "?interval=1d&range=1y";

        String[] hosts = new String[]{"https://query2.finance.yahoo.com", yahooBaseUrl};
        List<String> errors = new ArrayList<>();
        for (String host : hosts) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(host + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 200) {
                    Optional<ChartHistoryResult> parsed = parseChartHistory(sym, resp.body(), Instant.now());
                    if (parsed.isPresent()) {
                        return parsed.get();
                    }
                    errors.add(host + " returned empty chart candles");
                } else {
                    errors.add(host + " returned HTTP " + resp.statusCode());
                }
            } catch (Exception ex) {
                errors.add(host + " error: " + ex.getMessage());
            }
        }
        String joinedErr = String.join("; ", errors);
        log.debug("Yahoo daily chart history failed for {}: {}", sym, joinedErr);
        return new ChartHistoryResult(sym, null, null, null, null, null, null, null, List.of(), Instant.now(), null, joinedErr);
    }

    public AnalystTargetConsensus fetchAnalystTargets(String symbol) {
        String sym = symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
        if (sym.isBlank()) {
            return new AnalystTargetConsensus(null, null, null, null, null, Instant.now(), null, "Blank symbol");
        }
        if (crumbBlocked && Duration.between(crumbLoadedAt, Instant.now()).compareTo(Duration.ofMinutes(10)) < 0) {
            return new AnalystTargetConsensus(null, null, null, null, null, Instant.now(), null, "Yahoo quoteSummary crumb blocked (HTTP 401/403)");
        }
        try {
            String currentCrumb = ensureCrumb();
            if (currentCrumb == null) {
                return new AnalystTargetConsensus(null, null, null, null, null, Instant.now(), null, "Yahoo crumb unavailable on this host");
            }
            String yahooSym = sym.contains(".") ? sym : sym + ".NS";
            String encoded = URLEncoder.encode(yahooSym, StandardCharsets.UTF_8);
            String url = yahooBaseUrl + "/v10/finance/quoteSummary/" + encoded
                + "?modules=financialData&crumb=" + URLEncoder.encode(currentCrumb, StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .GET()
                .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                crumbBlocked = true;
                crumbLoadedAt = Instant.now();
                return new AnalystTargetConsensus(null, null, null, null, null, Instant.now(), null, "Yahoo quoteSummary returned HTTP " + resp.statusCode());
            }
            if (resp.statusCode() != 200) {
                return new AnalystTargetConsensus(null, null, null, null, null, Instant.now(), null, "Yahoo quoteSummary returned HTTP " + resp.statusCode());
            }
            return parseAnalystTargets(resp.body(), Instant.now());
        } catch (Exception ex) {
            return new AnalystTargetConsensus(null, null, null, null, null, Instant.now(), null, "Yahoo quoteSummary error: " + ex.getMessage());
        }
    }

    Optional<ChartHistoryResult> parseChartHistory(String symbol, String json, Instant fetchedAt) {
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode resultArr = root.path("chart").path("result");
            if (!resultArr.isArray() || resultArr.isEmpty()) {
                return Optional.empty();
            }
            JsonNode r = resultArr.get(0);
            JsonNode meta = r.path("meta");
            JsonNode timestamps = r.path("timestamp");
            JsonNode quote = r.path("indicators").path("quote").path(0);

            JsonNode opens = quote.path("open");
            JsonNode highs = quote.path("high");
            JsonNode lows = quote.path("low");
            JsonNode closes = quote.path("close");
            JsonNode volumes = quote.path("volume");

            List<DailyCandle> candles = new ArrayList<>();
            if (timestamps.isArray() && closes.isArray()) {
                int len = timestamps.size();
                for (int i = 0; i < len; i++) {
                    Double c = numberAt(closes, i);
                    Double h = numberAt(highs, i);
                    Double l = numberAt(lows, i);
                    Double o = numberAt(opens, i);
                    if (c == null || h == null || l == null || c <= 0 || h <= 0 || l <= 0) {
                        continue;
                    }
                    long epoch = timestamps.get(i).asLong(0L);
                    if (epoch <= 0) {
                        continue;
                    }
                    long vol = volumes.isArray() && i < volumes.size() && volumes.get(i).isNumber()
                        ? volumes.get(i).asLong(0L)
                        : 0L;
                    candles.add(new DailyCandle(
                        Instant.ofEpochSecond(epoch),
                        o != null && o > 0 ? o : c,
                        h,
                        l,
                        c,
                        vol
                    ));
                }
            }

            if (candles.isEmpty()) {
                return Optional.empty();
            }

            long marketEpoch = meta.path("regularMarketTime").asLong(0L);
            Instant marketTime = marketEpoch > 0 ? Instant.ofEpochSecond(marketEpoch) : null;
            String rawEx = textOrNull(meta, "fullExchangeName");
            if (rawEx == null) rawEx = textOrNull(meta, "exchangeName");
            String exchange = "NSI".equals(rawEx) ? "NSE" : rawEx;

            BigDecimal prevClose = decimalOrNull(meta, "previousClose");
            if (prevClose == null && candles.size() >= 2) {
                prevClose = BigDecimal.valueOf(candles.get(candles.size() - 2).close())
                    .setScale(2, RoundingMode.HALF_UP);
            }

            return Optional.of(new ChartHistoryResult(
                symbol.toUpperCase(Locale.ROOT),
                exchange,
                textOrNull(meta, "currency"),
                decimalOrNull(meta, "regularMarketPrice"),
                prevClose,
                decimalOrNull(meta, "fiftyTwoWeekLow"),
                decimalOrNull(meta, "fiftyTwoWeekHigh"),
                marketTime,
                candles,
                fetchedAt,
                "Yahoo Finance Chart API (v8/1d/1y)",
                null
            ));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    AnalystTargetConsensus parseAnalystTargets(String json, Instant fetchedAt) {
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode res = root.path("quoteSummary").path("result");
            if (!res.isArray() || res.isEmpty()) {
                return new AnalystTargetConsensus(null, null, null, null, null, fetchedAt, null, "No financialData in Yahoo quoteSummary");
            }
            JsonNode fin = res.get(0).path("financialData");
            BigDecimal mean = rawDecimal(fin, "targetMeanPrice");
            BigDecimal low = rawDecimal(fin, "targetLowPrice");
            BigDecimal high = rawDecimal(fin, "targetHighPrice");
            Integer opinions = rawInt(fin, "numberOfAnalystOpinions");
            String recKey = textOrNull(fin, "recommendationKey");
            if (mean == null && low == null && high == null) {
                return new AnalystTargetConsensus(null, null, null, opinions, recKey, fetchedAt, null, "No analyst target price published for symbol");
            }
            return new AnalystTargetConsensus(
                mean,
                low,
                high,
                opinions,
                recKey,
                fetchedAt,
                "Yahoo Finance Analyst Consensus (quoteSummary/financialData)",
                null
            );
        } catch (Exception ex) {
            return new AnalystTargetConsensus(null, null, null, null, null, fetchedAt, null, "Failed to parse Yahoo financialData: " + ex.getMessage());
        }
    }

    private synchronized String ensureCrumb() {
        if (crumb != null && !crumb.isBlank() && Duration.between(crumbLoadedAt, Instant.now()).compareTo(Duration.ofMinutes(30)) < 0) {
            return crumb;
        }
        try {
            cookieManager.getCookieStore().removeAll();
            HttpRequest cReq = HttpRequest.newBuilder(URI.create("https://fc.yahoo.com/"))
                .timeout(Duration.ofSeconds(6))
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();
            httpClient.send(cReq, HttpResponse.BodyHandlers.discarding());
            HttpRequest gReq = HttpRequest.newBuilder(URI.create(yahooBaseUrl + "/v1/test/getcrumb"))
                .timeout(Duration.ofSeconds(6))
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();
            HttpResponse<String> resp = httpClient.send(gReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200) {
                String b = resp.body().trim();
                if (!b.isEmpty() && b.length() < 64 && !b.contains("{") && !b.contains("<")) {
                    crumb = b;
                    crumbLoadedAt = Instant.now();
                    crumbBlocked = false;
                    return crumb;
                }
            }
        } catch (Exception ignored) {}
        crumb = null;
        crumbLoadedAt = Instant.now();
        crumbBlocked = true;
        return null;
    }

    private static Double numberAt(JsonNode arr, int idx) {
        if (!arr.isArray() || idx >= arr.size()) return null;
        JsonNode n = arr.get(idx);
        return (n != null && n.isNumber() && Double.isFinite(n.asDouble())) ? n.asDouble() : null;
    }

    private static BigDecimal decimalOrNull(JsonNode node, String field) {
        JsonNode n = node.path(field);
        return (n.isNumber() && Double.isFinite(n.asDouble()))
            ? BigDecimal.valueOf(n.asDouble()).setScale(2, RoundingMode.HALF_UP)
            : null;
    }

    private static BigDecimal rawDecimal(JsonNode node, String field) {
        JsonNode n = node.path(field);
        if (n.isObject()) n = n.path("raw");
        return (n.isNumber() && Double.isFinite(n.asDouble()))
            ? BigDecimal.valueOf(n.asDouble()).setScale(2, RoundingMode.HALF_UP)
            : null;
    }

    private static Integer rawInt(JsonNode node, String field) {
        JsonNode n = node.path(field);
        if (n.isObject()) n = n.path("raw");
        return n.isNumber() ? n.asInt() : null;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode n = node.path(field);
        if (n.isMissingNode() || n.isNull()) return null;
        String t = n.asText("").trim();
        return (t.isEmpty() || "none".equalsIgnoreCase(t) || "null".equalsIgnoreCase(t)) ? null : t;
    }
}
