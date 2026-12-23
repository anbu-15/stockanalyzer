package in.livetrade.marketdata;

public record StockMeta(
    String symbol,
    String name,
    String series,
    String isin
) {}
