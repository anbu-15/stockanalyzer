package in.livetrade.api;

import in.livetrade.marketdata.MarketStreamService;
import in.livetrade.marketdata.MarketTick;
import in.livetrade.marketdata.StockEvaluation;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api")
public class MarketController {
    private static final Pattern SYMBOL_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9.&-]{0,19}$");
    private final MarketStreamService stream;

    public MarketController(MarketStreamService stream) {
        this.stream = stream;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("provider", stream.providerName());
        status.put("universeSource", stream.universeSource());
        status.put("storage", "POSTGRES_HOLDINGS_ONLY");
        status.put("totalUniverse", stream.universeSize());
        status.put("loadedCount", stream.loadedCount());
        status.put("syncInProgress", stream.syncInProgress());
        status.put("enrichInProgress", stream.enrichInProgress());
        status.put("updateIntervalSeconds", stream.updateIntervalSeconds());
        status.put("marketMedianPe", stream.marketMedianPe());
        status.put("sectorPeBenchmarks", stream.sectorPeBenchmarks());
        status.putAll(stream.signalBreakdown());
        status.put("lastUpdated", stream.lastUpdated());
        status.put("error", stream.lastError());
        return status;
    }

    @GetMapping("/ticks")
    public List<MarketTick> ticks() {
        return stream.latestTicks();
    }

    @GetMapping("/quote/{symbol}")
    public ResponseEntity<?> quote(@PathVariable String symbol) {
        String trimmed = symbol == null ? "" : symbol.trim();
        if (!SYMBOL_PATTERN.matcher(trimmed).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid NSE symbol format."));
        }
        return stream.fetchQuote(trimmed)
            .<ResponseEntity<?>>map(ResponseEntity::ok)
            .orElseGet(() -> ResponseEntity.status(404)
                .body(Map.of("error", "No quote found for " + trimmed.toUpperCase(Locale.ROOT) + " on Yahoo Finance.")));
    }

    @GetMapping("/detail/{symbol}")
    public ResponseEntity<?> detail(@PathVariable String symbol) {
        String trimmed = symbol == null ? "" : symbol.trim();
        if (!SYMBOL_PATTERN.matcher(trimmed).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid NSE symbol format."));
        }
        Optional<MarketTick> quoteOpt = stream.fetchQuote(trimmed);
        if (quoteOpt.isEmpty()) {
            return ResponseEntity.status(404)
                .body(Map.of("error", "No quote found for " + trimmed.toUpperCase(Locale.ROOT) + " on Yahoo Finance."));
        }
        MarketTick quote = quoteOpt.get();
        Optional<StockEvaluation> evalOpt = stream.evaluateSymbol(trimmed);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("quote", quote);
        if (evalOpt.isPresent()) {
            StockEvaluation e = evalOpt.get();
            Map<String, Object> evalMap = new LinkedHashMap<>();
            evalMap.put("symbol", quote.symbol());
            evalMap.put("signal", e.signal());
            evalMap.put("score", e.score());
            evalMap.put("mode", e.mode());
            evalMap.put("reason", e.summary());
            evalMap.put("sectoralPe", e.sectoralPe());
            evalMap.put("sectoralPeSource", e.sectoralPeSource());
            evalMap.put("bankOrFinancial", e.bankOrFinancial());
            evalMap.put("checksPassed", e.checksPassed());
            evalMap.put("checksTotal", e.checksTotal());
            evalMap.put("checks", e.checks());
            evalMap.put("automatedExecution", false);
            body.put("evaluation", evalMap);
        } else {
            body.put("evaluation", null);
        }
        return ResponseEntity.ok(body);
    }

    @GetMapping("/signals/{symbol}")
    public ResponseEntity<?> signal(@PathVariable String symbol) {
        String trimmed = symbol == null ? "" : symbol.trim();
        if (!SYMBOL_PATTERN.matcher(trimmed).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid NSE symbol format."));
        }
        Optional<StockEvaluation> eval = stream.evaluateSymbol(trimmed);
        if (eval.isEmpty()) {
            return ResponseEntity.status(404)
                .body(Map.of("error", "No evaluation available for " + trimmed.toUpperCase(Locale.ROOT) + "."));
        }
        StockEvaluation e = eval.get();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", trimmed.toUpperCase(Locale.ROOT));
        body.put("signal", e.signal());
        body.put("score", e.score());
        body.put("mode", e.mode());
        body.put("reason", e.summary());
        body.put("sectoralPe", e.sectoralPe());
        body.put("sectoralPeSource", e.sectoralPeSource());
        body.put("bankOrFinancial", e.bankOrFinancial());
        body.put("checksPassed", e.checksPassed());
        body.put("checksTotal", e.checksTotal());
        body.put("checks", e.checks());
        body.put("automatedExecution", false);
        return ResponseEntity.ok(body);
    }
}
