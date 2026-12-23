package in.livetrade.marketdata;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class MarketStreamService {
    private final MarketDataProvider provider;
    private final SimpMessagingTemplate messaging;
    private final long pollIntervalMs;
    private final int enrichTopCount;
    private final Map<String, MarketTick> latestBySymbol = new ConcurrentHashMap<>();
    private final AtomicBoolean syncInProgress = new AtomicBoolean(false);
    private final AtomicBoolean enrichInProgress = new AtomicBoolean(false);
    private volatile Instant lastUpdated;

    public MarketStreamService(
        MarketDataProvider provider,
        SimpMessagingTemplate messaging,
        @Value("${market-data.poll-interval-ms:90000}") long pollIntervalMs,
        @Value("${market-data.enrich-top-count:80}") int enrichTopCount
    ) {
        this.provider = provider;
        this.messaging = messaging;
        this.pollIntervalMs = pollIntervalMs;
        this.enrichTopCount = enrichTopCount;
    }

    @Scheduled(fixedDelayString = "${market-data.poll-interval-ms:90000}", initialDelay = 1000)
    public void publish() {
        if (!syncInProgress.compareAndSet(false, true)) {
            return;
        }
        try {
            provider.refreshAll(batch -> {
                batch.forEach(t -> latestBySymbol.put(t.symbol(), t));
                this.lastUpdated = Instant.now();
                messaging.convertAndSend("/topic/market-batch", batch);
            });
        } finally {
            syncInProgress.set(false);
        }

        // Kick off background fundamental enrichment for top large-caps without blocking the quote loop.
        if (enrichTopCount > 0 && enrichInProgress.compareAndSet(false, true)) {
            Thread enrichThread = new Thread(() -> {
                try {
                    provider.enrichTopStocks(enrichTopCount, batch -> {
                        batch.forEach(t -> latestBySymbol.put(t.symbol(), t));
                        this.lastUpdated = Instant.now();
                        messaging.convertAndSend("/topic/market-batch", batch);
                    });
                } finally {
                    enrichInProgress.set(false);
                }
            }, "yf-fundamentals-enricher");
            enrichThread.setDaemon(true);
            enrichThread.start();
        }
    }

    public List<MarketTick> latestTicks() {
        List<StockMeta> universe = provider.universe();
        if (universe.isEmpty()) {
            return List.copyOf(latestBySymbol.values());
        }
        return universe.stream()
            .map(m -> latestBySymbol.get(m.symbol()))
            .filter(Objects::nonNull)
            .map(MarketTick::compactCopy)
            .toList();
    }

    public Optional<MarketTick> fetchQuote(String symbol) {
        Optional<MarketTick> quote = provider.fetchQuote(symbol);
        quote.ifPresent(t -> {
            MarketTick compact = t.compactCopy();
            latestBySymbol.put(compact.symbol(), compact);
            messaging.convertAndSend("/topic/market-batch", List.of(compact));
        });
        return quote;
    }

    public Optional<StockEvaluation> evaluateSymbol(String symbol) {
        return provider.evaluateSymbol(symbol);
    }

    public Map<String, Integer> signalBreakdown() {
        int buy = 0;
        int hold = 0;
        int sell = 0;
        int na = 0;
        int fundamentals = 0;
        for (MarketTick t : latestBySymbol.values()) {
            if (t.fundamentalsLoaded()) {
                fundamentals++;
            }
            String s = t.signal();
            if ("BUY".equals(s)) buy++;
            else if ("HOLD".equals(s)) hold++;
            else if ("SELL".equals(s)) sell++;
            else na++;
        }
        return Map.of(
            "buyCount", buy,
            "holdCount", hold,
            "sellCount", sell,
            "naCount", na,
            "fundamentalsLoadedCount", fundamentals
        );
    }

    public String providerName() {
        return provider.providerName();
    }

    public String universeSource() {
        return provider.universeSource();
    }

    public int universeSize() {
        return provider.universeSize();
    }

    public int loadedCount() {
        return latestBySymbol.size();
    }

    public boolean syncInProgress() {
        return syncInProgress.get();
    }

    public boolean enrichInProgress() {
        return enrichInProgress.get();
    }

    public Double marketMedianPe() {
        return provider.marketMedianPe();
    }

    public Map<String, Double> sectorPeBenchmarks() {
        return provider.sectorPeBenchmarks();
    }

    public int updateIntervalSeconds() {
        return (int) Math.max(1L, Math.round(pollIntervalMs / 1000.0));
    }

    public Instant lastUpdated() {
        return lastUpdated;
    }

    public String lastError() {
        return provider.lastError();
    }
}
