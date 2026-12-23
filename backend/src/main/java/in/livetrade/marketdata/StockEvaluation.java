package in.livetrade.marketdata;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record StockEvaluation(
    String signal,
    int score,
    String mode,
    String summary,
    Double sectoralPe,
    String sectoralPeSource,
    boolean bankOrFinancial,
    int checksPassed,
    int checksTotal,
    List<CheckItem> checks
) {
    public record CheckItem(
        String category,
        String label,
        String value,
        String target,
        String status
    ) {}
}
