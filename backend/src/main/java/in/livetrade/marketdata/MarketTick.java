package in.livetrade.marketdata;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record MarketTick(
    String symbol,
    String name,
    String series,
    String isin,
    String exchange,
    String currency,
    String sector,
    String industry,
    BigDecimal price,
    BigDecimal previousClose,
    BigDecimal change,
    BigDecimal changePercent,
    BigDecimal dayHigh,
    BigDecimal dayLow,
    BigDecimal fiftyTwoWeekHigh,
    BigDecimal fiftyTwoWeekLow,
    BigDecimal fiftyDayAverage,
    BigDecimal twoHundredDayAverage,
    Long volume,
    Long marketCap,
    Double trailingPe,
    Double forwardPe,
    Double sectoralPe,
    String sectoralPeSource,
    Double pegRatio,
    Double priceToBook,
    Double evToEbitda,
    Double epsTtm,
    Double epsForward,
    Double dividendYield,
    Double roe,
    Double roce,
    Double roa,
    Double debtToEquity,
    Double revenueGrowth,
    Double earningsGrowth,
    Double currentRatio,
    Long freeCashflow,
    Long operatingCashflow,
    Long netIncome,
    Double operatingMargin,
    Double profitMargin,
    Double heldByInsiders,
    String analystRating,
    String businessSummary,
    boolean fundamentalsLoaded,
    String signal,
    Integer score,
    String evaluationMode,
    Instant marketTime,
    Instant timestamp,
    String source
) {
    public MarketTick withEvaluation(
        Double sectoralPe,
        String sectoralPeSource,
        Double derivedPeg,
        StockEvaluation evaluation
    ) {
        return new MarketTick(
            symbol, name, series, isin, exchange, currency, sector, industry,
            price, previousClose, change, changePercent, dayHigh, dayLow,
            fiftyTwoWeekHigh, fiftyTwoWeekLow, fiftyDayAverage, twoHundredDayAverage,
            volume, marketCap, trailingPe, forwardPe, sectoralPe, sectoralPeSource,
            pegRatio != null ? pegRatio : derivedPeg,
            priceToBook, evToEbitda, epsTtm, epsForward, dividendYield,
            roe, roce, roa, debtToEquity, revenueGrowth, earningsGrowth, currentRatio,
            freeCashflow, operatingCashflow, netIncome, operatingMargin, profitMargin,
            heldByInsiders, analystRating, businessSummary, fundamentalsLoaded,
            evaluation.signal(), evaluation.score(), evaluation.mode(),
            marketTime, timestamp, source
        );
    }

    public MarketTick compactCopy() {
        // Strip verbose businessSummary from full-market /api/ticks and WS broadcast payloads.
        if (businessSummary == null) {
            return this;
        }
        return new MarketTick(
            symbol, name, series, isin, exchange, currency, sector, industry,
            price, previousClose, change, changePercent, dayHigh, dayLow,
            fiftyTwoWeekHigh, fiftyTwoWeekLow, fiftyDayAverage, twoHundredDayAverage,
            volume, marketCap, trailingPe, forwardPe, sectoralPe, sectoralPeSource,
            pegRatio, priceToBook, evToEbitda, epsTtm, epsForward, dividendYield,
            roe, roce, roa, debtToEquity, revenueGrowth, earningsGrowth, currentRatio,
            freeCashflow, operatingCashflow, netIncome, operatingMargin, profitMargin,
            heldByInsiders, analystRating, null, fundamentalsLoaded,
            signal, score, evaluationMode,
            marketTime, timestamp, source
        );
    }
}
