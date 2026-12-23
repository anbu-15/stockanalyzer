package in.livetrade.marketdata;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

public interface MarketDataProvider {
    int refreshAll(Consumer<List<MarketTick>> batchConsumer);

    int enrichTopStocks(int maxStocks, Consumer<List<MarketTick>> batchConsumer);

    Optional<MarketTick> fetchQuote(String symbol);

    Optional<StockEvaluation> evaluateSymbol(String symbol);

    List<StockMeta> universe();

    int universeSize();

    Double marketMedianPe();

    Map<String, Double> sectorPeBenchmarks();

    String providerName();

    String universeSource();

    default String lastError() {
        return null;
    }
}
