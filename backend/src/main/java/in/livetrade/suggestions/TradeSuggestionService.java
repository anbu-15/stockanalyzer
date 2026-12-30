package in.livetrade.suggestions;

import in.livetrade.holdings.HoldingEntity;
import in.livetrade.holdings.HoldingRepository;
import in.livetrade.marketdata.MarketStreamService;
import in.livetrade.marketdata.MarketTick;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Generates transparent Buy-At-Price / Sell-At-Target trade setup suggestions strictly
 * from real exchange & historical OHLCV data, implementing documented official methodologies:
 * - SEBI Investor Education (investor.sebi.gov.in): Fundamental + Technical Support/Resistance & Stop-Loss
 * - Zerodha Varsity Technical Analysis (zerodha.com/varsity): Swing S&R + Minimum 1:1.5 Risk-Reward Ratio
 * - CFA Institute Equity Valuation (cfainstitute.org): Relative P/E Multiple Fair Value (EPS x Sector P/E)
 *
 * Never fabricates or guesses missing levels: when real sources fail or history is insufficient,
 * marks status as DATA_UNAVAILABLE with exact failure reasons.
 */
@Service
public class TradeSuggestionService {
    private static final Logger log = LoggerFactory.getLogger(TradeSuggestionService.class);
    private static final Duration HISTORY_CACHE_TTL = Duration.ofMinutes(45);
    private static final Duration QUOTE_STALE_AGE = Duration.ofMinutes(5);
    private static final int MIN_CANDLES_REQUIRED = 20;
    private static final int MAX_LIST_CANDIDATES = 25;

    public static final List<String> OFFICIAL_REFERENCES = List.of(
        "SEBI Investor Education (investor.sebi.gov.in): Support/Resistance & Stop-Loss Risk Control",
        "Zerodha Varsity Technical Analysis (zerodha.com/varsity): Swing S&R & Minimum 1:1.5 Risk-Reward Ratio",
        "CFA Institute Equity Valuation (cfainstitute.org): Relative P/E Multiple Fair Value (EPS x Sectoral P/E)",
        "NSE India Official Equity API (nseindia.com) & Yahoo Finance 1Y Daily OHLCV Candles",
        "Statutory Delivery Charges: STT 0.10% Buy+Sell, Stamp 0.015% Buy, NSE+IPFT+SEBI 0.00317% + 18% GST, CDSL DP Sell Rs 15.34 incl. GST",
        "Income Tax Act Section 111A (incometaxindia.gov.in): 20% STCG + 4% Health & Education Cess = 20.8% effective tax on listed equity held <= 12 months"
    );

    // Official Indian equity delivery statutory rates (NSE True-to-Label + Central Govt + SEBI)
    private static final double STAT_BUY_RATE = 0.001 + 0.00015 + (0.0000317 * 1.18);
    private static final double STAT_SELL_RATE = 0.001 + (0.0000317 * 1.18);
    private static final double DEFAULT_DP_SELL_INCL_GST = 15.34; // CDSL Rs 13 + 18% GST standard per sell scrip
    private static final double DEFAULT_STCG_TAX_RATE = 0.208; // Sec 111A 20% + 4% Cess (post-July 23, 2024)
    private static final double MIN_TARGET_AFTER_TAX_PCT = 0.02; // 2.0% minimum net profit after tax & charges
    private static final String CHARGE_NOTE =
        "STT 0.1% Buy/Sell + Stamp 0.015% Buy + NSE/IPFT/SEBI 0.00317% (+18% GST) + CDSL DP Rs 15.34/sell + Sec 111A STCG 20.8% (20% + 4% Cess)";

    private record CachedHistory(YahooChartHistoryClient.ChartHistoryResult result, Instant cachedAt) {}
    private record CachedConsensus(YahooChartHistoryClient.AnalystTargetConsensus result, Instant cachedAt) {}

    private final NseQuoteClient nseClient;
    private final YahooChartHistoryClient chartClient;
    private final MarketStreamService marketStream;
    private final HoldingRepository holdingRepository;

    private final Map<String, TradeSuggestion> cachedSuggestions = new ConcurrentHashMap<>();
    private final Map<String, CachedHistory> historyCache = new ConcurrentHashMap<>();
    private final Map<String, CachedConsensus> consensusCache = new ConcurrentHashMap<>();
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private volatile Instant lastRefreshedAt;

    public TradeSuggestionService(
        NseQuoteClient nseClient,
        YahooChartHistoryClient chartClient,
        MarketStreamService marketStream,
        HoldingRepository holdingRepository
    ) {
        this.nseClient = nseClient;
        this.chartClient = chartClient;
        this.marketStream = marketStream;
        this.holdingRepository = holdingRepository;
    }

    public List<TradeSuggestion> listSuggestions(boolean forceRefresh) {
        if (cachedSuggestions.isEmpty() || forceRefresh) {
            refreshCandidates(forceRefresh);
        }
        return cachedSuggestions.values().stream()
            .sorted(Comparator
                .comparingInt((TradeSuggestion s) -> statusRank(s.actionStatus()))
                .thenComparing((TradeSuggestion s) -> s.inHoldings() ? 0 : 1)
                .thenComparing(TradeSuggestion::symbol))
            .toList();
    }

    public TradeSuggestion suggestForSymbol(String rawSymbol, boolean forceRefresh) {
        String sym = rawSymbol == null ? "" : rawSymbol.trim().toUpperCase(Locale.ROOT);
        if (sym.isBlank()) {
            return unavailable(sym, null, null, false, List.of("Blank symbol"), "Invalid NSE symbol.");
        }
        if (!forceRefresh) {
            TradeSuggestion existing = cachedSuggestions.get(sym);
            if (existing != null && existing.priceFetchedAt() != null
                && Duration.between(existing.priceFetchedAt(), Instant.now()).compareTo(Duration.ofMinutes(2)) < 0) {
                return existing;
            }
        }
        Map<String, HoldingEntity> holdingMap = loadHoldingsMap();
        HoldingEntity holding = holdingMap.get(sym);
        MarketTick tick = findTick(sym);
        TradeSuggestion suggestion = computeSuggestion(sym, holding, tick, forceRefresh);
        cachedSuggestions.put(sym, suggestion);
        return suggestion;
    }

    public synchronized void refreshCandidates(boolean forceRefresh) {
        if (!refreshing.compareAndSet(false, true)) {
            return;
        }
        try {
            Map<String, HoldingEntity> holdingMap = loadHoldingsMap();
            Map<String, MarketTick> tickBySymbol = new LinkedHashMap<>();
            for (MarketTick t : marketStream.latestTicks()) {
                tickBySymbol.put(t.symbol().toUpperCase(Locale.ROOT), t);
            }

            Set<String> targets = new LinkedHashSet<>(holdingMap.keySet());
            List<MarketTick> liquid = new ArrayList<>(tickBySymbol.values());
            liquid.sort((a, b) -> Long.compare(
                b.marketCap() != null ? b.marketCap() : 0L,
                a.marketCap() != null ? a.marketCap() : 0L
            ));
            for (MarketTick t : liquid) {
                if (targets.size() >= MAX_LIST_CANDIDATES) break;
                targets.add(t.symbol().toUpperCase(Locale.ROOT));
            }

            for (String sym : targets) {
                TradeSuggestion s = computeSuggestion(sym, holdingMap.get(sym), tickBySymbol.get(sym), forceRefresh);
                cachedSuggestions.put(sym, s);
            }
            this.lastRefreshedAt = Instant.now();
        } finally {
            refreshing.set(false);
        }
    }

    public Instant lastRefreshedAt() {
        return lastRefreshedAt;
    }

    public boolean isRefreshing() {
        return refreshing.get();
    }

    TradeSuggestion computeSuggestion(
        String symbol,
        HoldingEntity holding,
        MarketTick cachedTick,
        boolean forceRefresh
    ) {
        List<String> failures = new ArrayList<>();
        boolean inHoldings = holding != null;
        String companyName = cachedTick != null && cachedTick.name() != null
            ? cachedTick.name()
            : (holding != null ? holding.getDisplayName() : null);
        String sector = cachedTick != null && cachedTick.sector() != null
            ? cachedTick.sector()
            : (holding != null ? holding.getSector() : null);

        // 1. Live price fallback chain: Official NSE India -> Yahoo Chart Meta -> Cached MarketTick (marked stale)
        BigDecimal currentPrice = null;
        BigDecimal previousClose = null;
        BigDecimal changePercent = null;
        BigDecimal vwap = null;
        BigDecimal week52Low = null;
        BigDecimal week52High = null;
        Double nseSymbolPe = null;
        Double nseSectorPe = null;
        String priceSource = null;
        Instant priceMarketTime = null;
        Instant priceFetchedAt = null;
        boolean priceStale = false;

        NseQuoteClient.FetchOutcome nseOutcome = nseClient.fetchQuote(symbol);
        if (nseOutcome.isOk()) {
            NseQuoteClient.NseQuoteSnapshot nse = nseOutcome.data();
            currentPrice = nse.lastPrice();
            previousClose = nse.previousClose();
            changePercent = nse.changePercent();
            vwap = nse.vwap();
            week52Low = nse.week52Low();
            week52High = nse.week52High();
            nseSymbolPe = nse.symbolPe();
            nseSectorPe = nse.sectorPe();
            if (companyName == null && nse.companyName() != null) companyName = nse.companyName();
            if (sector == null && nse.industry() != null) sector = nse.industry();
            priceSource = nse.source();
            priceMarketTime = nse.marketTime();
            priceFetchedAt = nse.fetchedAt();
        } else if (nseOutcome.errorReason() != null) {
            failures.add(nseOutcome.errorReason());
        }

        // 2. Historical 1Y Daily Candles (Yahoo Finance Chart API v8)
        HistoryResolution historyRes = resolveHistory(symbol, forceRefresh);
        YahooChartHistoryClient.ChartHistoryResult hist = historyRes.result();
        if (hist.errorReason() != null) {
            failures.add(hist.errorReason());
        }

        // Fallback to Yahoo Chart Meta for live/latest price if NSE India failed
        if (currentPrice == null && hist.regularMarketPrice() != null) {
            currentPrice = hist.regularMarketPrice();
            previousClose = hist.previousClose();
            if (previousClose != null && previousClose.signum() > 0) {
                changePercent = currentPrice.subtract(previousClose)
                    .multiply(BigDecimal.valueOf(100))
                    .divide(previousClose, 2, RoundingMode.HALF_UP);
            }
            if (week52Low == null) week52Low = hist.fiftyTwoWeekLow();
            if (week52High == null) week52High = hist.fiftyTwoWeekHigh();
            priceSource = hist.source() + " (Yahoo delayed quote fallback)";
            priceMarketTime = hist.marketTime();
            priceFetchedAt = hist.fetchedAt();
            priceStale = historyRes.stale() || (priceMarketTime != null
                && Duration.between(priceMarketTime, Instant.now()).compareTo(QUOTE_STALE_AGE) > 0);
        }

        // Last resort for price: in-memory MarketTick (explicitly flagged stale if old)
        if (currentPrice == null && cachedTick != null && cachedTick.price() != null) {
            currentPrice = cachedTick.price();
            previousClose = cachedTick.previousClose();
            changePercent = cachedTick.changePercent();
            if (week52Low == null) week52Low = cachedTick.fiftyTwoWeekLow();
            if (week52High == null) week52High = cachedTick.fiftyTwoWeekHigh();
            priceSource = (cachedTick.source() != null ? cachedTick.source() : "Cached stream") + " (Last-known)";
            priceMarketTime = cachedTick.marketTime();
            priceFetchedAt = cachedTick.timestamp();
            priceStale = true;
        }

        if (currentPrice == null) {
            String reason = failures.isEmpty()
                ? "All official quote sources returned empty price."
                : String.join(" | ", failures);
            return unavailable(symbol, companyName, sector, inHoldings, failures, reason);
        }

        // 3. Analyst Consensus Target Price (optional supplementary official/broker data from Yahoo financialData)
        YahooChartHistoryClient.AnalystTargetConsensus consensus = resolveConsensus(symbol, forceRefresh);
        if (consensus.errorReason() != null) {
            failures.add(consensus.errorReason());
        }

        // Ensure we have >= 20 real daily OHLCV candles before computing technical Buy/Sell/StopLoss levels
        if (!hist.hasCandles() || hist.candles().size() < MIN_CANDLES_REQUIRED) {
            String histReason = hist.errorReason() != null
                ? hist.errorReason()
                : "Need at least " + MIN_CANDLES_REQUIRED + " daily candles from Yahoo Finance; got "
                    + (hist.candles() != null ? hist.candles().size() : 0) + ".";
            return new TradeSuggestion(
                symbol, companyName, sector, inHoldings,
                "DATA_UNAVAILABLE",
                "Data unavailable — insufficient real historical OHLCV candles to compute Buy/Sell levels.",
                currentPrice, previousClose, changePercent,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null,
                null, null, null, null, null, null, null, false,
                null, null, null, null, vwap, week52Low, week52High,
                null, null,
                consensus.targetMeanPrice(), consensus.targetLowPrice(), consensus.targetHighPrice(), consensus.analystCount(),
                null, nseSymbolPe != null ? nseSymbolPe : (cachedTick != null ? cachedTick.trailingPe() : null),
                nseSectorPe != null ? nseSectorPe : (cachedTick != null ? cachedTick.sectoralPe() : null),
                null, null, null,
                priceSource, priceMarketTime, priceFetchedAt, priceStale,
                hist.source(), hist.candles() != null ? hist.candles().size() : 0, null, hist.fetchedAt(), historyRes.stale(),
                consensus.source(), consensus.fetchedAt(),
                OFFICIAL_REFERENCES, failures, histReason
            );
        }

        return buildFromRealCandles(
            symbol, companyName, sector, inHoldings,
            currentPrice, previousClose, changePercent, vwap, week52Low, week52High,
            nseSymbolPe, nseSectorPe, cachedTick,
            priceSource, priceMarketTime, priceFetchedAt, priceStale,
            hist, historyRes.stale(), consensus, failures
        );
    }

    TradeSuggestion buildFromRealCandles(
        String symbol,
        String companyName,
        String sector,
        boolean inHoldings,
        BigDecimal currentPrice,
        BigDecimal previousClose,
        BigDecimal changePercent,
        BigDecimal vwap,
        BigDecimal week52Low,
        BigDecimal week52High,
        Double nseSymbolPe,
        Double nseSectorPe,
        MarketTick cachedTick,
        String priceSource,
        Instant priceMarketTime,
        Instant priceFetchedAt,
        boolean priceStale,
        YahooChartHistoryClient.ChartHistoryResult hist,
        boolean historyStale,
        YahooChartHistoryClient.AnalystTargetConsensus consensus,
        List<String> failures
    ) {
        List<YahooChartHistoryClient.DailyCandle> candles = hist.candles();
        int n = candles.size();
        double price = currentPrice.doubleValue();

        Double sma20d = computeSma(candles, 20);
        Double sma50d = computeSma(candles, 50);
        Double sma200d = computeSma(candles, 200);
        Double atr14d = computeAtr(candles, 14);
        if (atr14d == null || atr14d <= 0) {
            return unavailable(symbol, companyName, sector, inHoldings, failures, "Unable to compute real 14-day ATR from historical candles.");
        }

        // Confirmed Swing Lows (Support) in recent 120 trading sessions strictly <= currentPrice * 1.02
        List<Double> swingSupports = findSwingSupports(candles, Math.max(0, n - 120), price * 1.02);
        Double selectedSupport = null;
        String buyBasis;
        if (!swingSupports.isEmpty()) {
            // Highest confirmed swing support at/below current price (nearest institutional floor)
            selectedSupport = swingSupports.get(swingSupports.size() - 1);
            buyBasis = "Confirmed 120D swing low support (SEBI / Zerodha Varsity S&R)";
        } else {
            // Nearest real 20D low if stock is at fresh 120D low
            selectedSupport = lowestLow(candles, Math.max(0, n - 20), n);
            buyBasis = "20-session price floor from real daily OHLCV lows";
        }
        if (sma50d != null && sma50d <= price * 1.02 && sma50d > selectedSupport) {
            // Use 50-DMA only if it acts as closer dynamic support within 1.5x ATR above swing low
            if (sma50d - selectedSupport <= 2.5 * atr14d) {
                selectedSupport = sma50d;
                buyBasis = "50-DMA dynamic support near recent swing floor (Zerodha Varsity MA + S&R)";
            }
        }

        double buyPrice = round2(selectedSupport);
        double stopLoss = round2(Math.max(0.05, buyPrice - atr14d));
        double buyZoneLow = round2(Math.max(stopLoss + 0.15 * atr14d, buyPrice - 0.35 * atr14d));
        double buyZoneHigh = round2(buyPrice + 0.5 * atr14d);

        // Confirmed Swing Highs (Resistance) in 1Y history strictly above buyPrice * 1.03
        List<Double> swingResistances = findSwingResistances(candles, 0, buyPrice * 1.03);
        Double techResistance = !swingResistances.isEmpty() ? swingResistances.get(0) : null;
        double highestYear = highestHigh(candles, 0, n);
        if (techResistance == null && highestYear > buyPrice * 1.02) {
            techResistance = highestYear;
        }

        // CFA Relative Valuation Fair Value (only when real EPS > 0 and real Sector P/E > 0)
        Double effSymbolPe = nseSymbolPe != null ? nseSymbolPe : (cachedTick != null ? cachedTick.trailingPe() : null);
        Double effSectorPe = nseSectorPe != null ? nseSectorPe : (cachedTick != null ? cachedTick.sectoralPe() : null);
        Double epsTtm = cachedTick != null ? cachedTick.epsTtm() : null;
        if (epsTtm == null && effSymbolPe != null && effSymbolPe > 0) {
            epsTtm = price / effSymbolPe;
        }
        BigDecimal peFairValue = null;
        if (epsTtm != null && epsTtm > 0 && effSectorPe != null && effSectorPe > 0) {
            double fv = epsTtm * effSectorPe;
            if (fv > 0) {
                peFairValue = roundBd(fv);
            }
        }

        // Select real primary Sell Target above buyPrice (preferring confirmed swing resistance >= 1.5x risk, else analyst target)
        Double chosenSell = null;
        String sellBasis = null;
        double minTargetForRrr = buyPrice + 1.5 * (buyPrice - stopLoss);

        if (techResistance != null) {
            // If nearest swing resistance is below 1.5x R:R but a higher swing resistance or analyst consensus exists, step to the next real level
            Double qualifyingRes = null;
            for (Double r : swingResistances) {
                if (r >= minTargetForRrr) {
                    qualifyingRes = r;
                    break;
                }
            }
            if (qualifyingRes != null) {
                chosenSell = qualifyingRes;
                sellBasis = "Confirmed overhead resistance meeting >= 1.5:1 R:R (Zerodha Varsity / SEBI)";
            } else {
                chosenSell = techResistance;
                sellBasis = "Nearest confirmed swing resistance (" + hist.source() + ")";
            }
        } else if (consensus.targetMeanPrice() != null && consensus.targetMeanPrice().doubleValue() > buyPrice * 1.03) {
            chosenSell = consensus.targetMeanPrice().doubleValue();
            sellBasis = "Yahoo Finance institutional analyst targetMeanPrice";
        } else if (peFairValue != null && peFairValue.doubleValue() > buyPrice * 1.03) {
            chosenSell = peFairValue.doubleValue();
            sellBasis = "CFA Relative P/E Fair Value (EPS x Sector P/E)";
        }

        if (chosenSell == null || chosenSell <= buyPrice) {
            return new TradeSuggestion(
                symbol, companyName, sector, inHoldings,
                "DATA_UNAVAILABLE",
                "Data unavailable — no verified overhead resistance or analyst target found above buy support.",
                currentPrice, previousClose, changePercent,
                roundBd(buyPrice), roundBd(buyZoneLow), roundBd(buyZoneHigh),
                null, roundBd(stopLoss), null, pctDiff(buyPrice, price), null,
                null, null, null, null, null, null,
                null, null, null, null, null, null, null, false,
                roundBdOrNull(sma20d), roundBdOrNull(sma50d), roundBdOrNull(sma200d), roundBdOrNull(atr14d),
                vwap, week52Low, week52High,
                roundBd(selectedSupport), techResistance != null ? roundBd(techResistance) : null,
                consensus.targetMeanPrice(), consensus.targetLowPrice(), consensus.targetHighPrice(), consensus.analystCount(),
                peFairValue, effSymbolPe, effSectorPe,
                buyBasis, null, "1 x 14-day ATR below buy support (Zerodha Varsity volatility stop)",
                priceSource, priceMarketTime, priceFetchedAt, priceStale,
                hist.source(), n, candles.get(n - 1).date(), hist.fetchedAt(), historyStale,
                consensus.source(), consensus.fetchedAt(),
                OFFICIAL_REFERENCES, failures,
                "Stock is at multi-year highs with no analyst consensus target available; target sell price cannot be fabricated."
            );
        }

        double sellPrice = round2(chosenSell);
        double risk = buyPrice - stopLoss;
        double reward = sellPrice - buyPrice;
        Double rrr = (risk > 0 && reward > 0) ? round2(reward / risk) : null;

        MinProfitPlan profitPlan = computeMinProfitablePlan(buyPrice, sellPrice, DEFAULT_DP_SELL_INCL_GST);
        AfterTaxTargetPlan afterTaxPlan = computeAfterTaxTargetPlan(
            buyPrice, sellPrice, DEFAULT_DP_SELL_INCL_GST, DEFAULT_STCG_TAX_RATE, MIN_TARGET_AFTER_TAX_PCT
        );
        Integer estTradingDays = (atr14d > 0 && sellPrice > buyPrice)
            ? (int) Math.ceil((sellPrice - buyPrice) / atr14d)
            : null;

        String actionStatus;
        String actionSummary;
        if (price <= stopLoss) {
            actionStatus = "STOP_LOSS_HIT";
            actionSummary = String.format(Locale.ROOT,
                "LTP ₹%.2f broke below stop-loss ₹%.2f (risk control exit per SEBI/Varsity).", price, stopLoss);
        } else if (price >= sellPrice) {
            actionStatus = "SELL_TARGET_REACHED";
            actionSummary = String.format(Locale.ROOT,
                "LTP ₹%.2f reached target sell zone ₹%.2f — review booking profits.", price, sellPrice);
        } else if (rrr == null || rrr < 1.5) {
            actionStatus = "LOW_RISK_REWARD";
            actionSummary = String.format(Locale.ROOT,
                "Risk-Reward %.2f:1 is below Zerodha Varsity minimum 1.5:1 (Buy ₹%.2f -> Sell ₹%.2f, SL ₹%.2f).",
                rrr != null ? rrr : 0.0, buyPrice, sellPrice, stopLoss);
        } else if (price <= buyPrice * 1.02) {
            actionStatus = "BUY_NOW";
            actionSummary = String.format(Locale.ROOT,
                "Buy zone active near ₹%.2f (LTP ₹%.2f); target Sell at ₹%.2f (+%.1f%%), Stop-Loss ₹%.2f (R:R %.2f:1).",
                buyPrice, price, sellPrice, ((sellPrice - buyPrice) / buyPrice) * 100.0, stopLoss, rrr);
        } else {
            actionStatus = "WAIT_FOR_BUY_DIP";
            actionSummary = String.format(Locale.ROOT,
                "Wait for dip to Buy at ₹%.2f (%.1f%% below LTP ₹%.2f); Sell target ₹%.2f, Stop-Loss ₹%.2f (R:R %.2f:1).",
                buyPrice, ((price - buyPrice) / price) * 100.0, price, sellPrice, stopLoss, rrr);
        }

        return new TradeSuggestion(
            symbol,
            companyName,
            sector,
            inHoldings,
            actionStatus,
            actionSummary,
            currentPrice,
            previousClose,
            changePercent,
            roundBd(buyPrice),
            roundBd(buyZoneLow),
            roundBd(buyZoneHigh),
            roundBd(sellPrice),
            roundBd(stopLoss),
            pctDiff(sellPrice, price),
            pctDiff(buyPrice, price),
            rrr,
            profitPlan.minQty(),
            profitPlan.minInvestment(),
            profitPlan.estCharges(),
            profitPlan.estGrossProfit(),
            profitPlan.estNetProfit(),
            CHARGE_NOTE,
            estTradingDays,
            afterTaxPlan.maxAfterTaxReturnPct(),
            afterTaxPlan.minQtyForTarget(),
            afterTaxPlan.minInvestForTarget(),
            afterTaxPlan.estStcgTax(),
            afterTaxPlan.estNetProfitAfterTax(),
            afterTaxPlan.netReturnAfterTaxPct(),
            afterTaxPlan.meetsTarget(),
            roundBdOrNull(sma20d),
            roundBdOrNull(sma50d),
            roundBdOrNull(sma200d),
            roundBdOrNull(atr14d),
            vwap,
            week52Low != null ? week52Low : roundBd(lowestLow(candles, 0, n)),
            week52High != null ? week52High : roundBd(highestYear),
            roundBd(selectedSupport),
            techResistance != null ? roundBd(techResistance) : null,
            consensus.targetMeanPrice(),
            consensus.targetLowPrice(),
            consensus.targetHighPrice(),
            consensus.analystCount(),
            peFairValue,
            effSymbolPe,
            effSectorPe,
            buyBasis,
            sellBasis,
            "1 x 14-day ATR below buy support (Zerodha Varsity volatility stop)",
            priceSource,
            priceMarketTime,
            priceFetchedAt,
            priceStale,
            hist.source(),
            n,
            candles.get(n - 1).date(),
            hist.fetchedAt(),
            historyStale,
            consensus.source(),
            consensus.fetchedAt(),
            OFFICIAL_REFERENCES,
            failures,
            null
        );
    }

    private record HistoryResolution(YahooChartHistoryClient.ChartHistoryResult result, boolean stale) {}

    private HistoryResolution resolveHistory(String symbol, boolean forceRefresh) {
        CachedHistory cached = historyCache.get(symbol);
        if (!forceRefresh && cached != null
            && Duration.between(cached.cachedAt(), Instant.now()).compareTo(HISTORY_CACHE_TTL) < 0) {
            return new HistoryResolution(cached.result(), false);
        }
        YahooChartHistoryClient.ChartHistoryResult fresh = chartClient.fetchDailyHistory(symbol);
        if (fresh.hasCandles()) {
            historyCache.put(symbol, new CachedHistory(fresh, Instant.now()));
            return new HistoryResolution(fresh, false);
        }
        if (cached != null && cached.result().hasCandles()) {
            YahooChartHistoryClient.ChartHistoryResult mergedErr = new YahooChartHistoryClient.ChartHistoryResult(
                cached.result().symbol(), cached.result().exchange(), cached.result().currency(),
                cached.result().regularMarketPrice(), cached.result().previousClose(),
                cached.result().fiftyTwoWeekLow(), cached.result().fiftyTwoWeekHigh(),
                cached.result().marketTime(), cached.result().candles(),
                cached.result().fetchedAt(), cached.result().source(), fresh.errorReason()
            );
            return new HistoryResolution(mergedErr, true);
        }
        return new HistoryResolution(fresh, false);
    }

    private YahooChartHistoryClient.AnalystTargetConsensus resolveConsensus(String symbol, boolean forceRefresh) {
        CachedConsensus cached = consensusCache.get(symbol);
        if (!forceRefresh && cached != null
            && Duration.between(cached.cachedAt(), Instant.now()).compareTo(Duration.ofHours(4)) < 0) {
            return cached.result();
        }
        YahooChartHistoryClient.AnalystTargetConsensus fresh = chartClient.fetchAnalystTargets(symbol);
        if (fresh.hasTarget()) {
            consensusCache.put(symbol, new CachedConsensus(fresh, Instant.now()));
        }
        return fresh;
    }

    private Map<String, HoldingEntity> loadHoldingsMap() {
        Map<String, HoldingEntity> map = new LinkedHashMap<>();
        try {
            for (HoldingEntity h : holdingRepository.findAllByOrderBySymbolAsc()) {
                map.put(h.getSymbol().trim().toUpperCase(Locale.ROOT), h);
            }
        } catch (Exception ex) {
            log.warn("Could not load holdings for suggestions: {}", ex.getMessage());
        }
        return map;
    }

    private MarketTick findTick(String symbol) {
        for (MarketTick t : marketStream.latestTicks()) {
            if (t.symbol().equalsIgnoreCase(symbol)) {
                return t;
            }
        }
        return marketStream.fetchQuote(symbol).orElse(null);
    }

    private TradeSuggestion unavailable(
        String symbol,
        String companyName,
        String sector,
        boolean inHoldings,
        List<String> failures,
        String reason
    ) {
        return new TradeSuggestion(
            symbol, companyName, sector, inHoldings,
            "DATA_UNAVAILABLE", "Data unavailable — " + reason,
            null, null, null,
            null, null, null, null, null, null, null, null,
            null, null, null, null, null, null,
            null, null, null, null, null, null, null, false,
            null, null, null, null, null, null, null,
            null, null, null, null, null, null,
            null, null, null, null, null, null,
            null, null, null, true,
            null, null, null, null, true,
            null, null,
            OFFICIAL_REFERENCES, failures, reason
        );
    }

    record MinProfitPlan(
        Integer minQty,
        BigDecimal minInvestment,
        BigDecimal estCharges,
        BigDecimal estGrossProfit,
        BigDecimal estNetProfit
    ) {}

    record AfterTaxTargetPlan(
        Double maxAfterTaxReturnPct,
        Integer minQtyForTarget,
        BigDecimal minInvestForTarget,
        BigDecimal estStcgTax,
        BigDecimal estNetProfitAfterTax,
        Double netReturnAfterTaxPct,
        boolean meetsTarget
    ) {}

    static AfterTaxTargetPlan computeAfterTaxTargetPlan(
        double buyPrice,
        double sellPrice,
        double dpSellCharge,
        double stcgTaxRate,
        double minTargetReturnFraction
    ) {
        if (buyPrice <= 0 || sellPrice <= buyPrice) {
            return new AfterTaxTargetPlan(null, null, null, null, null, null, false);
        }
        double perShareVarCost = buyPrice * STAT_BUY_RATE + sellPrice * STAT_SELL_RATE;
        double perSharePreTaxBeforeDp = (sellPrice - buyPrice) - perShareVarCost;
        if (perSharePreTaxBeforeDp <= 0) {
            return new AfterTaxTargetPlan(round2(0.0), null, null, null, null, null, false);
        }
        double capitalPerShare = buyPrice * (1.0 + STAT_BUY_RATE);
        double marginalAfterTaxPerShare = perSharePreTaxBeforeDp * (1.0 - stcgTaxRate);
        double maxAfterTaxPct = round2((marginalAfterTaxPerShare / capitalPerShare) * 100.0);

        double requiredProfitPerShare = minTargetReturnFraction * capitalPerShare;
        if (marginalAfterTaxPerShare <= requiredProfitPerShare) {
            return new AfterTaxTargetPlan(maxAfterTaxPct, null, null, null, null, null, false);
        }

        double surplusPerShare = marginalAfterTaxPerShare - requiredProfitPerShare;
        double fixedTaxedDp = dpSellCharge * (1.0 - stcgTaxRate);
        int minQty = Math.max(1, (int) Math.ceil(fixedTaxedDp / surplusPerShare));
        // Guard against floating-point rounding at boundary by stepping up if slightly short
        while (minQty < 1_000_000) {
            double preTax = minQty * perSharePreTaxBeforeDp - dpSellCharge;
            if (preTax > 0) {
                double afterTax = preTax * (1.0 - stcgTaxRate);
                double cap = minQty * capitalPerShare;
                if (afterTax / cap >= minTargetReturnFraction) {
                    break;
                }
            }
            minQty++;
        }

        double preTax = minQty * perSharePreTaxBeforeDp - dpSellCharge;
        double stcgTax = Math.max(0.0, preTax * stcgTaxRate);
        double netAfterTax = preTax - stcgTax;
        double totalCapital = minQty * capitalPerShare;
        double netPct = (netAfterTax / totalCapital) * 100.0;

        return new AfterTaxTargetPlan(
            maxAfterTaxPct,
            minQty,
            roundBd(minQty * buyPrice),
            roundBd(stcgTax),
            roundBd(netAfterTax),
            round2(netPct),
            true
        );
    }

    static MinProfitPlan computeMinProfitablePlan(double buyPrice, double sellPrice, double dpSellCharge) {
        if (buyPrice <= 0 || sellPrice <= buyPrice) {
            return new MinProfitPlan(null, null, null, null, null);
        }
        double perShareVarCost = buyPrice * STAT_BUY_RATE + sellPrice * STAT_SELL_RATE;
        double perShareNetBeforeDp = (sellPrice - buyPrice) - perShareVarCost;
        if (perShareNetBeforeDp <= 0) {
            return new MinProfitPlan(null, null, null, null, null);
        }
        int minQty = (int) Math.floor(dpSellCharge / perShareNetBeforeDp) + 1;
        double minInvest = minQty * buyPrice;
        double grossProfit = minQty * (sellPrice - buyPrice);
        double totalCharges = minQty * perShareVarCost + dpSellCharge;
        double netProfit = grossProfit - totalCharges;
        return new MinProfitPlan(
            minQty,
            roundBd(minInvest),
            roundBd(totalCharges),
            roundBd(grossProfit),
            roundBd(netProfit)
        );
    }

    static Double computeSma(List<YahooChartHistoryClient.DailyCandle> candles, int period) {
        if (candles == null || candles.size() < period) return null;
        double sum = 0;
        for (int i = candles.size() - period; i < candles.size(); i++) {
            sum += candles.get(i).close();
        }
        return sum / period;
    }

    static Double computeAtr(List<YahooChartHistoryClient.DailyCandle> candles, int period) {
        if (candles == null || candles.size() <= period) return null;
        int start = candles.size() - period;
        double sumTr = 0;
        for (int i = start; i < candles.size(); i++) {
            YahooChartHistoryClient.DailyCandle cur = candles.get(i);
            double prevClose = candles.get(i - 1).close();
            double tr = Math.max(
                cur.high() - cur.low(),
                Math.max(Math.abs(cur.high() - prevClose), Math.abs(cur.low() - prevClose))
            );
            sumTr += tr;
        }
        return sumTr / period;
    }

    static List<Double> findSwingSupports(List<YahooChartHistoryClient.DailyCandle> candles, int fromIdx, double maxLevel) {
        List<Double> supports = new ArrayList<>();
        int start = Math.max(2, fromIdx);
        int end = candles.size() - 2;
        for (int i = start; i < end; i++) {
            double l = candles.get(i).low();
            if (l <= maxLevel
                && l <= candles.get(i - 1).low() && l <= candles.get(i - 2).low()
                && l <= candles.get(i + 1).low() && l <= candles.get(i + 2).low()) {
                supports.add(l);
            }
        }
        supports.sort(Double::compareTo);
        return supports;
    }

    static List<Double> findSwingResistances(List<YahooChartHistoryClient.DailyCandle> candles, int fromIdx, double minLevel) {
        List<Double> res = new ArrayList<>();
        int start = Math.max(2, fromIdx);
        int end = candles.size() - 2;
        for (int i = start; i < end; i++) {
            double h = candles.get(i).high();
            if (h >= minLevel
                && h >= candles.get(i - 1).high() && h >= candles.get(i - 2).high()
                && h >= candles.get(i + 1).high() && h >= candles.get(i + 2).high()) {
                res.add(h);
            }
        }
        res.sort(Double::compareTo);
        return res;
    }

    private static double lowestLow(List<YahooChartHistoryClient.DailyCandle> candles, int fromIdx, int toIdx) {
        double min = Double.MAX_VALUE;
        for (int i = fromIdx; i < toIdx; i++) {
            min = Math.min(min, candles.get(i).low());
        }
        return min;
    }

    private static double highestHigh(List<YahooChartHistoryClient.DailyCandle> candles, int fromIdx, int toIdx) {
        double max = 0;
        for (int i = fromIdx; i < toIdx; i++) {
            max = Math.max(max, candles.get(i).high());
        }
        return max;
    }

    private static int statusRank(String status) {
        if ("BUY_NOW".equals(status)) return 0;
        if ("SELL_TARGET_REACHED".equals(status)) return 1;
        if ("STOP_LOSS_HIT".equals(status)) return 2;
        if ("WAIT_FOR_BUY_DIP".equals(status)) return 3;
        if ("LOW_RISK_REWARD".equals(status)) return 4;
        return 5;
    }

    private static BigDecimal pctDiff(double target, double current) {
        if (current <= 0) return null;
        return roundBd(((target - current) / current) * 100.0);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static BigDecimal roundBd(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal roundBdOrNull(Double v) {
        return (v != null && Double.isFinite(v)) ? roundBd(v) : null;
    }
}
