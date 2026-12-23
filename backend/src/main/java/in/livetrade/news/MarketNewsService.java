package in.livetrade.news;

import in.livetrade.holdings.HoldingEntity;
import in.livetrade.holdings.HoldingRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class MarketNewsService {
    private static final Logger log = LoggerFactory.getLogger(MarketNewsService.class);
    private static final String USER_AGENT = "Mozilla/5.0 (compatible; LiveTradeMonitor/1.0)";
    private static final int MAX_ALERTS = 60;

    private record FeedSource(String label, String url) {}

    private static final List<FeedSource> FEEDS = List.of(
        new FeedSource("Economic Times Stocks", "https://economictimes.indiatimes.com/markets/stocks/rssfeeds/2146842.cms"),
        new FeedSource("Economic Times Markets", "https://economictimes.indiatimes.com/markets/rssfeeds/1977021501.cms"),
        new FeedSource("Livemint Markets", "https://www.livemint.com/rss/markets"),
        new FeedSource("Google News India Markets", "https://news.google.com/rss/search?q=(Nifty+OR+Sensex+OR+NSE+OR+crude+oil+OR+RBI+OR+war)+when:2d&hl=en-IN&gl=IN&ceid=IN:en")
    );

    private final HttpClient httpClient;
    private final HoldingRepository holdingRepository;
    private final NewsImpactAnalyzer analyzer;
    private final SimpMessagingTemplate messaging;
    private final long pollIntervalMs;

    private final Set<String> seenIds = ConcurrentHashMap.newKeySet();
    private volatile List<NewsAlert> latestAlerts = List.of();
    private volatile Instant lastChecked;
    private volatile String lastError;
    private volatile boolean initialLoadDone = false;
    private final AtomicBoolean refreshing = new AtomicBoolean(false);

    public MarketNewsService(
        HoldingRepository holdingRepository,
        NewsImpactAnalyzer analyzer,
        SimpMessagingTemplate messaging,
        @Value("${market-data.news-poll-interval-ms:60000}") long pollIntervalMs
    ) {
        this.holdingRepository = holdingRepository;
        this.analyzer = analyzer;
        this.messaging = messaging;
        this.pollIntervalMs = pollIntervalMs;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    }

    @Scheduled(fixedDelayString = "${market-data.news-poll-interval-ms:60000}", initialDelay = 2500)
    public void scheduledRefresh() {
        refreshNow();
    }

    public List<NewsAlert> refreshNow() {
        if (!refreshing.compareAndSet(false, true)) {
            return latestAlerts;
        }
        try {
            List<HoldingEntity> holdings = holdingRepository.findAllByOrderBySymbolAsc();
            Map<String, NewsAlert> deduped = new LinkedHashMap<>();
            int failedFeeds = 0;

            for (FeedSource feed : FEEDS) {
                try {
                    List<NewsAlert> parsed = fetchRss(feed, holdings);
                    for (NewsAlert alert : parsed) {
                        deduped.putIfAbsent(alert.id(), alert);
                    }
                } catch (Exception ex) {
                    failedFeeds++;
                    log.warn("News feed {} failed: {}", feed.label(), ex.getMessage());
                }
            }

            List<NewsAlert> sorted = deduped.values().stream()
                .sorted(Comparator.comparing(NewsAlert::publishedAt).reversed())
                .limit(MAX_ALERTS)
                .toList();

            List<NewsAlert> newlyArrived = new ArrayList<>();
            for (NewsAlert a : sorted) {
                if (seenIds.add(a.id()) && initialLoadDone) {
                    newlyArrived.add(a);
                }
            }

            if (!sorted.isEmpty()) {
                this.latestAlerts = sorted;
            }
            this.lastChecked = Instant.now();
            this.lastError = (failedFeeds == FEEDS.size()) ? "All live news RSS feeds failed." : null;
            this.initialLoadDone = true;

            if (!newlyArrived.isEmpty()) {
                log.info("Detected {} new live market news alert(s); broadcasting via WebSocket.", newlyArrived.size());
                messaging.convertAndSend("/topic/market-news", newlyArrived);
            } else {
                log.debug("Polled {} live market news items ({} feeds failed).", sorted.size(), failedFeeds);
            }
            return this.latestAlerts;
        } finally {
            refreshing.set(false);
        }
    }

    public List<NewsAlert> latestAlerts() {
        return latestAlerts;
    }

    public Instant lastChecked() {
        return lastChecked;
    }

    public String lastError() {
        return lastError;
    }

    public int pollIntervalSeconds() {
        return (int) Math.max(10L, Math.round(pollIntervalMs / 1000.0));
    }

    private List<NewsAlert> fetchRss(FeedSource feed, List<HoldingEntity> holdings) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(feed.url()))
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/rss+xml,application/xml,text/xml,*/*")
            .GET()
            .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + resp.statusCode());
        }

        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        Document doc = builder.parse(new ByteArrayInputStream(resp.body().getBytes(StandardCharsets.UTF_8)));

        NodeList items = doc.getElementsByTagName("item");
        List<NewsAlert> out = new ArrayList<>();
        int maxPerFeed = 20;
        for (int i = 0; i < items.getLength() && out.size() < maxPerFeed; i++) {
            Element el = (Element) items.item(i);
            String title = cleanHtml(textTag(el, "title"));
            if (title.isBlank()) continue;

            String link = textTag(el, "link").trim();
            String rawDesc = cleanHtml(textTag(el, "description"));
            String sourceTag = cleanHtml(textTag(el, "source"));
            String source = !sourceTag.isBlank() ? sourceTag : feed.label();

            // Google News appends " - Publisher" to title; trim redundant suffix if source matches.
            if (!sourceTag.isBlank() && title.endsWith(" - " + sourceTag)) {
                title = title.substring(0, title.length() - (" - " + sourceTag).length()).trim();
            }

            // Avoid repeating the title verbatim as Google News description.
            String summary = rawDesc;
            if (summary.equalsIgnoreCase(title) || summary.toLowerCase(Locale.ROOT).startsWith(title.toLowerCase(Locale.ROOT))) {
                summary = "";
            }
            if (summary.length() > 260) {
                summary = summary.substring(0, 257).trim() + "…";
            }

            Instant publishedAt = parsePubDate(textTag(el, "pubDate"));
            String id = hashId(title.toLowerCase(Locale.ROOT));
            out.add(analyzer.analyze(id, title, summary, source, link, publishedAt, holdings));
        }
        return out;
    }

    private static String textTag(Element parent, String tag) {
        NodeList nl = parent.getElementsByTagName(tag);
        if (nl.getLength() == 0) return "";
        String content = nl.item(0).getTextContent();
        return content != null ? content : "";
    }

    private static String cleanHtml(String raw) {
        if (raw == null || raw.isBlank()) return "";
        return raw
            .replaceAll("<[^>]+>", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
            .replaceAll("\\s+", " ")
            .trim();
    }

    private static Instant parsePubDate(String raw) {
        if (raw == null || raw.isBlank()) return Instant.now();
        try {
            return ZonedDateTime.parse(raw.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (Exception ex) {
            return Instant.now();
        }
    }

    private static String hashId(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (Exception ex) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
