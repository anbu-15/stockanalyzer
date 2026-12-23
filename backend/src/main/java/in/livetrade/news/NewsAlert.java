package in.livetrade.news;

import java.time.Instant;
import java.util.List;

public record NewsAlert(
    String id,
    String title,
    String summary,
    String source,
    String link,
    Instant publishedAt,
    String category,
    String impactSignal,
    String actionHint,
    String severity,
    String impactReason,
    List<String> affectedHoldings,
    List<String> affectedSectors
) {}
