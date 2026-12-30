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
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Optional;

/**
 * Fetches official equity quote, VWAP, 52-week range, circuit limits, and
 * exchange P/E metadata from NSE India (nseindia.com/api/quote-equity).
 * Never guesses missing values; captures exact failure reasons when blocked or unavailable.
 */
@Component
public class NseQuoteClient {
    private static final Logger log = LoggerFactory.getLogger(NseQuoteClient.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter NSE_TIME_FMT =
        DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm:ss", Locale.ENGLISH);
    private static final Duration COOKIE_TTL = Duration.ofMinutes(12);
    private static final String USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    public record NseQuoteSnapshot(
        String symbol,
        String companyName,
        String industry,
        String sectorIndex,
        BigDecimal lastPrice,
        BigDecimal previousClose,
        BigDecimal change,
        BigDecimal changePercent,
        BigDecimal vwap,
        BigDecimal dayLow,
        BigDecimal dayHigh,
        BigDecimal week52Low,
        BigDecimal week52High,
        String week52MinDate,
        String week52MaxDate,
        BigDecimal lowerCircuit,
        BigDecimal upperCircuit,
        Double symbolPe,
        Double sectorPe,
        Instant marketTime,
        Instant fetchedAt,
        String source
    ) {}

    public record FetchOutcome(NseQuoteSnapshot data, String errorReason) {
        public boolean isOk() {
            return data != null;
        }
    }

    private final ObjectMapper objectMapper;
    private final String nseBaseUrl;
    private final CookieManager cookieManager;
    private final HttpClient httpClient;
    private volatile Instant cookiesLoadedAt = Instant.EPOCH;

    public NseQuoteClient(
        ObjectMapper objectMapper,
        @Value("${market-data.nse-base-url:https://www.nseindia.com}") String nseBaseUrl
    ) {
        this.objectMapper = objectMapper;
        this.nseBaseUrl = nseBaseUrl.endsWith("/") ? nseBaseUrl.substring(0, nseBaseUrl.length() - 1) : nseBaseUrl;
        this.cookieManager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        this.httpClient = HttpClient.newBuilder()
            .cookieHandler(this.cookieManager)
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    }

    public FetchOutcome fetchQuote(String symbol) {
        String sym = symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
        if (sym.isBlank()) {
            return new FetchOutcome(null, "NSE quote skipped: blank symbol.");
        }
        try {
            ensureSessionCookies(false);
            HttpResponse<String> resp = sendQuoteRequest(sym);
            if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                ensureSessionCookies(true);
                resp = sendQuoteRequest(sym);
            }
            if (resp.statusCode() != 200) {
                return new FetchOutcome(null, "NSE India returned HTTP " + resp.statusCode());
            }
            Optional<NseQuoteSnapshot> parsed = parseQuoteJson(sym, resp.body(), Instant.now());
            if (parsed.isEmpty()) {
                return new FetchOutcome(null, "NSE India returned no priceInfo for " + sym);
            }
            return new FetchOutcome(parsed.get(), null);
        } catch (Exception ex) {
            log.debug("NSE India quote fetch failed for {}: {}", sym, ex.getMessage());
            return new FetchOutcome(null, "NSE India error: " + ex.getMessage());
        }
    }

    Optional<NseQuoteSnapshot> parseQuoteJson(String symbol, String json, Instant fetchedAt) {
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode info = root.path("info");
            JsonNode metadata = root.path("metadata");
            JsonNode priceInfo = root.path("priceInfo");
            if (priceInfo.isMissingNode() || !priceInfo.isObject()) {
                return Optional.empty();
            }
            BigDecimal lastPrice = decimalOrNull(priceInfo, "lastPrice");
            if (lastPrice == null) {
                return Optional.empty();
            }

            BigDecimal previousClose = decimalOrNull(priceInfo, "previousClose");
            BigDecimal change = decimalOrNull(priceInfo, "change");
            if (change == null && previousClose != null) {
                change = lastPrice.subtract(previousClose).setScale(2, RoundingMode.HALF_UP);
            }
            BigDecimal pChange = decimalOrNull(priceInfo, "pChange");
            if (pChange == null && change != null && previousClose != null && previousClose.signum() > 0) {
                pChange = change.multiply(BigDecimal.valueOf(100)).divide(previousClose, 2, RoundingMode.HALF_UP);
            }

            JsonNode intra = priceInfo.path("intraDayHighLow");
            JsonNode weekHL = priceInfo.path("weekHighLow");

            return Optional.of(new NseQuoteSnapshot(
                symbol.toUpperCase(Locale.ROOT),
                textOrNull(info, "companyName"),
                textOrNull(metadata, "industry"),
                textOrNull(metadata, "pdSectorInd"),
                lastPrice,
                previousClose,
                change,
                pChange,
                decimalOrNull(priceInfo, "vwap"),
                decimalOrNull(intra, "min"),
                decimalOrNull(intra, "max"),
                decimalOrNull(weekHL, "min"),
                decimalOrNull(weekHL, "max"),
                textOrNull(weekHL, "minDate"),
                textOrNull(weekHL, "maxDate"),
                decimalOrNull(priceInfo, "lowerCP"),
                decimalOrNull(priceInfo, "upperCP"),
                doubleOrNull(metadata, "pdSymbolPe"),
                doubleOrNull(metadata, "pdSectorPe"),
                parseNseTime(textOrNull(metadata, "lastUpdateTime")),
                fetchedAt,
                "NSE India (nseindia.com)"
            ));
        } catch (Exception ex) {
            log.debug("Unable to parse NSE quote JSON for {}: {}", symbol, ex.getMessage());
            return Optional.empty();
        }
    }

    private synchronized void ensureSessionCookies(boolean force) throws Exception {
        if (!force && Duration.between(cookiesLoadedAt, Instant.now()).compareTo(COOKIE_TTL) < 0
            && !cookieManager.getCookieStore().getCookies().isEmpty()) {
            return;
        }
        cookieManager.getCookieStore().removeAll();
        HttpRequest warmReq = HttpRequest.newBuilder(URI.create(nseBaseUrl + "/"))
            .timeout(Duration.ofSeconds(6))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .GET()
            .build();
        httpClient.send(warmReq, HttpResponse.BodyHandlers.discarding());
        cookiesLoadedAt = Instant.now();
    }

    private HttpResponse<String> sendQuoteRequest(String symbol) throws Exception {
        String encoded = URLEncoder.encode(symbol, StandardCharsets.UTF_8);
        URI uri = URI.create(nseBaseUrl + "/api/quote-equity?symbol=" + encoded);
        HttpRequest req = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(7))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Referer", nseBaseUrl + "/get-quotes/equity?symbol=" + encoded)
            .GET()
            .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static Instant parseNseTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(raw.trim(), NSE_TIME_FMT).atZone(IST).toInstant();
        } catch (Exception ex) {
            return null;
        }
    }

    private static BigDecimal decimalOrNull(JsonNode node, String field) {
        JsonNode c = node.path(field);
        if (c.isMissingNode() || c.isNull()) return null;
        if (c.isNumber()) return BigDecimal.valueOf(c.asDouble()).setScale(2, RoundingMode.HALF_UP);
        if (c.isTextual()) {
            String txt = c.asText().replace(",", "").trim();
            if (txt.isEmpty() || txt.equals("-") || txt.equalsIgnoreCase("NA")) return null;
            try {
                return new BigDecimal(txt).setScale(2, RoundingMode.HALF_UP);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Double doubleOrNull(JsonNode node, String field) {
        JsonNode c = node.path(field);
        if (c.isMissingNode() || c.isNull()) return null;
        if (c.isNumber()) return c.asDouble();
        if (c.isTextual()) {
            String txt = c.asText().replace(",", "").trim();
            if (txt.isEmpty() || txt.equals("-") || txt.equalsIgnoreCase("NA")) return null;
            try {
                return Double.parseDouble(txt);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode c = node.path(field);
        if (c.isMissingNode() || c.isNull()) return null;
        String t = c.asText("").trim();
        return (t.isEmpty() || t.equals("-") || t.equalsIgnoreCase("null")) ? null : t;
    }
}
