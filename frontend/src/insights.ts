export type InsightTick = {
  symbol: string;
  name: string;
  sector?: string;
  industry?: string;
  price: number;
  previousClose: number;
  fiftyTwoWeekHigh?: number | null;
  fiftyTwoWeekLow?: number | null;
  twoHundredDayAverage?: number | null;
  marketCap?: number | null;
  trailingPe?: number | null;
  forwardPe?: number | null;
  sectoralPe?: number | null;
  sectoralPeSource?: string | null;
  pegRatio?: number | null;
  priceToBook?: number | null;
  evToEbitda?: number | null;
  dividendYield?: number | null;
  roe?: number | null;
  roce?: number | null;
  roa?: number | null;
  debtToEquity?: number | null;
  revenueGrowth?: number | null;
  earningsGrowth?: number | null;
  currentRatio?: number | null;
  freeCashflow?: number | null;
  operatingCashflow?: number | null;
  netIncome?: number | null;
  operatingMargin?: number | null;
  profitMargin?: number | null;
  heldByInsiders?: number | null;
  businessSummary?: string | null;
  fundamentalsLoaded?: boolean;
  signal?: string;
  score?: number | null;
};

export type InsightSignal = {
  signal: string;
  score: number;
  mode: string;
  sectoralPe: number | null;
  sectoralPeSource: string | null;
  bankOrFinancial: boolean;
  checksPassed: number;
  checksTotal: number;
};

export type InsightCard = {
  title: string;
  verdict: string;
  tone: 'good' | 'neutral' | 'warn';
  answer: string;
  highlights: string[];
};

const firstSentences = (text: string | null | undefined, count = 2): string | null => {
  if (!text) return null;
  const cleaned = text.replace(/\s+/g, ' ').trim();
  if (!cleaned) return null;
  const parts = cleaned.match(/[^.!?]+[.!?]+/g);
  if (!parts || parts.length === 0) return cleaned.slice(0, 260);
  return parts.slice(0, count).join(' ').trim();
};

const fmtPct = (ratio: number) => `${(ratio * 100).toFixed(1)}%`;

const fmtCrores = (val: number) => {
  const sign = val < 0 ? '-' : '';
  const cr = Math.abs(val) / 1e7;
  if (cr >= 1000) return `${sign}₹${(cr / 1000).toFixed(1)}K Cr`;
  return `${sign}₹${cr.toFixed(0)} Cr`;
};

const capTier = (mcap: number | null | undefined): string | null => {
  if (mcap == null || mcap <= 0) return null;
  const cr = mcap / 1e7;
  if (cr >= 20000) return `Large-cap (₹${(cr / 100000).toFixed(2)}L Cr)`;
  if (cr >= 5000) return `Mid-cap (₹${(cr / 1000).toFixed(1)}K Cr)`;
  return `Small-cap (₹${cr.toFixed(0)} Cr)`;
};

export function buildStockInsights(
  q: InsightTick,
  sig: InsightSignal | null
): InsightCard[] {
  const isEtf = q.symbol.endsWith('BEES') || q.name.toLowerCase().includes('etf');
  const isBank = sig?.bankOrFinancial ?? false;

  if (isEtf) {
    return [
      {
        title: 'Asset Overview',
        verdict: 'ETF',
        tone: 'neutral',
        answer: `${q.name} is an exchange-traded fund listed on NSE that tracks underlying commodity/index prices rather than operating an individual corporate business.`,
        highlights: [
          `Live Price: ₹${q.price.toFixed(2)}`,
          q.fiftyTwoWeekLow != null && q.fiftyTwoWeekHigh != null
            ? `52W Range: ₹${q.fiftyTwoWeekLow.toFixed(2)} – ₹${q.fiftyTwoWeekHigh.toFixed(2)}`
            : 'Equity ratios (P/E, ROE) do not apply to ETFs',
        ],
      },
    ];
  }

  const cards: InsightCard[] = [];

  // 1. Business Quality
  const summaryLead = firstSentences(q.businessSummary, 2);
  const tier = capTier(q.marketCap);
  const opm = q.operatingMargin;
  const npm = q.profitMargin;
  let bqVerdict = 'Overview';
  let bqTone: InsightCard['tone'] = 'neutral';
  if (opm != null && npm != null) {
    if (opm >= 0.18 && npm >= 0.1) {
      bqVerdict = 'High Margin';
      bqTone = 'good';
    } else if (opm > 0 && npm > 0) {
      bqVerdict = 'Profitable';
      bqTone = 'neutral';
    } else {
      bqVerdict = 'Margin Pressure';
      bqTone = 'warn';
    }
  }
  const bqAnswer = summaryLead
    ? summaryLead
    : `${q.name} operates in the ${q.industry || q.sector || 'Indian equity'} segment on NSE.${
        tier ? ` Classified as a ${tier} company.` : ''
      }`;
  const bqHighlights: string[] = [];
  if (q.sector || q.industry) bqHighlights.push(`${q.sector ?? 'Equity'}${q.industry ? ` · ${q.industry}` : ''}`);
  if (tier) bqHighlights.push(tier);
  if (opm != null) bqHighlights.push(`Operating margin: ${fmtPct(opm)}`);
  if (npm != null) bqHighlights.push(`Net margin: ${fmtPct(npm)}`);
  cards.push({
    title: 'Business Quality',
    verdict: bqVerdict,
    tone: bqTone,
    answer: bqAnswer,
    highlights: bqHighlights,
  });

  // 2. Industry Growth & Demand
  const revG = q.revenueGrowth;
  const earnG = q.earningsGrowth;
  const fwdPe = q.forwardPe;
  const trPe = q.trailingPe;
  const impliedFwdGrowth =
    trPe != null && fwdPe != null && trPe > 0 && fwdPe > 0 && trPe > fwdPe
      ? ((trPe / fwdPe) - 1) * 100
      : null;

  let igVerdict = 'Steady';
  let igTone: InsightCard['tone'] = 'neutral';
  const igParts: string[] = [];
  if (q.industry || q.sector) {
    igParts.push(`Operates in ${q.industry ?? q.sector}${q.sector && q.industry ? ` (${q.sector})` : ''}.`);
  }
  if (revG != null && earnG != null) {
    const revPct = revG * 100;
    const earnPct = earnG * 100;
    if (revPct >= 10 && earnPct >= 12) {
      igVerdict = 'Expanding';
      igTone = 'good';
      igParts.push(
        `Demand and profitability are expanding strongly with ${revPct.toFixed(1)}% YoY sales growth and ${earnPct.toFixed(1)}% YoY profit growth.`
      );
    } else if (revPct > 0 || earnPct > 0) {
      igVerdict = 'Moderate';
      igTone = 'neutral';
      igParts.push(
        `Sales grew ${revPct.toFixed(1)}% YoY while profit grew ${earnPct.toFixed(1)}% YoY, showing moderate expansion.`
      );
    } else {
      igVerdict = 'Contracting';
      igTone = 'warn';
      igParts.push(
        `Both sales (${revPct.toFixed(1)}% YoY) and earnings (${earnPct.toFixed(1)}% YoY) declined recently, pointing to cyclical or sector headwinds.`
      );
    }
  } else if (revG != null) {
    const revPct = revG * 100;
    igVerdict = revPct >= 10 ? 'Growing' : revPct > 0 ? 'Moderate' : 'Slowing';
    igTone = revPct >= 10 ? 'good' : revPct > 0 ? 'neutral' : 'warn';
    igParts.push(`Top-line revenue changed ${revPct.toFixed(1)}% YoY.`);
  } else {
    igParts.push('YoY revenue and earnings growth figures are not reported for this stock on Yahoo Finance.');
  }

  if (impliedFwdGrowth != null && impliedFwdGrowth >= 5) {
    igParts.push(
      `Forward P/E (${fwdPe!.toFixed(2)}x) is below trailing P/E (${trPe!.toFixed(2)}x), implying ~${impliedFwdGrowth.toFixed(0)}% expected earnings growth.`
    );
  }
  const igHighlights: string[] = [];
  if (revG != null) igHighlights.push(`Sales growth: ${fmtPct(revG)}`);
  if (earnG != null) igHighlights.push(`Profit growth: ${fmtPct(earnG)}`);
  if (sig?.sectoralPe != null) {
    igHighlights.push(`Sectoral P/E: ${sig.sectoralPe.toFixed(2)}x (${sig.sectoralPeSource ?? 'Peer'})`);
  }
  cards.push({
    title: 'Industry Growth & Demand',
    verdict: igVerdict,
    tone: igTone,
    answer: igParts.join(' '),
    highlights: igHighlights,
  });

  // 3. Economic Moat & Capital Efficiency
  const roe = q.roe;
  const roce = q.roce;
  const roa = q.roa;
  let moatVerdict = 'Unverified';
  let moatTone: InsightCard['tone'] = 'neutral';
  let moatAnswer = 'Return ratios (ROE/ROCE) are not yet available for this stock.';
  const moatHighlights: string[] = [];

  if (isBank) {
    if (roa != null || roe != null) {
      const strong = (roa ?? 0) >= 0.011 && (roe ?? 0) >= 0.14;
      moatVerdict = strong ? 'Strong Franchise' : (roa ?? 0) >= 0.008 ? 'Adequate' : 'Weak Returns';
      moatTone = strong ? 'good' : (roa ?? 0) >= 0.008 ? 'neutral' : 'warn';
      moatAnswer = strong
        ? `Healthy banking returns (ROA ${roa != null ? fmtPct(roa) : '—'}, ROE ${roe != null ? fmtPct(roe) : '—'}) indicate a strong deposit franchise and disciplined underwriting.`
        : `Banking returns show ROA of ${roa != null ? fmtPct(roa) : '—'} and ROE of ${roe != null ? fmtPct(roe) : '—'}. Watch credit quality and net interest margins.`;
    }
    if (roa != null) moatHighlights.push(`ROA: ${fmtPct(roa)}`);
    if (roe != null) moatHighlights.push(`ROE: ${fmtPct(roe)}`);
    if (q.priceToBook != null) moatHighlights.push(`P/B: ${q.priceToBook.toFixed(2)}x`);
  } else if (roe != null || roce != null) {
    const roePct = roe != null ? roe * 100 : null;
    const rocePct = roce != null ? roce * 100 : null;
    if ((roePct ?? 0) >= 15 && (rocePct ?? 20) >= 20) {
      moatVerdict = 'Strong Moat';
      moatTone = 'good';
      moatAnswer = `Superior capital efficiency (ROE ${roePct != null ? `${roePct.toFixed(1)}%` : '—'}${
        rocePct != null ? `, est. ROCE ${rocePct.toFixed(1)}%` : ''
      }) suggests durable competitive advantages and pricing power.`;
    } else if ((roePct ?? 0) >= 10) {
      moatVerdict = 'Moderate';
      moatTone = 'neutral';
      moatAnswer = `Moderate capital returns (ROE ${roePct != null ? `${roePct.toFixed(1)}%` : '—'}${
        rocePct != null ? `, est. ROCE ${rocePct.toFixed(1)}%` : ''
      }) indicate steady operations without exceptional pricing power yet.`;
    } else {
      moatVerdict = 'Weak Returns';
      moatTone = 'warn';
      moatAnswer = `Sub-10% return on equity (${roePct != null ? `${roePct.toFixed(1)}%` : '—'}) indicates high capital intensity or thin competitive moat.`;
    }
    if (roe != null) moatHighlights.push(`ROE: ${fmtPct(roe)}`);
    if (roce != null) moatHighlights.push(`ROCE (est.): ${fmtPct(roce)}`);
    if (opm != null) moatHighlights.push(`OPM: ${fmtPct(opm)}`);
  }
  cards.push({
    title: 'Competitive Advantage (Moat)',
    verdict: moatVerdict,
    tone: moatTone,
    answer: moatAnswer,
    highlights: moatHighlights,
  });

  // 4. Management Quality & Balance Sheet
  const de = q.debtToEquity;
  const insiders = q.heldByInsiders;
  const fcf = q.freeCashflow;
  const ocf = q.operatingCashflow;
  const pat = q.netIncome;
  const ocfRatio = ocf != null && pat != null && pat > 0 ? ocf / pat : null;

  let mgmtVerdict = 'Standard';
  let mgmtTone: InsightCard['tone'] = 'neutral';
  const mgmtParts: string[] = [];

  if (insiders != null) {
    mgmtParts.push(`Promoter / insider ownership is ${fmtPct(insiders)}${insiders >= 0.5 ? ' (high skin in the game)' : ''}.`);
  }
  if (!isBank && de != null) {
    if (de < 0.5) {
      mgmtParts.push(`Balance sheet leverage is conservative (Debt/Equity ${de.toFixed(2)}).`);
    } else if (de <= 1.0) {
      mgmtParts.push(`Balance sheet has moderate debt (Debt/Equity ${de.toFixed(2)}).`);
    } else {
      mgmtParts.push(`Balance sheet carries elevated debt (Debt/Equity ${de.toFixed(2)}).`);
    }
  }
  if (!isBank && fcf != null) {
    mgmtParts.push(
      fcf > 0
        ? `Generates positive free cash flow (${fmtCrores(fcf)})${ocfRatio != null ? ` with ${ocfRatio.toFixed(2)}x operating cash conversion` : ''}.`
        : `Free cash flow is currently negative (${fmtCrores(fcf)}).`
    );
  }
  if (mgmtParts.length === 0) {
    mgmtParts.push('Detailed promoter holding and cash-flow figures are unavailable for this ticker.');
  } else {
    const cleanDe = isBank || (de != null && de < 0.5);
    const cleanCash = isBank || (fcf != null && fcf > 0);
    if (cleanDe && cleanCash && (insiders == null || insiders >= 0.3)) {
      mgmtVerdict = 'Disciplined';
      mgmtTone = 'good';
    } else if ((!isBank && de != null && de > 1.0) || (!isBank && fcf != null && fcf < 0)) {
      mgmtVerdict = 'Watch Leverage/FCF';
      mgmtTone = 'warn';
    }
  }
  const mgmtHighlights: string[] = [];
  if (insiders != null) mgmtHighlights.push(`Insiders: ${fmtPct(insiders)}`);
  if (!isBank && de != null) mgmtHighlights.push(`D/E: ${de.toFixed(2)}`);
  if (!isBank && fcf != null) mgmtHighlights.push(`FCF: ${fmtCrores(fcf)}`);
  if (!isBank && q.currentRatio != null) mgmtHighlights.push(`Current ratio: ${q.currentRatio.toFixed(2)}`);
  cards.push({
    title: 'Management & Capital Allocation',
    verdict: mgmtVerdict,
    tone: mgmtTone,
    answer: mgmtParts.join(' '),
    highlights: mgmtHighlights,
  });

  // 5. Long-Term Potential & Valuation Fit
  const signal = sig?.signal ?? q.signal ?? 'N/A';
  const score = sig?.score ?? q.score;
  const ltParts: string[] = [];
  let ltVerdict = signal;
  let ltTone: InsightCard['tone'] =
    signal === 'BUY' ? 'good' : signal === 'SELL' ? 'warn' : 'neutral';

  if (signal !== 'N/A' && score != null) {
    ltParts.push(
      `Scores ${score}/100 (${signal}${sig ? ` · ${sig.checksPassed}/${sig.checksTotal} checks passed` : ''}).`
    );
  }
  if (trPe != null && sig?.sectoralPe != null && sig.sectoralPe > 0) {
    const ratio = trPe / sig.sectoralPe;
    if (ratio <= 0.95) {
      ltParts.push(`Valuation trades at a discount (${trPe.toFixed(2)}x P/E vs ${sig.sectoralPe.toFixed(2)}x ${sig.sectoralPeSource ?? 'benchmark'}).`);
    } else if (ratio <= 1.2) {
      ltParts.push(`Valuation is broadly in line with peers (${trPe.toFixed(2)}x P/E vs ${sig.sectoralPe.toFixed(2)}x).`);
    } else {
      ltParts.push(`Trades at a valuation premium (${trPe.toFixed(2)}x P/E vs ${sig.sectoralPe.toFixed(2)}x peer benchmark), so execution must stay strong.`);
    }
  }
  if (q.fiftyTwoWeekHigh != null && q.fiftyTwoWeekHigh > 0) {
    const offHigh = ((q.fiftyTwoWeekHigh - q.price) / q.fiftyTwoWeekHigh) * 100;
    const dmaNote =
      q.twoHundredDayAverage != null && q.twoHundredDayAverage > 0
        ? q.price >= q.twoHundredDayAverage
          ? 'above its 200-DMA'
          : 'below its 200-DMA'
        : null;
    ltParts.push(
      `Currently ${offHigh.toFixed(1)}% below its 52W high (₹${q.fiftyTwoWeekHigh.toFixed(2)})${dmaNote ? ` and trading ${dmaNote}` : ''}.`
    );
  }
  if (ltParts.length === 0) {
    ltParts.push('Insufficient valuation and fundamental metrics to form a long-term view yet.');
  }
  const ltHighlights: string[] = [];
  if (trPe != null) ltHighlights.push(`P/E: ${trPe.toFixed(2)}x`);
  if (q.pegRatio != null) ltHighlights.push(`PEG: ${q.pegRatio.toFixed(2)}`);
  if (q.dividendYield != null && q.dividendYield > 0) ltHighlights.push(`Div yield: ${fmtPct(q.dividendYield)}`);
  cards.push({
    title: 'Long-Term Potential & Valuation',
    verdict: ltVerdict,
    tone: ltTone,
    answer: ltParts.join(' '),
    highlights: ltHighlights,
  });

  return cards;
}
