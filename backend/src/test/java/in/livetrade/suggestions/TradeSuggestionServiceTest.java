package in.livetrade.suggestions;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TradeSuggestionServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void computesBuySellAndStopLossStrictlyFromSavedRealYahooCandles() throws Exception {
        String rawJson;
        try (InputStream is = getClass().getResourceAsStream("/fixtures/yahoo-chart-infy.json")) {
            assertNotNull(is, "Saved real Yahoo chart fixture must exist in src/test/resources/fixtures");
            rawJson = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }

        YahooChartHistoryClient chartClient = new YahooChartHistoryClient(objectMapper, "https://query1.finance.yahoo.com");
        Instant fetchedAt = Instant.parse("2026-12-29T09:00:00Z");
        YahooChartHistoryClient.ChartHistoryResult hist = chartClient.parseChartHistory("INFY", rawJson, fetchedAt)
            .orElseThrow();

        assertEquals("INFY", hist.symbol());
        assertEquals("NSE", hist.exchange());
        assertEquals("INR", hist.currency());
        assertTrue(hist.candles().size() >= 200, "1Y fixture should hold >= 200 daily candles");
        assertNotNull(hist.regularMarketPrice());
        assertEquals(new BigDecimal("1093.30"), hist.previousClose(), "Must use previous session close, not 1Y chartPreviousClose");
        assertNotNull(hist.marketTime());

        TradeSuggestionService service = new TradeSuggestionService(
            new NseQuoteClient(objectMapper, "https://www.nseindia.com"),
            chartClient,
            null,
            null
        );

        YahooChartHistoryClient.AnalystTargetConsensus emptyConsensus =
            new YahooChartHistoryClient.AnalystTargetConsensus(null, null, null, null, null, fetchedAt, null, "Not queried in offline test");

        TradeSuggestion suggestion = service.buildFromRealCandles(
            "INFY",
            "Infosys Limited",
            "IT",
            true,
            hist.regularMarketPrice(),
            hist.previousClose(),
            new BigDecimal("-1.33"),
            null,
            hist.fiftyTwoWeekLow(),
            hist.fiftyTwoWeekHigh(),
            null,
            null,
            null,
            hist.source(),
            hist.marketTime(),
            fetchedAt,
            false,
            hist,
            false,
            emptyConsensus,
            List.of()
        );

        assertNotEquals("DATA_UNAVAILABLE", suggestion.actionStatus());
        assertNotNull(suggestion.buyAtPrice());
        assertNotNull(suggestion.sellAtPrice());
        assertNotNull(suggestion.stopLossPrice());
        assertNotNull(suggestion.atr14());
        assertNotNull(suggestion.sma20());
        assertNotNull(suggestion.sma50());
        assertNotNull(suggestion.sma200());
        assertTrue(suggestion.buyAtPrice().compareTo(suggestion.stopLossPrice()) > 0, "Buy price must be above stop-loss");
        assertTrue(suggestion.sellAtPrice().compareTo(suggestion.buyAtPrice()) > 0, "Sell target must be above buy price");
        assertNotNull(suggestion.minProfitableQty());
        assertTrue(suggestion.minProfitableQty() >= 1);
        assertNotNull(suggestion.minInvestmentAmount());
        assertTrue(suggestion.estNetProfitAtMinQty().compareTo(BigDecimal.ZERO) > 0, "Min investment must yield positive net profit after statutory+DP charges");
        assertTrue(suggestion.meetsMin2PctAfterTax(), "INFY setup should clear 2% net after 20.8% STCG tax");
        assertNotNull(suggestion.minInvestFor2PctAfterTax());
        assertTrue(suggestion.estNetReturnAfterTaxPct() >= 2.0);
        assertEquals(hist.source(), suggestion.priceSource());
        assertEquals(fetchedAt, suggestion.priceFetchedAt());
        assertEquals(hist.source(), suggestion.historySource());
        assertEquals(hist.candles().size(), suggestion.historyCandleCount());
        assertFalse(suggestion.officialReferences().isEmpty());
    }

    @Test
    void rejectsNonJsonBlockedResponseWithoutGuessing() {
        NseQuoteClient nseClient = new NseQuoteClient(objectMapper, "https://www.nseindia.com");
        assertTrue(nseClient.parseQuoteJson("INFY", "<HTML><TITLE>Access Denied</TITLE></HTML>", Instant.now()).isEmpty());
        assertTrue(nseClient.parseQuoteJson("INFY", "", Instant.now()).isEmpty());
    }

    @Test
    void scalesMinQtyWhenOneShareCannotCoverStatutoryAndDpCharges() {
        var plan = TradeSuggestionService.computeMinProfitablePlan(24.00, 27.00, 15.34);
        assertEquals(6, plan.minQty(), "At Rs 3 gross profit/share, 5 shares = Rs 15 < Rs 15.34 DP; need 6 shares");
        assertEquals(new BigDecimal("144.00"), plan.minInvestment());
        assertTrue(plan.estNetProfit().compareTo(BigDecimal.ZERO) > 0);
    }

    @Test
    void computesMinQtyToClearTwoPercentAfterIndiaStcgTax() {
        var twoPctPlan = TradeSuggestionService.computeAfterTaxTargetPlan(24.71, 26.63, 15.34, 0.208, 0.02);
        assertTrue(twoPctPlan.meetsTarget());
        assertTrue(twoPctPlan.minQtyForTarget() > 9, "9 shares only covers break-even; need more shares to hit >= 2% after 20.8% STCG tax");
        assertTrue(twoPctPlan.netReturnAfterTaxPct() >= 2.0);

        var lowSpread = TradeSuggestionService.computeAfterTaxTargetPlan(100.00, 102.20, 15.34, 0.208, 0.02);
        assertFalse(lowSpread.meetsTarget(), "2.2% gross cannot yield >= 2% after statutory charges + 20.8% STCG tax");
    }
}
