package in.livetrade.news;

import in.livetrade.holdings.HoldingEntity;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Classifies live market/stock news headlines for macro shocks (war, crude oil, RBI rates, gold)
 * and matches affected stocks against the user's PostgreSQL holdings.
 */
@Component
public class NewsImpactAnalyzer {

    private static final List<String> WAR_KEYWORDS = List.of(
        "war", "missile", "airstrike", "military strike", "conflict escalat", "invasion",
        "ceasefire collapse", "border clash", "mideast", "middle east tension", "drone attack", "sanction"
    );
    private static final List<String> OIL_UP_KEYWORDS = List.of(
        "crude oil", "oil prices", "brent", "opec", "oil surge", "oil rally", "oil rises", "rising crude", "oil jumps"
    );
    private static final List<String> OIL_RISING_PHRASES = List.of(
        "rising crude", "rising oil", "oil rises", "oil rally", "rally in crude", "oil surge", "oil jumps",
        "brent spikes", "crude spikes", "oil spikes", "fuels inflation", "inflation risk", "oil worries"
    );
    private static final List<String> OIL_EASING_PHRASES = List.of(
        "crude oil plummets", "crude plummets", "oil plummets", "crude falls", "oil falls",
        "crude drops", "oil drops", "crude slides", "oil slides", "easing oil", "oil eases",
        "crude eases", "crude cools", "oil cools", "lower crude", "fall in crude", "drop in crude"
    );
    private static final List<String> GOLD_KEYWORDS = List.of("gold ", "bullion", "precious metal", "goldbees");
    private static final List<String> RBI_KEYWORDS = List.of("rbi", "repo rate", "monetary policy", "mpc", "central bank rate");
    private static final List<String> BULLISH_WORDS = List.of(
        "rally", "rallies", "surge", "surges", "jump", "jumps", "gain", "gains", "buyback", "order win",
        "wins order", "contract", "upgrade", "strong buy", "bullish", "record high", "profit jumps",
        "outperform", "dividend", "top pick", "picks ", "rebound", "recover", "boost", "rsi trending up"
    );
    private static final List<String> BEARISH_WORDS = List.of(
        "fall", "falls", "fell", "drop", "drops", "tumble", "tumbles", "plunge", "plunges", "slip", "slips",
        "sell-off", "selloff", "crash", "decline", "loss", "losses", "downgrade", "fraud", "penalty", "probe",
        "slump", "weak", "below vwap", "inflation risk", "worries", "mayhem", "hit ", "pressure"
    );

    public NewsAlert analyze(
        String id,
        String title,
        String summary,
        String source,
        String link,
        Instant publishedAt,
        List<HoldingEntity> holdings
    ) {
        String text = (title + " " + (summary != null ? summary : "")).toLowerCase(Locale.ROOT);

        Set<String> matchedHoldings = new LinkedHashSet<>();
        Set<String> affectedSectors = new LinkedHashSet<>();

        // 1. Direct holding symbol / company name match from PostgreSQL holdings
        for (HoldingEntity h : holdings) {
            String sym = h.getSymbol().toUpperCase(Locale.ROOT);
            String symLower = sym.toLowerCase(Locale.ROOT);
            String nameLower = h.getDisplayName().toLowerCase(Locale.ROOT);
            if (containsWord(text, symLower) || (nameLower.length() >= 3 && containsWord(text, nameLower))) {
                matchedHoldings.add(sym);
                if (h.getSector() != null && !h.getSector().isBlank()) {
                    affectedSectors.add(h.getSector());
                }
            }
        }

        // Common market sector/macro keyword matching against holdings
        boolean isWar = containsAny(text, WAR_KEYWORDS);
        boolean isOil = containsAny(text, OIL_UP_KEYWORDS);
        boolean oilRising = isOil && containsAny(text, OIL_RISING_PHRASES);
        boolean oilEasing = isOil && !oilRising && containsAny(text, OIL_EASING_PHRASES);
        boolean isGold = containsAny(text, GOLD_KEYWORDS);
        boolean isRbi = containsAny(text, RBI_KEYWORDS);
        boolean isItSector = containsWord(text, "nifty it") || containsWord(text, "it stocks");
        boolean isBankSector = containsWord(text, "psu bank") || containsWord(text, "nifty bank") || containsWord(text, "banking");
        boolean isMetalSector = containsWord(text, "metal") || containsWord(text, "steel") || containsWord(text, "aluminium");

        if (isItSector) {
            affectedSectors.add("IT");
            addHoldingsBySector(holdings, matchedHoldings, "it");
        }
        if (isBankSector) {
            affectedSectors.add("Banking");
            addHoldingsBySector(holdings, matchedHoldings, "bank", "financial");
        }
        if (isMetalSector) {
            affectedSectors.add("Metals");
            addHoldingsBySector(holdings, matchedHoldings, "metal", "mining");
        }

        String category = "MARKET NEWS";
        String impactSignal = "NEUTRAL";
        String actionHint = "MARKET UPDATE";
        String reason;

        boolean hasBullish = containsAny(text, BULLISH_WORDS);
        boolean hasBearish = containsAny(text, BEARISH_WORDS);

        if (isWar) {
            category = "GEOPOLITICAL / WAR";
            affectedSectors.add("Broad Market");
            affectedSectors.add("Defence");
            affectedSectors.add("Commodity / Gold");
            addHoldingsBySector(holdings, matchedHoldings, "defence", "commodity", "etf");
            impactSignal = "BEARISH";
            actionHint = "CAUTION · RISK-OFF / WATCH DEFENCE & GOLD";
            reason = "Geopolitical conflict typically triggers broad equity sell-offs and higher oil/inflation risk, while defence (e.g. BEL) and gold ETFs (GOLDBEES) often see defensive inflows.";
        } else if (isOil) {
            category = "CRUDE OIL";
            affectedSectors.add("Automobile");
            affectedSectors.add("Thermal Power");
            affectedSectors.add("Broad Market");
            addHoldingsBySector(holdings, matchedHoldings, "automobile", "power", "construction");
            if (oilEasing) {
                impactSignal = "BULLISH";
                actionHint = "UPSIDE · EASING INPUT COSTS";
                reason = "Falling crude oil lowers India's import bill, inflation pressure, and transport/input costs — supportive for autos, power, and broader Nifty sentiment.";
            } else {
                impactSignal = "BEARISH";
                actionHint = "CAUTION · RISING OIL / INFLATION RISK";
                reason = "Rising crude oil raises inflation and input/freight costs for India (net oil importer), pressuring autos, rate-sensitive stocks, and broad market margins.";
            }
        } else if (isGold) {
            category = "GOLD / COMMODITY";
            affectedSectors.add("Commodity / ETF");
            addHoldingsBySector(holdings, matchedHoldings, "commodity", "etf");
            if (hasBullish && !hasBearish) {
                impactSignal = "BULLISH";
                actionHint = "UPSIDE · SAFE-HAVEN DEMAND";
                reason = "Higher gold prices directly lift gold-backed ETFs such as GOLDBEES.";
            } else if (hasBearish) {
                impactSignal = "BEARISH";
                actionHint = "CAUTION · GOLD WEAKNESS";
                reason = "Softening gold prices can weigh on gold ETFs such as GOLDBEES in the near term.";
            } else {
                reason = "Gold market development relevant to gold holdings such as GOLDBEES.";
            }
        } else if (isRbi) {
            category = "RBI / RATES";
            affectedSectors.add("Banking & Financials");
            addHoldingsBySector(holdings, matchedHoldings, "bank", "financial", "psu finance");
            if (text.contains("rate cut") || text.contains("dovish") || text.contains("liquidity")) {
                impactSignal = "BULLISH";
                actionHint = "UPSIDE · RATE-SENSITIVE BOOST";
                reason = "Accommodative RBI policy lowers funding costs and supports credit growth across banks, NBFCs, and autos.";
            } else if (text.contains("rate hike") || text.contains("hawkish")) {
                impactSignal = "BEARISH";
                actionHint = "CAUTION · TIGHTER LIQUIDITY";
                reason = "Higher interest rates increase borrowing costs and can compress valuation multiples.";
            } else {
                reason = "RBI policy/liquidity update relevant to banking and financial holdings.";
            }
        } else {
            if (!matchedHoldings.isEmpty()) {
                category = "HOLDING ALERT";
            } else if (containsWord(text, "sensex") || containsWord(text, "nifty")) {
                category = "MARKET BROAD";
            }
            if (hasBullish && !hasBearish) {
                impactSignal = "BULLISH";
                actionHint = matchedHoldings.isEmpty() ? "POSITIVE SENTIMENT" : "WATCH · POSITIVE HOLDING NEWS";
                reason = matchedHoldings.isEmpty()
                    ? "Positive catalyst or market momentum detected in headline."
                    : "Positive catalyst or momentum reported for holding(s): " + String.join(", ", matchedHoldings) + ".";
            } else if (hasBearish && !hasBullish) {
                impactSignal = "BEARISH";
                actionHint = matchedHoldings.isEmpty() ? "CAUTION · WEAK SENTIMENT" : "REVIEW / CAUTION ON HOLDING";
                reason = matchedHoldings.isEmpty()
                    ? "Negative catalyst or broad market selling pressure reported."
                    : "Downside pressure or negative news reported affecting: " + String.join(", ", matchedHoldings) + ". Review fundamentals before deciding.";
            } else if (hasBearish) {
                impactSignal = "BEARISH";
                actionHint = matchedHoldings.isEmpty() ? "CAUTION · MIXED / VOLATILE" : "REVIEW HOLDING";
                reason = "Mixed-to-cautious headline mentioning " +
                    (matchedHoldings.isEmpty() ? "Indian equities." : String.join(", ", matchedHoldings) + ".");
            } else {
                reason = matchedHoldings.isEmpty()
                    ? "Live Indian stock market update."
                    : "Direct news mention for holding(s): " + String.join(", ", matchedHoldings) + ".";
            }
        }

        String severity = "LOW";
        if (!matchedHoldings.isEmpty() || isWar || isOil || isRbi) {
            severity = (!matchedHoldings.isEmpty() && !"NEUTRAL".equals(impactSignal)) || isWar ? "HIGH" : "MEDIUM";
        } else if (!"NEUTRAL".equals(impactSignal)) {
            severity = "MEDIUM";
        }

        return new NewsAlert(
            id,
            title,
            summary,
            source,
            link,
            publishedAt,
            category,
            impactSignal,
            actionHint,
            severity,
            reason,
            new ArrayList<>(matchedHoldings),
            new ArrayList<>(affectedSectors)
        );
    }

    private static void addHoldingsBySector(List<HoldingEntity> holdings, Set<String> out, String... sectorNeedles) {
        for (HoldingEntity h : holdings) {
            if (h.getSector() == null) continue;
            String sec = h.getSector().toLowerCase(Locale.ROOT);
            for (String needle : sectorNeedles) {
                if (sec.contains(needle)) {
                    out.add(h.getSymbol().toUpperCase(Locale.ROOT));
                    break;
                }
            }
        }
    }

    private static boolean containsAny(String text, List<String> phrases) {
        for (String p : phrases) {
            if (text.contains(p)) return true;
        }
        return false;
    }

    private static boolean containsWord(String text, String needle) {
        if (needle.isBlank()) return false;
        Pattern p = Pattern.compile("(?<![a-z0-9])" + Pattern.quote(needle) + "(?![a-z0-9])");
        return p.matcher(text).find();
    }
}
