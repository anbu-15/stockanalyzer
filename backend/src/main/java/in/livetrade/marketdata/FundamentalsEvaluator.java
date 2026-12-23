package in.livetrade.marketdata;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Evaluates Indian equities into BUY / HOLD / SELL signals using fundamental quality
 * and valuation criteria (ROE, ROCE est., D/E, Sales/Profit Growth, FCF/OCF,
 * P/E vs Sectoral P/E, PEG, P/B, EV/EBITDA), normalized to available metrics.
 * Uses only live peer/market medians computed from Yahoo Finance data (no hardcoded P/E baselines).
 */
@Component
public class FundamentalsEvaluator {

    public record SectorBenchmark(Double pe, String source) {}

    public StockEvaluation evaluate(
        MarketTick tick,
        Map<String, Double> peerMedianPe,
        Map<String, Integer> peerCounts,
        Double marketMedianPe
    ) {
        SectorBenchmark benchmark = resolveSectorPe(tick.sector(), peerMedianPe, peerCounts, marketMedianPe);
        boolean isFinancial = isBankOrFinancial(tick);
        Double effectivePeg = resolvePeg(tick);

        int earned = 0;
        int possible = 0;
        int passed = 0;
        int totalChecks = 0;
        List<StockEvaluation.CheckItem> checks = new ArrayList<>();

        // --- Financial Quality ---
        if (tick.roe() != null) {
            double roePct = tick.roe() * 100.0;
            String target = isFinancial ? "> 14% (Bank)" : "> 15% (Ideal > 18%)";
            int max = 15;
            possible += max;
            totalChecks++;
            String status;
            if (isFinancial) {
                if (roePct >= 16) { earned += max; passed++; status = "PASS"; }
                else if (roePct >= 14) { earned += 11; passed++; status = "PASS"; }
                else if (roePct >= 10) { earned += 6; status = "WARN"; }
                else { status = "FAIL"; }
            } else {
                if (roePct >= 18) { earned += max; passed++; status = "PASS"; }
                else if (roePct >= 15) { earned += 11; passed++; status = "PASS"; }
                else if (roePct >= 10) { earned += 5; status = "WARN"; }
                else { status = "FAIL"; }
            }
            checks.add(new StockEvaluation.CheckItem("Financial Quality", "ROE", fmtPct(roePct), target, status));
        }

        if (!isFinancial && tick.roce() != null) {
            double rocePct = tick.roce() * 100.0;
            int max = 12;
            possible += max;
            totalChecks++;
            String status;
            if (rocePct >= 20) { earned += max; passed++; status = "PASS"; }
            else if (rocePct >= 15) { earned += 8; status = "WARN"; }
            else if (rocePct >= 10) { earned += 4; status = "WARN"; }
            else { status = "FAIL"; }
            checks.add(new StockEvaluation.CheckItem("Financial Quality", "ROCE (est.)", fmtPct(rocePct), "> 20%", status));
        }

        if (isFinancial && tick.roa() != null) {
            double roaPct = tick.roa() * 100.0;
            int max = 12;
            possible += max;
            totalChecks++;
            String status;
            if (roaPct >= 1.5) { earned += max; passed++; status = "PASS"; }
            else if (roaPct >= 1.1) { earned += 9; passed++; status = "PASS"; }
            else if (roaPct >= 0.7) { earned += 5; status = "WARN"; }
            else { status = "FAIL"; }
            checks.add(new StockEvaluation.CheckItem("Financial Quality", "ROA (Bank)", fmtPct(roaPct), "> 1.1%", status));
        }

        if (!isFinancial && tick.debtToEquity() != null) {
            double de = tick.debtToEquity();
            int max = 12;
            possible += max;
            totalChecks++;
            String status;
            if (de <= 0.25) { earned += max; passed++; status = "PASS"; }
            else if (de < 0.5) { earned += 10; passed++; status = "PASS"; }
            else if (de <= 1.0) { earned += 5; status = "WARN"; }
            else { status = "FAIL"; }
            checks.add(new StockEvaluation.CheckItem("Financial Strength", "Debt / Equity", fmtNum(de), "< 0.50", status));
        }

        if (tick.revenueGrowth() != null) {
            double salesPct = tick.revenueGrowth() * 100.0;
            int max = 8;
            possible += max;
            totalChecks++;
            String status;
            if (salesPct >= 12) { earned += max; passed++; status = "PASS"; }
            else if (salesPct > 10) { earned += 6; passed++; status = "PASS"; }
            else if (salesPct > 0) { earned += 3; status = "WARN"; }
            else { status = "FAIL"; }
            checks.add(new StockEvaluation.CheckItem("Growth", "Sales Growth (YoY)", fmtPct(salesPct), "> 10% (Ideal > 12%)", status));
        }

        if (tick.earningsGrowth() != null) {
            double profitPct = tick.earningsGrowth() * 100.0;
            int max = 9;
            possible += max;
            totalChecks++;
            String status;
            if (profitPct >= 15) { earned += max; passed++; status = "PASS"; }
            else if (profitPct > 12) { earned += 7; passed++; status = "PASS"; }
            else if (profitPct > 0) { earned += 3; status = "WARN"; }
            else { status = "FAIL"; }
            checks.add(new StockEvaluation.CheckItem("Growth", "Profit Growth (YoY)", fmtPct(profitPct), "> 12% (Ideal > 15%)", status));
        }

        if (!isFinancial && tick.freeCashflow() != null) {
            long fcf = tick.freeCashflow();
            int max = 6;
            possible += max;
            totalChecks++;
            String status = fcf > 0 ? "PASS" : "FAIL";
            if (fcf > 0) { earned += max; passed++; }
            checks.add(new StockEvaluation.CheckItem("Cash Flow", "Free Cash Flow", fmtInrCompact(fcf), "Positive (> 0)", status));
        }

        if (!isFinancial && tick.operatingCashflow() != null) {
            long ocf = tick.operatingCashflow();
            int max = 4;
            possible += max;
            totalChecks++;
            String val = fmtInrCompact(ocf);
            String target = "Positive (> 0)";
            String status;
            if (ocf > 0) {
                if (tick.netIncome() != null && tick.netIncome() > 0) {
                    double ratio = (double) ocf / tick.netIncome();
                    val = fmtInrCompact(ocf) + " (" + fmtNum(ratio) + "x PAT)";
                    target = "OCF >= Net Profit";
                    if (ratio >= 0.95) { earned += max; passed++; status = "PASS"; }
                    else { earned += 2; status = "WARN"; }
                } else {
                    earned += max;
                    passed++;
                    status = "PASS";
                }
            } else {
                status = "FAIL";
            }
            checks.add(new StockEvaluation.CheckItem("Cash Flow", "Operating Cash Flow", val, target, status));
        }

        if (!isFinancial && tick.currentRatio() != null) {
            double cr = tick.currentRatio();
            int max = 4;
            possible += max;
            totalChecks++;
            String status;
            if (cr >= 1.2) { earned += max; passed++; status = "PASS"; }
            else if (cr >= 1.0) { earned += 2; status = "WARN"; }
            else { status = "FAIL"; }
            checks.add(new StockEvaluation.CheckItem("Financial Strength", "Current Ratio", fmtNum(cr), "> 1.20", status));
        }

        // --- Valuation ---
        if (tick.trailingPe() != null && benchmark.pe() != null && benchmark.pe() > 0) {
            double pe = tick.trailingPe();
            double refPe = benchmark.pe();
            int max = 18;
            possible += max;
            totalChecks++;
            String status;
            if (pe <= 0) {
                status = "FAIL";
            } else {
                double ratio = pe / refPe;
                if (ratio <= 0.9) { earned += max; passed++; status = "PASS"; }
                else if (ratio <= 1.15) { earned += 13; passed++; status = "PASS"; }
                else if (ratio <= 1.4) { earned += 6; status = "WARN"; }
                else { status = "FAIL"; }
            }
            checks.add(new StockEvaluation.CheckItem(
                "Valuation",
                "P/E vs " + (tick.sector() != null ? "Sectoral P/E" : "Market P/E"),
                fmtNum(pe) + "x vs " + fmtNum(refPe) + "x",
                "<= 1.15x (" + benchmark.source() + ")",
                status
            ));
        }

        if (effectivePeg != null) {
            int max = 12;
            possible += max;
            totalChecks++;
            String status;
            if (effectivePeg > 0 && effectivePeg <= 1.0) { earned += max; passed++; status = "PASS"; }
            else if (effectivePeg > 0 && effectivePeg <= 1.5) { earned += 9; passed++; status = "PASS"; }
            else if (effectivePeg > 1.5 && effectivePeg <= 2.2) { earned += 4; status = "WARN"; }
            else { status = "FAIL"; }
            String pegLabel = tick.pegRatio() != null ? "PEG Ratio" : "PEG (implied fwd EPS)";
            checks.add(new StockEvaluation.CheckItem("Valuation", pegLabel, fmtNum(effectivePeg), "< 1.50", status));
        }

        if (tick.priceToBook() != null && tick.priceToBook() > 0) {
            double pb = tick.priceToBook();
            int max = isFinancial ? 12 : 6;
            possible += max;
            totalChecks++;
            String status;
            String target = isFinancial ? "< 2.50 (Bank)" : "< 5.00";
            if (isFinancial) {
                if (pb <= 1.8) { earned += max; passed++; status = "PASS"; }
                else if (pb <= 2.8) { earned += 8; passed++; status = "PASS"; }
                else if (pb <= 4.0) { earned += 4; status = "WARN"; }
                else { status = "FAIL"; }
            } else {
                if (pb <= 3.0) { earned += max; passed++; status = "PASS"; }
                else if (pb <= 6.0) { earned += 4; status = "WARN"; }
                else { status = "FAIL"; }
            }
            checks.add(new StockEvaluation.CheckItem("Valuation", "Price / Book", fmtNum(pb) + "x", target, status));
        }

        if (!isFinancial && tick.evToEbitda() != null && tick.evToEbitda() > 0) {
            double ev = tick.evToEbitda();
            int max = 6;
            possible += max;
            totalChecks++;
            String status;
            if (ev <= 12) { earned += max; passed++; status = "PASS"; }
            else if (ev <= 18) { earned += 4; passed++; status = "PASS"; }
            else if (ev <= 25) { earned += 2; status = "WARN"; }
            else { status = "FAIL"; }
            checks.add(new StockEvaluation.CheckItem("Valuation", "EV / EBITDA", fmtNum(ev) + "x", "< 18x", status));
        }

        // Trend & Analyst Consensus (helpful especially for fast valuation-only screening)
        if (!tick.fundamentalsLoaded() && tick.price() != null && tick.twoHundredDayAverage() != null && tick.twoHundredDayAverage().signum() > 0) {
            double price = tick.price().doubleValue();
            double dma200 = tick.twoHundredDayAverage().doubleValue();
            int max = 8;
            possible += max;
            totalChecks++;
            boolean above = price >= dma200;
            String status = above ? "PASS" : "WARN";
            if (above) { earned += max; passed++; }
            else { earned += 3; }
            checks.add(new StockEvaluation.CheckItem("Trend", "Price vs 200 DMA", fmtNum(price) + " vs " + fmtNum(dma200), "Above 200 DMA", status));
        }

        if (isValidAnalystRating(tick.analystRating())) {
            String rating = tick.analystRating();
            String lower = rating.toLowerCase(Locale.ROOT);
            int max = tick.fundamentalsLoaded() ? 6 : 10;
            possible += max;
            totalChecks++;
            String status;
            if (lower.contains("strong buy") || (lower.contains("buy") && !lower.contains("sell"))) {
                earned += max;
                passed++;
                status = "PASS";
            } else if (lower.contains("hold")) {
                earned += max / 2;
                status = "WARN";
            } else if (lower.contains("sell") || lower.contains("underperform")) {
                status = "FAIL";
            } else {
                earned += max / 2;
                status = "WARN";
            }
            checks.add(new StockEvaluation.CheckItem("Market View", "Analyst Consensus", rating, "Buy / Strong Buy", status));
        }

        if (possible == 0 || totalChecks < 2) {
            String reason = totalChecks == 1
                ? "Only 1 metric available; need at least 2 metrics for a reliable signal."
                : "Insufficient P/E or fundamental metrics available from Yahoo Finance.";
            return new StockEvaluation(
                "N/A",
                0,
                "INSUFFICIENT",
                reason,
                benchmark.pe(),
                benchmark.source(),
                isFinancial,
                passed,
                totalChecks,
                checks
            );
        }

        int normalizedScore = Math.max(0, Math.min(100, (int) Math.round((earned * 100.0) / possible)));
        String signal;
        String mode = tick.fundamentalsLoaded() ? "FUNDAMENTAL" : "VALUATION_ONLY";
        if (normalizedScore >= 70) {
            signal = "BUY";
        } else if (normalizedScore >= 45) {
            signal = "HOLD";
        } else {
            signal = "SELL";
        }

        String summary = String.format(
            Locale.ROOT,
            "%s (Score %d/100 · %d/%d checks passed · %s mode). Screen only, not investment advice.",
            signal,
            normalizedScore,
            passed,
            totalChecks,
            tick.fundamentalsLoaded() ? "Full Fundamental" : "Valuation"
        );

        return new StockEvaluation(
            signal,
            normalizedScore,
            mode,
            summary,
            benchmark.pe(),
            benchmark.source(),
            isFinancial,
            passed,
            totalChecks,
            checks
        );
    }

    public SectorBenchmark resolveSectorPe(
        String sector,
        Map<String, Double> peerMedianPe,
        Map<String, Integer> peerCounts,
        Double marketMedianPe
    ) {
        if (sector != null && !sector.isBlank()) {
            Double peerPe = peerMedianPe.get(sector);
            int count = peerCounts.getOrDefault(sector, 0);
            if (peerPe != null && count >= 3) {
                return new SectorBenchmark(round2(peerPe), "Peer Median (" + count + ")");
            }
        }
        if (marketMedianPe != null && marketMedianPe > 0) {
            return new SectorBenchmark(round2(marketMedianPe), "NSE Median");
        }
        return new SectorBenchmark(null, null);
    }

    private static boolean isValidAnalystRating(String rating) {
        if (rating == null || rating.isBlank()) {
            return false;
        }
        String lower = rating.trim().toLowerCase(Locale.ROOT);
        return !lower.equals("none") && !lower.equals("n/a") && !lower.equals("null");
    }

    private static Double resolvePeg(MarketTick tick) {
        if (tick.pegRatio() != null && tick.pegRatio() > 0 && tick.pegRatio() < 50) {
            return round2(tick.pegRatio());
        }
        if (tick.trailingPe() != null && tick.trailingPe() > 0) {
            // Try Yahoo earningsGrowth first, else derive from forward vs trailing EPS.
            Double growthPct = null;
            if (tick.earningsGrowth() != null && tick.earningsGrowth() > 0.01) {
                growthPct = tick.earningsGrowth() * 100.0;
            } else if (tick.epsTtm() != null && tick.epsForward() != null && tick.epsTtm() > 0 && tick.epsForward() > tick.epsTtm()) {
                growthPct = ((tick.epsForward() - tick.epsTtm()) / tick.epsTtm()) * 100.0;
            }
            if (growthPct != null && growthPct >= 1.0) {
                double peg = tick.trailingPe() / growthPct;
                if (peg > 0 && peg < 50) {
                    return round2(peg);
                }
            }
        }
        return null;
    }

    private static boolean isBankOrFinancial(MarketTick tick) {
        if (tick.sector() != null && tick.sector().toLowerCase(Locale.ROOT).contains("financial")) {
            return true;
        }
        if (tick.industry() != null) {
            String ind = tick.industry().toLowerCase(Locale.ROOT);
            if (ind.contains("bank") || ind.contains("insurance") || ind.contains("credit") || ind.contains("capital markets")) {
                return true;
            }
        }
        String sym = tick.symbol().toUpperCase(Locale.ROOT);
        return sym.endsWith("BANK") || sym.contains("FIN") || sym.contains("INSUR");
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String fmtPct(double pct) {
        return String.format(Locale.ROOT, "%.1f%%", pct);
    }

    private static String fmtNum(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static String fmtInrCompact(long value) {
        double abs = Math.abs(value);
        String sign = value < 0 ? "-" : "";
        // 1 Crore = 10,000,000 INR
        double crores = abs / 1e7;
        if (crores >= 1000) {
            return String.format(Locale.ROOT, "%s₹%.1fK Cr", sign, crores / 1000.0);
        }
        return String.format(Locale.ROOT, "%s₹%.0f Cr", sign, crores);
    }
}
