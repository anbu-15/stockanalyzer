package in.livetrade.suggestions;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/suggestions")
public class TradeSuggestionController {
    private static final Pattern SYMBOL_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9.&-]{0,19}$");
    private final TradeSuggestionService suggestionService;

    public TradeSuggestionController(TradeSuggestionService suggestionService) {
        this.suggestionService = suggestionService;
    }

    @GetMapping
    public Map<String, Object> list() {
        return buildPayload(suggestionService.listSuggestions(false));
    }

    @PostMapping("/refresh")
    public Map<String, Object> refresh() {
        return buildPayload(suggestionService.listSuggestions(true));
    }

    @GetMapping("/{symbol}")
    public ResponseEntity<?> forSymbol(@PathVariable String symbol) {
        String trimmed = symbol == null ? "" : symbol.trim();
        if (!SYMBOL_PATTERN.matcher(trimmed).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid NSE symbol format."));
        }
        return ResponseEntity.ok(suggestionService.suggestForSymbol(trimmed, true));
    }

    private Map<String, Object> buildPayload(List<TradeSuggestion> items) {
        long buyNow = items.stream().filter(s -> "BUY_NOW".equals(s.actionStatus())).count();
        long waitDip = items.stream().filter(s -> "WAIT_FOR_BUY_DIP".equals(s.actionStatus())).count();
        long sellReached = items.stream().filter(s -> "SELL_TARGET_REACHED".equals(s.actionStatus())).count();
        long stopHit = items.stream().filter(s -> "STOP_LOSS_HIT".equals(s.actionStatus())).count();
        long unavailable = items.stream().filter(s -> "DATA_UNAVAILABLE".equals(s.actionStatus())).count();
        long meets2PctAfterTax = items.stream().filter(TradeSuggestion::meetsMin2PctAfterTax).count();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("totalCount", items.size());
        out.put("buyNowCount", buyNow);
        out.put("waitDipCount", waitDip);
        out.put("sellReachedCount", sellReached);
        out.put("stopHitCount", stopHit);
        out.put("unavailableCount", unavailable);
        out.put("meets2PctAfterTaxCount", meets2PctAfterTax);
        out.put("lastRefreshedAt", suggestionService.lastRefreshedAt());
        out.put("refreshing", suggestionService.isRefreshing());
        out.put("officialReferences", TradeSuggestionService.OFFICIAL_REFERENCES);
        return out;
    }
}
