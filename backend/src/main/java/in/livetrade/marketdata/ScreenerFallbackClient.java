package in.livetrade.marketdata;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight, crumb-free fallback for Indian equity ratios (P/E, P/B, ROCE, ROE,
 * Market Cap, Sales/Profit Growth, Promoter Holding) when cloud IPs hit Yahoo 401.
 */
@Component
public class ScreenerFallbackClient {
    private static final Logger log = LoggerFactory.getLogger(ScreenerFallbackClient.class);
    private static final String USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final Pattern TOP_RATIOS = Pattern.compile("<ul id=\"top-ratios\">(.*?)</ul>", Pattern.DOTALL);
    private static final Pattern RATIO_ITEM = Pattern.compile(
        "<span class=\"name\">\\s*(.*?)\\s*</span>.*?<span class=\"nowrap value\">(.*?)</span>\\s*</li>",
        Pattern.DOTALL
    );
    private static final Pattern NUMBER_VAL = Pattern.compile("(-?[0-9,]+(?:\\.[0-9]+)?)");
    private static final Pattern SALES_TABLE = Pattern.compile("Compounded Sales Growth(.*?)</table>", Pattern.DOTALL);
    private static final Pattern PROFIT_TABLE = Pattern.compile("Compounded Profit Growth(.*?)</table>", Pattern.DOTALL);
    private static final Pattern PROMOTER_META = Pattern.compile("Promoter Holding:\\s*([0-9]+(?:\\.[0-9]+)?)%", Pattern.CASE_INSENSITIVE);

    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(8))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();

    public record ScreenerMetrics(
        Long marketCap,
        Double trailingPe,
        Double priceToBook,
        Double dividendYield,
        Double roce,
        Double roe,
        Double revenueGrowth,
        Double earningsGrowth,
        Double heldByInsiders
    ) {}

    public Optional<ScreenerMetrics> fetch(String symbol, BigDecimal currentPrice) {
        String encoded = URLEncoder.encode(symbol, StandardCharsets.UTF_8);
        Optional<String> htmlOpt = fetchPage("https://www.screener.in/company/" + encoded + "/consolidated/");
        if (htmlOpt.isEmpty()) {
            htmlOpt = fetchPage("https://www.screener.in/company/" + encoded + "/");
        }
        if (htmlOpt.isEmpty()) {
            return Optional.empty();
        }
        String html = htmlOpt.get();
        Matcher ul = TOP_RATIOS.matcher(html);
        if (!ul.find()) {
            return Optional.empty();
        }

        Long marketCap = null;
        Double pe = null;
        Double bookValue = null;
        Double divYield = null;
        Double roce = null;
        Double roe = null;

        Matcher items = RATIO_ITEM.matcher(ul.group(1));
        while (items.find()) {
            String name = stripTags(items.group(1));
            Double num = firstNumber(stripTags(items.group(2)));
            if (num == null) continue;
            switch (name) {
                case "Market Cap" -> marketCap = Math.round(num * 1e7);
                case "Stock P/E" -> pe = round2(num);
                case "Book Value" -> bookValue = num;
                case "Dividend Yield" -> divYield = num / 100.0;
                case "ROCE" -> roce = num / 100.0;
                case "ROE" -> roe = num / 100.0;
                default -> {}
            }
        }

        Double pb = (currentPrice != null && bookValue != null && bookValue > 0)
            ? round2(currentPrice.doubleValue() / bookValue)
            : null;
        Double salesGrowth = extractGrowth(html, SALES_TABLE);
        Double profitGrowth = extractGrowth(html, PROFIT_TABLE);

        Double promoter = null;
        Matcher pm = PROMOTER_META.matcher(html);
        if (pm.find()) {
            try {
                promoter = Double.parseDouble(pm.group(1)) / 100.0;
            } catch (NumberFormatException ignored) {}
        }

        if (pe == null && roe == null && roce == null && pb == null) {
            return Optional.empty();
        }
        return Optional.of(new ScreenerMetrics(
            marketCap, pe, pb, divYield, roce, roe, salesGrowth, profitGrowth, promoter
        ));
    }

    private Optional<String> fetchPage(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml")
                .GET()
                .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200 && resp.body() != null && resp.body().contains("top-ratios")) {
                return Optional.of(resp.body());
            }
        } catch (Exception ex) {
            log.debug("Screener fetch failed for {}: {}", url, ex.getMessage());
        }
        return Optional.empty();
    }

    private static Double extractGrowth(String html, Pattern tablePattern) {
        Matcher tm = tablePattern.matcher(html);
        if (!tm.find()) return null;
        String text = stripTags(tm.group(1));
        Double val = matchLabelPct(text, "TTM:");
        if (val == null) val = matchLabelPct(text, "3 Years:");
        if (val == null) val = matchLabelPct(text, "5 Years:");
        return val != null ? val / 100.0 : null;
    }

    private static Double matchLabelPct(String text, String label) {
        int idx = text.indexOf(label);
        if (idx < 0) return null;
        String sub = text.substring(idx + label.length());
        Matcher m = Pattern.compile("\\s*(-?[0-9]+(?:\\.[0-9]+)?)%").matcher(sub);
        if (m.find()) {
            try {
                return Double.parseDouble(m.group(1));
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static Double firstNumber(String text) {
        Matcher m = NUMBER_VAL.matcher(text);
        if (!m.find()) return null;
        try {
            return Double.parseDouble(m.group(1).replace(",", ""));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String stripTags(String html) {
        return html.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
