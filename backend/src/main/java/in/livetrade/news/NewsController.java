package in.livetrade.news;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/news")
public class NewsController {
    private final MarketNewsService newsService;

    public NewsController(MarketNewsService newsService) {
        this.newsService = newsService;
    }

    @GetMapping
    public Map<String, Object> list() {
        return buildPayload(newsService.latestAlerts());
    }

    @PostMapping("/refresh")
    public Map<String, Object> refresh() {
        return buildPayload(newsService.refreshNow());
    }

    private Map<String, Object> buildPayload(List<NewsAlert> items) {
        long highCount = items.stream().filter(a -> "HIGH".equals(a.severity())).count();
        long holdingImpactCount = items.stream().filter(a -> !a.affectedHoldings().isEmpty()).count();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("totalCount", items.size());
        out.put("highImpactCount", highCount);
        out.put("holdingImpactCount", holdingImpactCount);
        out.put("pollIntervalSeconds", newsService.pollIntervalSeconds());
        out.put("lastChecked", newsService.lastChecked());
        out.put("error", newsService.lastError());
        return out;
    }
}
