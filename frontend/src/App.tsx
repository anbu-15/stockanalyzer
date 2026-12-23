import { FormEvent, useEffect, useMemo, useRef, useState } from 'react';
import { Client } from '@stomp/stompjs';
import SockJS from 'sockjs-client';
import { apiFetch, setStoredToken, wsEndpointUrl } from './api';
import { buildStockInsights } from './insights';

type Holding = {
  id: number;
  symbol: string;
  displayName: string;
  sector: string | null;
  qty: number | null;
  avgBuyPrice: number | null;
  recordedPrice: number | null;
  recordedDate: string | null;
  confirmed: boolean;
};

type NewsAlert = {
  id: string;
  title: string;
  summary: string;
  source: string;
  link: string;
  publishedAt: string;
  category: string;
  impactSignal: 'BULLISH' | 'BEARISH' | 'NEUTRAL';
  actionHint: string;
  severity: 'HIGH' | 'MEDIUM' | 'LOW';
  impactReason: string;
  affectedHoldings: string[];
  affectedSectors: string[];
};

type NewsResponse = {
  items: NewsAlert[];
  totalCount: number;
  highImpactCount: number;
  holdingImpactCount: number;
  pollIntervalSeconds: number;
  lastChecked: string | null;
  error: string | null;
};

type Tick = {
  symbol: string;
  name: string;
  series?: string;
  isin?: string;
  exchange?: string;
  currency?: string;
  sector?: string;
  industry?: string;
  price: number;
  previousClose: number;
  change: number;
  changePercent: number;
  dayHigh?: number | null;
  dayLow?: number | null;
  fiftyTwoWeekHigh?: number | null;
  fiftyTwoWeekLow?: number | null;
  volume?: number | null;
  marketCap?: number | null;
  trailingPe?: number | null;
  forwardPe?: number | null;
  sectoralPe?: number | null;
  sectoralPeSource?: string | null;
  pegRatio?: number | null;
  priceToBook?: number | null;
  evToEbitda?: number | null;
  epsTtm?: number | null;
  epsForward?: number | null;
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
  analystRating?: string | null;
  businessSummary?: string | null;
  fundamentalsLoaded?: boolean;
  signal?: string;
  score?: number | null;
  evaluationMode?: string;
  marketTime?: string;
  timestamp?: string;
};

type CheckItem = {
  category: string;
  label: string;
  value: string;
  target: string;
  status: 'PASS' | 'WARN' | 'FAIL' | 'NA';
};

type SignalDetail = {
  symbol: string;
  signal: string;
  score: number;
  mode: string;
  reason: string;
  sectoralPe: number | null;
  sectoralPeSource: string | null;
  bankOrFinancial: boolean;
  checksPassed: number;
  checksTotal: number;
  checks: CheckItem[];
};

type ApiStatus = {
  provider: string;
  universeSource: string;
  storage: string;
  totalUniverse: number;
  loadedCount: number;
  syncInProgress: boolean;
  enrichInProgress: boolean;
  updateIntervalSeconds: number;
  marketMedianPe: number | null;
  buyCount: number;
  holdCount: number;
  sellCount: number;
  naCount: number;
  fundamentalsLoadedCount: number;
  lastUpdated: string | null;
  error: string | null;
};

type TabKey = 'holdings' | 'all';
type ThemeMode = 'dark' | 'light';
type AuthPhase = 'checking' | 'locked' | 'ready';
type BeforeInstallPromptEvent = Event & { prompt: () => Promise<void>; userChoice: Promise<{ outcome: string }> };
type NewsFilter = 'all' | 'holdings' | 'bearish' | 'bullish' | 'macro';
type FilterMode = 'all' | 'buy' | 'hold' | 'sell' | 'fundamental' | 'gainers' | 'losers' | 'eq';
type SortField =
  | 'symbol'
  | 'price'
  | 'changePercent'
  | 'trailingPe'
  | 'sectoralPe'
  | 'pegRatio'
  | 'priceToBook'
  | 'roe'
  | 'score'
  | 'marketCap';
type HoldingSortField =
  | 'displayName'
  | 'invested'
  | 'currentValue'
  | 'allocation'
  | 'pnl'
  | 'pnlPct'
  | 'dayPct'
  | 'pe'
  | 'score';
type SortDir = 'asc' | 'desc';

const formatPrice = (value: number | null | undefined, currency = 'INR') => {
  if (value == null || Number.isNaN(value)) return '—';
  const prefix = currency === 'INR' ? '₹' : `${currency} `;
  return `${prefix}${value.toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
};

const formatSignedPrice = (value: number) => {
  const sign = value > 0 ? '+' : value < 0 ? '-' : '';
  return `${sign}₹${Math.abs(value).toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
};

const formatMultiple = (value: number | null | undefined) => {
  if (value == null || !Number.isFinite(value)) return '—';
  return `${value.toFixed(2)}x`;
};

const formatPctRatio = (value: number | null | undefined) => {
  if (value == null || !Number.isFinite(value)) return '—';
  return `${(value * 100).toFixed(1)}%`;
};

const formatMarketCap = (value: number | null | undefined) => {
  if (value == null || !Number.isFinite(value) || value <= 0) return '—';
  const cr = value / 1e7;
  if (cr >= 100000) return `₹${(cr / 100000).toFixed(2)}L Cr`;
  if (cr >= 1000) return `₹${(cr / 1000).toFixed(1)}K Cr`;
  return `₹${cr.toFixed(0)} Cr`;
};

const formatRange = (low: number | null | undefined, high: number | null | undefined) => {
  if (low == null || high == null) return '—';
  return `${formatPrice(low)} – ${formatPrice(high)}`;
};

const formatMarketTime = (iso: string | null | undefined) => {
  if (!iso) return '—';
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return '—';
  return date.toLocaleString('en-IN', {
    timeZone: 'Asia/Kolkata',
    day: '2-digit',
    month: 'short',
    hour: '2-digit',
    minute: '2-digit',
    hour12: true,
  });
};

const signalClass = (signal: string | undefined) => {
  if (signal === 'BUY') return 'sig sig-buy';
  if (signal === 'SELL') return 'sig sig-sell';
  if (signal === 'HOLD') return 'sig sig-hold';
  return 'sig sig-na';
};

const statusGlyph = (status: CheckItem['status']) => {
  if (status === 'PASS') return '✔';
  if (status === 'WARN') return '~';
  if (status === 'FAIL') return '✖';
  return '—';
};

type HoldingFormState = {
  editingSymbol: string | null;
  symbol: string;
  displayName: string;
  sector: string;
  qty: string;
  avgBuyPrice: string;
  recordedPrice: string;
};

const emptyForm: HoldingFormState = {
  editingSymbol: null,
  symbol: '',
  displayName: '',
  sector: '',
  qty: '',
  avgBuyPrice: '',
  recordedPrice: '',
};

const getInitialTheme = (): ThemeMode => {
  try {
    const saved = window.localStorage.getItem('livetrade-theme');
    if (saved === 'light' || saved === 'dark') return saved;
    if (window.matchMedia?.('(prefers-color-scheme: light)').matches) return 'light';
  } catch {}
  return 'dark';
};

export default function App() {
  const [theme, setTheme] = useState<ThemeMode>(getInitialTheme);
  const [authPhase, setAuthPhase] = useState<AuthPhase>('checking');
  const [authRequired, setAuthRequired] = useState(false);
  const [passcodeInput, setPasscodeInput] = useState('');
  const [authError, setAuthError] = useState<string | null>(null);
  const [authBusy, setAuthBusy] = useState(false);
  const [installPrompt, setInstallPrompt] = useState<BeforeInstallPromptEvent | null>(null);
  const [activeTab, setActiveTab] = useState<TabKey>('holdings');
  const [holdings, setHoldings] = useState<Holding[]>([]);
  const [holdingsError, setHoldingsError] = useState<string | null>(null);
  const [holdingsLoaded, setHoldingsLoaded] = useState(false);

  const [formOpen, setFormOpen] = useState(false);
  const [form, setForm] = useState<HoldingFormState>(emptyForm);
  const [formError, setFormError] = useState<string | null>(null);
  const [formSaving, setFormSaving] = useState(false);

  const [ticks, setTicks] = useState<Record<string, Tick>>({});
  const [status, setStatus] = useState<ApiStatus | null>(null);
  const [connected, setConnected] = useState(false);

  // All-stocks filters
  const [search, setSearch] = useState('');
  const [filter, setFilter] = useState<FilterMode>('all');
  const [sortField, setSortField] = useState<SortField>('marketCap');
  const [sortDir, setSortDir] = useState<SortDir>('desc');
  const [pageSize, setPageSize] = useState<number>(100);
  const [page, setPage] = useState(1);

  // Holdings sorting
  const [holdingSort, setHoldingSort] = useState<HoldingSortField>('invested');
  const [holdingSortDir, setHoldingSortDir] = useState<SortDir>('desc');

  // Detail modal
  const [selectedSymbol, setSelectedSymbol] = useState<string | null>(null);
  const [selectedQuote, setSelectedQuote] = useState<Tick | null>(null);
  const [signalDetail, setSignalDetail] = useState<SignalDetail | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [detailError, setDetailError] = useState<string | null>(null);

  // Live news & notifications
  const [newsOpen, setNewsOpen] = useState(false);
  const [newsItems, setNewsItems] = useState<NewsAlert[]>([]);
  const [newsLastChecked, setNewsLastChecked] = useState<string | null>(null);
  const [newsError, setNewsError] = useState<string | null>(null);
  const [newsLoading, setNewsLoading] = useState(false);
  const [newsFilter, setNewsFilter] = useState<NewsFilter>('all');
  const [unreadNewsIds, setUnreadNewsIds] = useState<Record<string, boolean>>({});
  const [toastAlert, setToastAlert] = useState<NewsAlert | null>(null);

  const pendingBatchRef = useRef<Tick[]>([]);
  const seenNewsRef = useRef<Set<string>>(new Set());

  useEffect(() => {
    document.documentElement.setAttribute('data-theme', theme);
    const metaTheme = document.querySelector('meta[name="theme-color"]');
    if (metaTheme) {
      metaTheme.setAttribute('content', theme === 'dark' ? '#0b1020' : '#f3f6fb');
    }
    try {
      window.localStorage.setItem('livetrade-theme', theme);
    } catch {}
  }, [theme]);

  useEffect(() => {
    const onBeforeInstall = (e: Event) => {
      e.preventDefault();
      setInstallPrompt(e as BeforeInstallPromptEvent);
    };
    window.addEventListener('beforeinstallprompt', onBeforeInstall);
    return () => window.removeEventListener('beforeinstallprompt', onBeforeInstall);
  }, []);

  useEffect(() => {
    apiFetch('/api/auth/status')
      .then((r) => r.json())
      .then((data: { authRequired: boolean; authenticated: boolean }) => {
        setAuthRequired(!!data.authRequired);
        setAuthPhase(data.authRequired && !data.authenticated ? 'locked' : 'ready');
      })
      .catch(() => {
        setAuthPhase('ready');
      });
  }, []);

  const handleUnauthorized = () => {
    setStoredToken(null);
    setAuthRequired(true);
    setAuthPhase('locked');
  };

  const loadHoldings = () =>
    apiFetch('/api/holdings')
      .then((r) => {
        if (r.status === 401) {
          handleUnauthorized();
          throw new Error('401');
        }
        if (!r.ok) throw new Error(`HTTP ${r.status}`);
        return r.json();
      })
      .then((list: Holding[]) => {
        setHoldings(list);
        setHoldingsError(null);
      })
      .catch((err) => {
        if (String(err?.message) !== '401') {
          setHoldingsError('Unable to load holdings from database.');
        }
      })
      .finally(() => setHoldingsLoaded(true));

  useEffect(() => {
    if (authPhase !== 'ready') return;

    const loadStatus = () =>
      apiFetch('/api/status')
        .then((r) => {
          if (r.status === 401) { handleUnauthorized(); return null; }
          return r.json();
        })
        .then((s: ApiStatus | null) => { if (s) setStatus(s); })
        .catch(() => {});

    const loadInitialTicks = () =>
      apiFetch('/api/ticks')
        .then((r) => {
          if (r.status === 401) { handleUnauthorized(); return null; }
          return r.json();
        })
        .then((list: Tick[] | null) => {
          if (Array.isArray(list) && list.length > 0) {
            setTicks((prev) => {
              const next = { ...prev };
              for (const t of list) {
                next[t.symbol] = t;
              }
              return next;
            });
          }
        })
        .catch(() => {});

    const loadInitialNews = () =>
      apiFetch('/api/news')
        .then((r) => {
          if (r.status === 401) { handleUnauthorized(); return null; }
          return r.json();
        })
        .then((data: NewsResponse | null) => {
          if (data && Array.isArray(data.items)) {
            setNewsItems(data.items);
            setNewsLastChecked(data.lastChecked);
            setNewsError(data.error);
            const unread: Record<string, boolean> = {};
            data.items.forEach((item) => {
              seenNewsRef.current.add(item.id);
              if (item.severity === 'HIGH' || item.affectedHoldings.length > 0) {
                unread[item.id] = true;
              }
            });
            setUnreadNewsIds(unread);
          }
        })
        .catch(() => {});

    loadHoldings();
    loadStatus();
    loadInitialTicks();
    loadInitialNews();

    const statusTimer = window.setInterval(loadStatus, 4000);
    const newsTimer = window.setInterval(loadInitialNews, 30000);
    const flushTimer = window.setInterval(() => {
      if (pendingBatchRef.current.length === 0) return;
      const incoming = pendingBatchRef.current;
      pendingBatchRef.current = [];
      setTicks((prev) => {
        const next = { ...prev };
        for (const t of incoming) {
          next[t.symbol] = t;
        }
        return next;
      });
    }, 350);

    const client = new Client({
      webSocketFactory: () => new SockJS(wsEndpointUrl()),
      reconnectDelay: 3000,
      onConnect: () => {
        setConnected(true);
        client.subscribe('/topic/market-batch', (message) => {
          const batch = JSON.parse(message.body) as Tick[];
          if (Array.isArray(batch) && batch.length > 0) {
            pendingBatchRef.current.push(...batch);
          }
        });
        client.subscribe('/topic/market-news', (message) => {
          const incoming = JSON.parse(message.body) as NewsAlert[];
          if (Array.isArray(incoming) && incoming.length > 0) {
            const fresh = incoming.filter((item) => !seenNewsRef.current.has(item.id));
            incoming.forEach((item) => seenNewsRef.current.add(item.id));
            if (fresh.length > 0) {
              setNewsItems((prev) => {
                const map = new Map<string, NewsAlert>();
                fresh.forEach((a) => map.set(a.id, a));
                prev.forEach((a) => {
                  if (!map.has(a.id)) map.set(a.id, a);
                });
                return Array.from(map.values()).slice(0, 60);
              });
              setNewsLastChecked(new Date().toISOString());
              setUnreadNewsIds((prev) => {
                const next = { ...prev };
                fresh.forEach((a) => {
                  next[a.id] = true;
                });
                return next;
              });
              const topAlert =
                fresh.find((a) => a.severity === 'HIGH' || a.affectedHoldings.length > 0) ?? fresh[0];
              if (topAlert) {
                setToastAlert(topAlert);
              }
            }
          }
        });
      },
      onWebSocketClose: () => setConnected(false),
      onStompError: () => setConnected(false),
    });
    client.activate();

    return () => {
      window.clearInterval(statusTimer);
      window.clearInterval(newsTimer);
      window.clearInterval(flushTimer);
      client.deactivate();
    };
  }, [authPhase]);

  const confirmedHoldings = useMemo(
    () => holdings.filter((h) => h.confirmed && h.qty != null && h.avgBuyPrice != null),
    [holdings]
  );

  const unconfirmedHoldings = useMemo(
    () => holdings.filter((h) => !h.confirmed || h.qty == null || h.avgBuyPrice == null),
    [holdings]
  );

  const totalInvested = useMemo(
    () => confirmedHoldings.reduce((acc, h) => acc + (h.qty ?? 0) * (h.avgBuyPrice ?? 0), 0),
    [confirmedHoldings]
  );

  const holdingRows = useMemo(() => {
    return confirmedHoldings.map((h) => {
      const tick = ticks[h.symbol];
      const qty = h.qty ?? 0;
      const avgBuy = h.avgBuyPrice ?? 0;
      const livePrice = tick?.price ?? h.recordedPrice ?? avgBuy;
      const isLive = tick != null;
      const invested = qty * avgBuy;
      const currentValue = qty * livePrice;
      const pnl = currentValue - invested;
      const pnlPct = invested > 0 ? (pnl / invested) * 100 : 0;
      const allocation = totalInvested > 0 ? (invested / totalInvested) * 100 : 0;
      const dayPnl = tick ? qty * tick.change : 0;
      const dayPct = tick?.changePercent ?? 0;
      return {
        ...h,
        tick,
        qty,
        avgBuy,
        livePrice,
        isLive,
        invested,
        currentValue,
        allocation,
        pnl,
        pnlPct,
        dayPnl,
        dayPct,
      };
    });
  }, [confirmedHoldings, ticks, totalInvested]);

  const sortedHoldings = useMemo(() => {
    const list = [...holdingRows];
    const asc = holdingSortDir === 'asc';
    const numVal = (v: number | null | undefined) => {
      if (v == null || !Number.isFinite(v)) return asc ? Number.POSITIVE_INFINITY : Number.NEGATIVE_INFINITY;
      return v;
    };
    list.sort((a, b) => {
      let cmp = 0;
      if (holdingSort === 'displayName') cmp = a.displayName.localeCompare(b.displayName);
      else if (holdingSort === 'invested') cmp = a.invested - b.invested;
      else if (holdingSort === 'currentValue') cmp = a.currentValue - b.currentValue;
      else if (holdingSort === 'allocation') cmp = a.allocation - b.allocation;
      else if (holdingSort === 'pnl') cmp = a.pnl - b.pnl;
      else if (holdingSort === 'pnlPct') cmp = a.pnlPct - b.pnlPct;
      else if (holdingSort === 'dayPct') cmp = a.dayPct - b.dayPct;
      else if (holdingSort === 'pe') cmp = numVal(a.tick?.trailingPe) - numVal(b.tick?.trailingPe);
      else if (holdingSort === 'score') cmp = numVal(a.tick?.score) - numVal(b.tick?.score);
      return asc ? cmp : -cmp;
    });
    return list;
  }, [holdingRows, holdingSort, holdingSortDir]);

  const portfolio = useMemo(() => {
    let invested = 0;
    let currentValue = 0;
    let dayPnl = 0;
    let buy = 0;
    let hold = 0;
    let sell = 0;
    for (const r of holdingRows) {
      invested += r.invested;
      currentValue += r.currentValue;
      dayPnl += r.dayPnl;
      if (r.tick?.signal === 'BUY') buy++;
      else if (r.tick?.signal === 'HOLD') hold++;
      else if (r.tick?.signal === 'SELL') sell++;
    }
    const pnl = currentValue - invested;
    const pnlPct = invested > 0 ? (pnl / invested) * 100 : 0;
    const prevValue = currentValue - dayPnl;
    const dayPct = prevValue > 0 ? (dayPnl / prevValue) * 100 : 0;
    return { invested, currentValue, pnl, pnlPct, dayPnl, dayPct, buy, hold, sell };
  }, [holdingRows]);

  const allTicks = useMemo(() => Object.values(ticks), [ticks]);

  const stats = useMemo(() => {
    let gainers = 0;
    let losers = 0;
    let unchanged = 0;
    let buy = 0;
    let hold = 0;
    let sell = 0;
    let fundamentals = 0;
    for (const t of allTicks) {
      if (t.changePercent > 0) gainers++;
      else if (t.changePercent < 0) losers++;
      else unchanged++;

      if (t.signal === 'BUY') buy++;
      else if (t.signal === 'HOLD') hold++;
      else if (t.signal === 'SELL') sell++;

      if (t.fundamentalsLoaded) fundamentals++;
    }
    return { gainers, losers, unchanged, buy, hold, sell, fundamentals };
  }, [allTicks]);

  const filteredAndSorted = useMemo(() => {
    const q = search.trim().toLowerCase();
    const list = allTicks.filter((t) => {
      if (filter === 'buy' && t.signal !== 'BUY') return false;
      if (filter === 'hold' && t.signal !== 'HOLD') return false;
      if (filter === 'sell' && t.signal !== 'SELL') return false;
      if (filter === 'fundamental' && !t.fundamentalsLoaded) return false;
      if (filter === 'gainers' && t.changePercent <= 0) return false;
      if (filter === 'losers' && t.changePercent >= 0) return false;
      if (filter === 'eq' && t.series !== 'EQ') return false;
      if (!q) return true;
      return (
        t.symbol.toLowerCase().includes(q) ||
        t.name.toLowerCase().includes(q) ||
        (t.sector && t.sector.toLowerCase().includes(q)) ||
        (t.isin && t.isin.toLowerCase().includes(q))
      );
    });

    const numVal = (v: number | null | undefined, asc: boolean) => {
      if (v == null || !Number.isFinite(v)) return asc ? Number.POSITIVE_INFINITY : Number.NEGATIVE_INFINITY;
      return v;
    };

    list.sort((a, b) => {
      const asc = sortDir === 'asc';
      let cmp = 0;
      if (sortField === 'symbol') cmp = a.symbol.localeCompare(b.symbol);
      else cmp = numVal(a[sortField] as number | null | undefined, asc) - numVal(b[sortField] as number | null | undefined, asc);
      return asc ? cmp : -cmp;
    });
    return list;
  }, [allTicks, search, filter, sortField, sortDir]);

  useEffect(() => {
    setPage(1);
  }, [search, filter, sortField, sortDir, pageSize]);

  const totalPages = pageSize === 0 ? 1 : Math.max(1, Math.ceil(filteredAndSorted.length / pageSize));
  const safePage = Math.min(page, totalPages);
  const visibleRows = useMemo(() => {
    if (pageSize === 0) return filteredAndSorted;
    const start = (safePage - 1) * pageSize;
    return filteredAndSorted.slice(start, start + pageSize);
  }, [filteredAndSorted, safePage, pageSize]);

  const handleSort = (field: SortField) => {
    if (sortField === field) setSortDir((d) => (d === 'asc' ? 'desc' : 'asc'));
    else {
      setSortField(field);
      setSortDir(field === 'symbol' || field === 'trailingPe' || field === 'pegRatio' ? 'asc' : 'desc');
    }
  };

  const handleHoldingSort = (field: HoldingSortField) => {
    if (holdingSort === field) setHoldingSortDir((d) => (d === 'asc' ? 'desc' : 'asc'));
    else {
      setHoldingSort(field);
      setHoldingSortDir(field === 'displayName' || field === 'pe' ? 'asc' : 'desc');
    }
  };

  const sortIndicator = (field: SortField) => (sortField !== field ? '' : sortDir === 'asc' ? ' ↑' : ' ↓');
  const hSortIndicator = (field: HoldingSortField) =>
    holdingSort !== field ? '' : holdingSortDir === 'asc' ? ' ↑' : ' ↓';

  const openDetail = async (symbol: string) => {
    setSelectedSymbol(symbol);
    setSelectedQuote(ticks[symbol] ?? null);
    setSignalDetail(null);
    setDetailError(null);
    setDetailLoading(true);
    try {
      const resp = await apiFetch(`/api/detail/${encodeURIComponent(symbol)}`);
      const payload = await resp.json().catch(() => null);
      if (!resp.ok || !payload) {
        setDetailError(payload?.error ?? 'Failed to load stock detail and signal breakdown.');
        return;
      }
      if (payload.quote) {
        const quote = payload.quote as Tick;
        setSelectedQuote(quote);
        setTicks((prev) => ({ ...prev, [quote.symbol]: { ...quote, businessSummary: undefined } }));
      }
      if (payload.evaluation) {
        setSignalDetail(payload.evaluation as SignalDetail);
      } else {
        setDetailError('No signal evaluation available for this symbol yet.');
      }
    } catch {
      setDetailError('Unable to reach backend detail endpoint.');
    } finally {
      setDetailLoading(false);
    }
  };

  const openAddForm = () => {
    setForm(emptyForm);
    setFormError(null);
    setFormOpen(true);
  };

  const openEditForm = (h: Holding) => {
    setForm({
      editingSymbol: h.symbol,
      symbol: h.symbol,
      displayName: h.displayName,
      sector: h.sector ?? '',
      qty: h.qty != null ? String(h.qty) : '',
      avgBuyPrice: h.avgBuyPrice != null ? String(h.avgBuyPrice) : '',
      recordedPrice: h.recordedPrice != null ? String(h.recordedPrice) : '',
    });
    setFormError(null);
    setFormOpen(true);
  };

  const saveHolding = async (e: FormEvent) => {
    e.preventDefault();
    setFormError(null);
    const sym = form.symbol.trim().toUpperCase();
    const qtyNum = form.qty ? Number(form.qty) : null;
    const avgNum = form.avgBuyPrice ? Number(form.avgBuyPrice) : null;
    const recNum = form.recordedPrice ? Number(form.recordedPrice) : null;
    if (!sym || !form.displayName.trim()) {
      setFormError('Symbol and Name are required.');
      return;
    }
    setFormSaving(true);
    try {
      const url = form.editingSymbol ? `/api/holdings/${encodeURIComponent(form.editingSymbol)}` : '/api/holdings';
      const method = form.editingSymbol ? 'PUT' : 'POST';
      const resp = await apiFetch(url, {
        method,
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          symbol: sym,
          displayName: form.displayName.trim(),
          sector: form.sector.trim() || null,
          qty: qtyNum,
          avgBuyPrice: avgNum,
          recordedPrice: recNum,
          confirmed: qtyNum != null && avgNum != null,
        }),
      });
      if (!resp.ok) {
        const err = await resp.json().catch(() => ({}));
        setFormError(err.error ?? `Save failed (HTTP ${resp.status}).`);
        return;
      }
      setFormOpen(false);
      await loadHoldings();
    } catch {
      setFormError('Unable to save holding to database.');
    } finally {
      setFormSaving(false);
    }
  };

  const deleteHolding = async (symbol: string) => {
    try {
      const resp = await apiFetch(`/api/holdings/${encodeURIComponent(symbol)}`, { method: 'DELETE' });
      if (resp.ok) {
        await loadHoldings();
      }
    } catch {}
  };

  const openNewsDrawer = () => {
    setNewsOpen(true);
    setToastAlert(null);
    setUnreadNewsIds({});
  };

  const refreshNewsNow = async () => {
    setNewsLoading(true);
    try {
      const resp = await apiFetch('/api/news/refresh', { method: 'POST' });
      if (resp.ok) {
        const data = (await resp.json()) as NewsResponse;
        if (Array.isArray(data.items)) {
          setNewsItems(data.items);
          setNewsLastChecked(data.lastChecked);
          setNewsError(data.error);
          data.items.forEach((i) => seenNewsRef.current.add(i.id));
        }
      }
    } catch {
      setNewsError('Failed to refresh live market news.');
    } finally {
      setNewsLoading(false);
    }
  };

  const unreadCount = useMemo(() => Object.keys(unreadNewsIds).length, [unreadNewsIds]);
  const holdingsNewsCount = useMemo(
    () => newsItems.filter((n) => n.affectedHoldings.length > 0).length,
    [newsItems]
  );
  const filteredNews = useMemo(() => {
    return newsItems.filter((n) => {
      if (newsFilter === 'holdings') return n.affectedHoldings.length > 0;
      if (newsFilter === 'bearish') return n.impactSignal === 'BEARISH';
      if (newsFilter === 'bullish') return n.impactSignal === 'BULLISH';
      if (newsFilter === 'macro') {
        return (
          n.category.includes('WAR') ||
          n.category.includes('OIL') ||
          n.category.includes('RBI') ||
          n.category.includes('GOLD')
        );
      }
      return true;
    });
  }, [newsItems, newsFilter]);

  const handleUnlock = async (e: FormEvent) => {
    e.preventDefault();
    if (!passcodeInput.trim()) return;
    setAuthError(null);
    setAuthBusy(true);
    try {
      const resp = await apiFetch('/api/auth/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ passcode: passcodeInput }),
      });
      const payload = await resp.json().catch(() => ({}));
      if (!resp.ok) {
        setAuthError(payload.error ?? 'Incorrect passcode.');
        return;
      }
      if (payload.token) {
        setStoredToken(payload.token);
      }
      setPasscodeInput('');
      setAuthPhase('ready');
    } catch {
      setAuthError('Unable to reach authentication endpoint.');
    } finally {
      setAuthBusy(false);
    }
  };

  const handleLock = async () => {
    await apiFetch('/api/auth/logout', { method: 'POST' }).catch(() => {});
    setStoredToken(null);
    setConnected(false);
    setAuthPhase('locked');
  };

  const triggerInstall = async () => {
    if (!installPrompt) return;
    await installPrompt.prompt();
    await installPrompt.userChoice.catch(() => {});
    setInstallPrompt(null);
  };

  const totalUniverse = status?.totalUniverse ?? 0;
  const loadedCount = allTicks.length;
  const syncPct = totalUniverse > 0 ? Math.min(100, Math.round((loadedCount / totalUniverse) * 100)) : 0;

  if (authPhase === 'checking') {
    return (
      <main className="auth-shell">
        <div className="auth-card">
          <div className="eyebrow">INDIAN EQUITY MONITOR</div>
          <h2>LiveTrade <span>Monitor</span></h2>
          <p className="muted">Connecting to backend…</p>
        </div>
      </main>
    );
  }

  if (authPhase === 'locked') {
    return (
      <main className="auth-shell">
        <div className="auth-card">
          <div className="auth-top">
            <div>
              <div className="eyebrow">PERSONAL PORTFOLIO LOCK</div>
              <h2>LiveTrade <span>Monitor</span></h2>
            </div>
            <button
              type="button"
              className="theme-btn"
              onClick={() => setTheme((t) => (t === 'dark' ? 'light' : 'dark'))}
            >
              {theme === 'dark' ? 'Light' : 'Dark'}
            </button>
          </div>
          <p className="muted">Enter your app passcode (`APP_PASSCODE`) to access your holdings, live NSE quotes, and alerts.</p>
          <form className="holding-form" onSubmit={handleUnlock}>
            <label>
              Passcode
              <input
                type="password"
                value={passcodeInput}
                onChange={(e) => setPasscodeInput(e.target.value)}
                placeholder="Enter passcode"
                autoFocus
                required
              />
            </label>
            {authError && <div className="lookup-error">{authError}</div>}
            <button type="submit" className="btn-primary" disabled={authBusy}>
              {authBusy ? 'Unlocking…' : 'Unlock Dashboard'}
            </button>
          </form>
        </div>
      </main>
    );
  }

  return (
    <main className="shell">
      <header>
        <div>
          <div className="eyebrow">INDIAN EQUITY MONITOR &amp; PORTFOLIO</div>
          <h1>
            LiveTrade <span>Monitor</span>
          </h1>
          <p>Holdings stored in PostgreSQL · Live NSE quotes, P/E, Sectoral P/E &amp; fundamentals from Yahoo Finance</p>
        </div>
        <div className="header-actions">
          {installPrompt && (
            <button type="button" className="btn-primary" onClick={triggerInstall}>
              + Install App
            </button>
          )}
          {authRequired && (
            <button type="button" className="theme-btn" onClick={handleLock} title="Lock dashboard">
              Lock
            </button>
          )}
          <button
            type="button"
            className="theme-btn"
            onClick={() => setTheme((t) => (t === 'dark' ? 'light' : 'dark'))}
            title={theme === 'dark' ? 'Switch to Light mode' : 'Switch to Dark mode'}
            aria-label={theme === 'dark' ? 'Switch to Light mode' : 'Switch to Dark mode'}
          >
            {theme === 'dark' ? (
              <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                <circle cx="12" cy="12" r="4" />
                <path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M6.34 17.66l-1.41 1.41M19.07 4.93l-1.41 1.41" />
              </svg>
            ) : (
              <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                <path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z" />
              </svg>
            )}
            <span>{theme === 'dark' ? 'Light' : 'Dark'}</span>
          </button>

          <button
            type="button"
            className={unreadCount > 0 ? 'notif-btn has-unread' : 'notif-btn'}
            onClick={openNewsDrawer}
            title="Live market news & impact alerts"
            aria-label="Market news notifications"
          >
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <path d="M18 8A6 6 0 0 0 6 8c0 7-3 9-3 9h18s-3-2-3-9" />
              <path d="M13.73 21a2 2 0 0 1-3.46 0" />
            </svg>
            <span className="notif-label">Alerts</span>
            {unreadCount > 0 && <span className="notif-badge">{unreadCount > 99 ? '99+' : unreadCount}</span>}
          </button>

          <div className="status">
            <i className={connected ? 'on' : 'off'} />
            {connected ? 'CONNECTED' : 'DISCONNECTED'}
            <small>Postgres (Holdings) + Yahoo Finance</small>
          </div>
        </div>
      </header>

      <nav className="tabs" role="tablist">
        <button
          type="button"
          role="tab"
          aria-selected={activeTab === 'holdings'}
          className={activeTab === 'holdings' ? 'tab active' : 'tab'}
          onClick={() => setActiveTab('holdings')}
        >
          My Holdings <span className="tab-count">{confirmedHoldings.length}</span>
        </button>
        <button
          type="button"
          role="tab"
          aria-selected={activeTab === 'all'}
          className={activeTab === 'all' ? 'tab active' : 'tab'}
          onClick={() => setActiveTab('all')}
        >
          All NSE Stocks{' '}
          <span className="tab-count">
            {loadedCount > 0 ? loadedCount.toLocaleString('en-IN') : totalUniverse || '…'}
          </span>
        </button>
      </nav>

      {status?.error && <section className="notice warn">{status.error}</section>}
      {holdingsError && <section className="notice warn">{holdingsError}</section>}

      {activeTab === 'holdings' ? (
        <>
          <section className="summary">
            <article>
              <label>TOTAL INVESTED</label>
              <strong>{formatPrice(portfolio.invested)}</strong>
              <small>{confirmedHoldings.length} DB holdings (live-priced)</small>
            </article>

            <article>
              <label>LIVE PORTFOLIO VALUE</label>
              <strong>{formatPrice(portfolio.currentValue)}</strong>
              <small>{status?.lastUpdated ? `Synced ${formatMarketTime(status.lastUpdated)} IST` : 'Waiting for live sync…'}</small>
            </article>

            <article>
              <label>OVERALL P&amp;L</label>
              <strong className={portfolio.pnl >= 0 ? 'up' : 'down'}>
                {formatSignedPrice(portfolio.pnl)}
              </strong>
              <small className={portfolio.pnl >= 0 ? 'up' : 'down'}>
                {portfolio.pnlPct >= 0 ? '+' : ''}
                {portfolio.pnlPct.toFixed(2)}% vs avg buy
              </small>
            </article>

            <article>
              <label>DAY P&amp;L &amp; SIGNALS</label>
              <strong className={portfolio.dayPnl >= 0 ? 'up' : 'down'}>
                {formatSignedPrice(portfolio.dayPnl)}
              </strong>
              <small>
                <span className="up">{portfolio.buy} BUY</span> ·{' '}
                <span className="amber">{portfolio.hold} HOLD</span> ·{' '}
                <span className="down">{portfolio.sell} SELL</span>
              </small>
            </article>
          </section>

          <section className="panel">
            <div className="panelhead">
              <div>
                <h2>My Holdings ({confirmedHoldings.length})</h2>
                <p>Loaded from PostgreSQL <code>holding</code> table · live LTP &amp; signals from Yahoo Finance. Click a row for full scorecard.</p>
              </div>
              <div className="controls">
                <button type="button" className="btn-primary" onClick={openAddForm}>
                  + Add Holding
                </button>
                <span className="live">● {status?.syncInProgress ? 'SYNCING' : 'LIVE'}</span>
              </div>
            </div>

            <div className="tablewrap">
              <table>
                <thead>
                  <tr>
                    <th className="sortable" onClick={() => handleHoldingSort('displayName')}>
                      Stock{hSortIndicator('displayName')}
                    </th>
                    <th>Qty</th>
                    <th>Avg buy</th>
                    <th>Live LTP</th>
                    <th className="sortable" onClick={() => handleHoldingSort('invested')}>
                      Invested{hSortIndicator('invested')}
                    </th>
                    <th className="sortable" onClick={() => handleHoldingSort('currentValue')}>
                      Current val{hSortIndicator('currentValue')}
                    </th>
                    <th className="sortable" onClick={() => handleHoldingSort('pnl')}>
                      P&amp;L{hSortIndicator('pnl')}
                    </th>
                    <th className="sortable" onClick={() => handleHoldingSort('allocation')}>
                      Alloc{hSortIndicator('allocation')}
                    </th>
                    <th className="sortable" onClick={() => handleHoldingSort('dayPct')}>
                      Day chg{hSortIndicator('dayPct')}
                    </th>
                    <th className="sortable" onClick={() => handleHoldingSort('pe')}>
                      P/E{hSortIndicator('pe')}
                    </th>
                    <th className="sortable" onClick={() => handleHoldingSort('score')}>
                      Score{hSortIndicator('score')}
                    </th>
                    <th>Signal</th>
                    <th>Actions</th>
                  </tr>
                </thead>
                <tbody>
                  {!holdingsLoaded ? (
                    <tr>
                      <td colSpan={13} className="empty">Loading holdings from PostgreSQL…</td>
                    </tr>
                  ) : sortedHoldings.length === 0 ? (
                    <tr>
                      <td colSpan={13} className="empty">No holdings in database yet. Click “+ Add Holding” to add one.</td>
                    </tr>
                  ) : (
                    sortedHoldings.map((r) => {
                      const t = r.tick;
                      const peVsSector =
                        t?.trailingPe != null && t.sectoralPe != null && t.trailingPe > 0 && t.sectoralPe > 0
                          ? t.trailingPe <= t.sectoralPe * 1.15
                            ? 'up'
                            : 'down'
                          : 'muted';
                      return (
                        <tr key={r.symbol} className="clickable" onClick={() => openDetail(r.symbol)}>
                          <td>
                            <div className="sym-row">
                              <b>{r.symbol}</b>
                              {t?.fundamentalsLoaded && <span className="f-dot" title="Full fundamentals loaded">F</span>}
                            </div>
                            <small className="company">
                              {r.displayName}
                              {(r.sector || t?.sector) ? ` · ${r.sector || t?.sector}` : ''}
                            </small>
                          </td>
                          <td>{r.qty}</td>
                          <td className="muted">{formatPrice(r.avgBuy)}</td>
                          <td className="price">{formatPrice(r.livePrice)}</td>
                          <td className="muted">{formatPrice(r.invested)}</td>
                          <td className="price">{formatPrice(r.currentValue)}</td>
                          <td className={r.pnl >= 0 ? 'up' : 'down'}>
                            {formatSignedPrice(r.pnl)}
                            <small className="sub">
                              {r.pnlPct >= 0 ? '+' : ''}
                              {r.pnlPct.toFixed(2)}%
                            </small>
                          </td>
                          <td className="muted">{r.allocation.toFixed(2)}%</td>
                          <td className={r.dayPct > 0 ? 'up' : r.dayPct < 0 ? 'down' : 'muted'}>
                            {r.isLive ? `${r.dayPct > 0 ? '+' : ''}${r.dayPct.toFixed(2)}%` : '—'}
                          </td>
                          <td className={peVsSector}>{formatMultiple(t?.trailingPe)}</td>
                          <td>
                            {t?.score != null && t.signal !== 'N/A' ? (
                              <span className="score-cell">{t.score}</span>
                            ) : (
                              <span className="muted">—</span>
                            )}
                          </td>
                          <td>
                            <span className={signalClass(t?.signal)}>{t?.signal ?? '…'}</span>
                          </td>
                          <td onClick={(e) => e.stopPropagation()}>
                            <div className="row-actions">
                              <button type="button" className="icon-btn" onClick={() => openEditForm(r)} title="Edit holding">
                                Edit
                              </button>
                              <button type="button" className="icon-btn danger" onClick={() => deleteHolding(r.symbol)} title="Remove holding">
                                Del
                              </button>
                            </div>
                          </td>
                        </tr>
                      );
                    })
                  )}
                </tbody>
              </table>
            </div>
          </section>

          {unconfirmedHoldings.length > 0 && (
            <section className="panel secondary-panel">
              <div className="panelhead">
                <div>
                  <h2>Watchlist / Unconfirmed holdings</h2>
                  <p>Stored in DB without quantity or avg buy price</p>
                </div>
              </div>
              <div className="chip-grid">
                {unconfirmedHoldings.map((u) => {
                  const t = ticks[u.symbol];
                  return (
                    <button key={u.symbol} type="button" className="stock-chip" onClick={() => openDetail(u.symbol)}>
                      <div className="chip-top">
                        <b>{u.symbol}</b>
                        <span className={signalClass(t?.signal)}>{t?.signal ?? '…'}</span>
                      </div>
                      <small>{u.displayName}</small>
                      <div className="chip-bottom">
                        <span className="price">{t ? formatPrice(t.price) : 'Loading…'}</span>
                        {t && (
                          <span className={t.changePercent >= 0 ? 'up' : 'down'}>
                            {t.changePercent >= 0 ? '+' : ''}
                            {t.changePercent.toFixed(2)}%
                          </span>
                        )}
                      </div>
                    </button>
                  );
                })}
              </div>
            </section>
          )}
        </>
      ) : (
        <>
          <section className="notice info">
            <strong>Scoring:</strong> Evaluates Financial Quality (ROE, ROCE est., Debt/Equity, Sales &amp; Profit Growth,
            FCF/OCF, Current Ratio) and Valuation (P/E vs Sectoral P/E, PEG, P/B, EV/EBITDA), adjusted for Banks/Financials.
            <strong> BUY</strong> ≥ 70 · <strong>HOLD</strong> 45–69 · <strong>SELL</strong> &lt; 45. Screening aid only — not investment advice.
          </section>

          <section className="summary">
            <article>
              <label>NSE STOCKS LOADED</label>
              <strong>
                {loadedCount.toLocaleString('en-IN')}
                {totalUniverse > 0 && <span className="denom"> / {totalUniverse.toLocaleString('en-IN')}</span>}
              </strong>
              <small>
                {status?.syncInProgress
                  ? `Syncing live quotes… (${syncPct}%)`
                  : `Auto-refresh every ${status?.updateIntervalSeconds ?? 90}s`}
              </small>
              {totalUniverse > 0 && syncPct < 100 && (
                <div className="progress">
                  <div className="progress-bar" style={{ width: `${syncPct}%` }} />
                </div>
              )}
            </article>

            <article>
              <label>SIGNAL BREAKDOWN</label>
              <strong className="sig-summary">
                <span className="up">{stats.buy}</span>
                <span className="sep"> / </span>
                <span className="amber">{stats.hold}</span>
                <span className="sep"> / </span>
                <span className="down">{stats.sell}</span>
              </strong>
              <small>
                BUY / HOLD / SELL · NSE Median P/E:{' '}
                {status?.marketMedianPe ? `${status.marketMedianPe.toFixed(1)}x` : '—'}
              </small>
            </article>

            <article>
              <label>MARKET BREADTH</label>
              <strong>
                <span className="up">{stats.gainers.toLocaleString('en-IN')}</span>
                <span className="sep"> / </span>
                <span className="down">{stats.losers.toLocaleString('en-IN')}</span>
              </strong>
              <small>
                Advancers / Decliners · {stats.unchanged.toLocaleString('en-IN')} unchanged
              </small>
            </article>

            <article>
              <label>DEEP FUNDAMENTALS</label>
              <strong>{stats.fundamentals.toLocaleString('en-IN')}</strong>
              <small>
                {status?.enrichInProgress ? 'Enriching holdings & large-caps…' : 'Full fundamentals loaded'}
              </small>
            </article>
          </section>

          <section className="panel">
            <div className="panelhead">
              <div>
                <h2>Indian stocks ({filteredAndSorted.length.toLocaleString('en-IN')})</h2>
                <p>Click any row for full ROE / ROCE / D/E / Cash Flow / Business Quality scorecard</p>
              </div>
              <div className="controls">
                <input
                  className="search"
                  type="text"
                  placeholder="Search symbol, company, sector, ISIN…"
                  value={search}
                  onChange={(e) => setSearch(e.target.value)}
                  aria-label="Search stocks"
                />
                <span className="live">● {status?.syncInProgress ? 'SYNCING' : 'LIVE'}</span>
              </div>
            </div>

            <div className="toolbar">
              <div className="filters">
                {([
                  ['all', `All (${allTicks.length.toLocaleString('en-IN')})`],
                  ['buy', `BUY (${stats.buy})`],
                  ['hold', `HOLD (${stats.hold})`],
                  ['sell', `SELL (${stats.sell})`],
                  ['fundamental', `Full Fundamentals (${stats.fundamentals})`],
                  ['gainers', 'Gainers'],
                  ['losers', 'Losers'],
                  ['eq', 'EQ Series'],
                ] as [FilterMode, string][]).map(([key, label]) => (
                  <button
                    key={key}
                    type="button"
                    className={filter === key ? `pill active pill-${key}` : 'pill'}
                    onClick={() => setFilter(key)}
                  >
                    {label}
                  </button>
                ))}
              </div>

              <div className="page-size">
                <label htmlFor="page-size-select">Rows:</label>
                <select
                  id="page-size-select"
                  value={pageSize}
                  onChange={(e) => setPageSize(Number(e.target.value))}
                >
                  <option value={50}>50</option>
                  <option value={100}>100</option>
                  <option value={250}>250</option>
                  <option value={0}>All ({filteredAndSorted.length})</option>
                </select>
              </div>
            </div>

            <div className="tablewrap">
              <table>
                <thead>
                  <tr>
                    <th className="sortable" onClick={() => handleSort('symbol')}>
                      Instrument{sortIndicator('symbol')}
                    </th>
                    <th className="sortable" onClick={() => handleSort('price')}>
                      LTP{sortIndicator('price')}
                    </th>
                    <th className="sortable" onClick={() => handleSort('changePercent')}>
                      Day chg{sortIndicator('changePercent')}
                    </th>
                    <th className="sortable" onClick={() => handleSort('trailingPe')}>
                      P/E{sortIndicator('trailingPe')}
                    </th>
                    <th className="sortable" onClick={() => handleSort('sectoralPe')}>
                      Sectoral P/E{sortIndicator('sectoralPe')}
                    </th>
                    <th className="sortable" onClick={() => handleSort('pegRatio')}>
                      PEG{sortIndicator('pegRatio')}
                    </th>
                    <th className="sortable" onClick={() => handleSort('priceToBook')}>
                      P/B{sortIndicator('priceToBook')}
                    </th>
                    <th className="sortable" onClick={() => handleSort('roe')}>
                      ROE{sortIndicator('roe')}
                    </th>
                    <th className="sortable" onClick={() => handleSort('marketCap')}>
                      Mkt Cap{sortIndicator('marketCap')}
                    </th>
                    <th className="sortable" onClick={() => handleSort('score')}>
                      Score{sortIndicator('score')}
                    </th>
                    <th>Signal</th>
                  </tr>
                </thead>
                <tbody>
                  {visibleRows.length === 0 ? (
                    <tr>
                      <td colSpan={11} className="empty">
                        {allTicks.length === 0
                          ? 'Loading all NSE quotes, P/E ratios, and fundamental signals from Yahoo Finance…'
                          : 'No stocks match your search/filter.'}
                      </td>
                    </tr>
                  ) : (
                    visibleRows.map((t) => {
                      const isUp = t.changePercent > 0;
                      const isDown = t.changePercent < 0;
                      const peVsSector =
                        t.trailingPe != null && t.sectoralPe != null && t.trailingPe > 0 && t.sectoralPe > 0
                          ? t.trailingPe <= t.sectoralPe * 1.15
                            ? 'up'
                            : 'down'
                          : '';
                      return (
                        <tr key={t.symbol} className="clickable" onClick={() => openDetail(t.symbol)}>
                          <td>
                            <div className="sym-row">
                              <b>{t.symbol}</b>
                              {t.fundamentalsLoaded && <span className="f-dot" title="Full fundamentals loaded">F</span>}
                            </div>
                            <small className="company">
                              {t.sector ? `${t.sector} · ` : ''}
                              {t.name}
                            </small>
                          </td>
                          <td className="price">{formatPrice(t.price, t.currency)}</td>
                          <td className={isUp ? 'up' : isDown ? 'down' : 'muted'}>
                            {isUp ? '+' : ''}
                            {t.changePercent.toFixed(2)}%
                          </td>
                          <td className={peVsSector || 'muted'}>{formatMultiple(t.trailingPe)}</td>
                          <td className="muted">
                            <span>{formatMultiple(t.sectoralPe)}</span>
                            {t.sectoralPeSource && <small className="sub">{t.sectoralPeSource}</small>}
                          </td>
                          <td className={t.pegRatio != null ? (t.pegRatio <= 1.5 ? 'up' : t.pegRatio <= 2.2 ? 'amber' : 'down') : 'muted'}>
                            {t.pegRatio != null ? t.pegRatio.toFixed(2) : '—'}
                          </td>
                          <td className="muted">{formatMultiple(t.priceToBook)}</td>
                          <td className={t.roe != null ? (t.roe >= 0.15 ? 'up' : t.roe >= 0.1 ? 'amber' : 'down') : 'muted'}>
                            {formatPctRatio(t.roe)}
                          </td>
                          <td className="muted">{formatMarketCap(t.marketCap)}</td>
                          <td>
                            {t.score != null && t.signal !== 'N/A' ? (
                              <span className="score-cell">{t.score}</span>
                            ) : (
                              <span className="muted">—</span>
                            )}
                          </td>
                          <td>
                            <span className={signalClass(t.signal)}>{t.signal ?? 'N/A'}</span>
                          </td>
                        </tr>
                      );
                    })
                  )}
                </tbody>
              </table>
            </div>

            {pageSize !== 0 && totalPages > 1 && (
              <div className="pagination">
                <button type="button" disabled={safePage <= 1} onClick={() => setPage((p) => Math.max(1, p - 1))}>
                  ← Previous
                </button>
                <span>
                  Page {safePage} of {totalPages} · showing {visibleRows.length} of{' '}
                  {filteredAndSorted.length.toLocaleString('en-IN')}
                </span>
                <button
                  type="button"
                  disabled={safePage >= totalPages}
                  onClick={() => setPage((p) => Math.min(totalPages, p + 1))}
                >
                  Next →
                </button>
              </div>
            )}
          </section>
        </>
      )}

      {formOpen && (
        <div className="modal-backdrop" onClick={() => setFormOpen(false)}>
          <div className="modal modal-sm" onClick={(e) => e.stopPropagation()}>
            <div className="modal-head">
              <div>
                <div className="eyebrow">POSTGRESQL HOLDING</div>
                <h3>{form.editingSymbol ? `Edit ${form.editingSymbol}` : 'Add Holding'}</h3>
              </div>
              <button type="button" className="close-btn" onClick={() => setFormOpen(false)}>×</button>
            </div>
            <form className="holding-form" onSubmit={saveHolding}>
              <label>
                NSE Symbol
                <input
                  value={form.symbol}
                  disabled={!!form.editingSymbol}
                  onChange={(e) => setForm((f) => ({ ...f, symbol: e.target.value.toUpperCase() }))}
                  placeholder="e.g. RELIANCE"
                  required
                />
              </label>
              <label>
                Display Name
                <input
                  value={form.displayName}
                  onChange={(e) => setForm((f) => ({ ...f, displayName: e.target.value }))}
                  placeholder="e.g. Reliance Industries"
                  required
                />
              </label>
              <label>
                Sector (optional)
                <input
                  value={form.sector}
                  onChange={(e) => setForm((f) => ({ ...f, sector: e.target.value }))}
                  placeholder="e.g. Energy"
                />
              </label>
              <div className="form-row">
                <label>
                  Quantity
                  <input
                    type="number"
                    min="1"
                    step="1"
                    value={form.qty}
                    onChange={(e) => setForm((f) => ({ ...f, qty: e.target.value }))}
                    placeholder="10"
                  />
                </label>
                <label>
                  Avg Buy Price (₹)
                  <input
                    type="number"
                    min="0.01"
                    step="0.01"
                    value={form.avgBuyPrice}
                    onChange={(e) => setForm((f) => ({ ...f, avgBuyPrice: e.target.value }))}
                    placeholder="1250.50"
                  />
                </label>
              </div>
              {formError && <div className="lookup-error">{formError}</div>}
              <div className="form-actions">
                <button type="button" className="btn-secondary" onClick={() => setFormOpen(false)}>Cancel</button>
                <button type="submit" className="btn-primary" disabled={formSaving}>
                  {formSaving ? 'Saving…' : 'Save to DB'}
                </button>
              </div>
            </form>
          </div>
        </div>
      )}

      {selectedSymbol && (
        <div className="modal-backdrop" onClick={() => setSelectedSymbol(null)}>
          <div className="modal modal-wide" onClick={(e) => e.stopPropagation()}>
            <div className="modal-head">
              <div>
                <div className="eyebrow">
                  {selectedQuote?.exchange ?? 'NSE'} · {selectedQuote?.series || 'EQ'}
                  {selectedQuote?.sector ? ` · ${selectedQuote.sector}` : ''}
                  {selectedQuote?.industry ? ` / ${selectedQuote.industry}` : ''}
                  {selectedQuote?.isin ? ` · ${selectedQuote.isin}` : ''}
                </div>
                <h3>
                  {selectedSymbol}{' '}
                  <span className={signalClass(signalDetail?.signal ?? selectedQuote?.signal)}>
                    {signalDetail?.signal ?? selectedQuote?.signal ?? '…'}
                  </span>
                  {(signalDetail?.signal ?? selectedQuote?.signal) !== 'N/A' &&
                    (signalDetail?.score ?? selectedQuote?.score) != null && (
                      <span className="score-pill">{signalDetail?.score ?? selectedQuote?.score}/100</span>
                    )}
                </h3>
                <p>{selectedQuote?.name ?? 'Loading…'}</p>
              </div>
              <button type="button" className="close-btn" onClick={() => setSelectedSymbol(null)}>×</button>
            </div>

            {selectedQuote && (
              <>
                <div className="modal-price">
                  <strong>{formatPrice(selectedQuote.price, selectedQuote.currency)}</strong>
                  <span
                    className={
                      selectedQuote.changePercent > 0
                        ? 'up'
                        : selectedQuote.changePercent < 0
                        ? 'down'
                        : 'muted'
                    }
                  >
                    {selectedQuote.changePercent > 0 ? '+' : ''}
                    {selectedQuote.change.toFixed(2)} ({selectedQuote.changePercent > 0 ? '+' : ''}
                    {selectedQuote.changePercent.toFixed(2)}%)
                  </span>
                  <span className="muted modal-time">
                    Market time: {formatMarketTime(selectedQuote.marketTime)} IST
                  </span>
                </div>

                {detailLoading && <div className="loading-note">Fetching live Yahoo Finance fundamentals &amp; signal breakdown…</div>}
                {detailError && <div className="lookup-error">{detailError}</div>}

                <div className="detail-grid">
                  <div>
                    <label>P/E Ratio</label>
                    <span>{formatMultiple(selectedQuote.trailingPe)}</span>
                  </div>
                  <div>
                    <label>Sectoral P/E</label>
                    <span>
                      {formatMultiple(signalDetail?.sectoralPe ?? selectedQuote.sectoralPe)}
                      {(signalDetail?.sectoralPeSource ?? selectedQuote.sectoralPeSource) && (
                        <small className="sub">{signalDetail?.sectoralPeSource ?? selectedQuote.sectoralPeSource}</small>
                      )}
                    </span>
                  </div>
                  <div>
                    <label>PEG Ratio</label>
                    <span>{selectedQuote.pegRatio != null ? selectedQuote.pegRatio.toFixed(2) : '—'}</span>
                  </div>
                  <div>
                    <label>Price / Book</label>
                    <span>{formatMultiple(selectedQuote.priceToBook)}</span>
                  </div>
                  <div>
                    <label>EV / EBITDA</label>
                    <span>{formatMultiple(selectedQuote.evToEbitda)}</span>
                  </div>
                  <div>
                    <label>ROE</label>
                    <span>{formatPctRatio(selectedQuote.roe)}</span>
                  </div>
                  <div>
                    <label>{signalDetail?.bankOrFinancial ? 'ROA (Bank)' : 'ROCE (est.)'}</label>
                    <span>
                      {signalDetail?.bankOrFinancial
                        ? formatPctRatio(selectedQuote.roa)
                        : formatPctRatio(selectedQuote.roce)}
                    </span>
                  </div>
                  <div>
                    <label>Debt / Equity</label>
                    <span>{selectedQuote.debtToEquity != null ? selectedQuote.debtToEquity.toFixed(2) : '—'}</span>
                  </div>
                  <div>
                    <label>Sales Growth (YoY)</label>
                    <span>{formatPctRatio(selectedQuote.revenueGrowth)}</span>
                  </div>
                  <div>
                    <label>Profit Growth (YoY)</label>
                    <span>{formatPctRatio(selectedQuote.earningsGrowth)}</span>
                  </div>
                  <div>
                    <label>Day Range</label>
                    <span>{formatRange(selectedQuote.dayLow, selectedQuote.dayHigh)}</span>
                  </div>
                  <div>
                    <label>52-Week Range</label>
                    <span>{formatRange(selectedQuote.fiftyTwoWeekLow, selectedQuote.fiftyTwoWeekHigh)}</span>
                  </div>
                  <div>
                    <label>Volume</label>
                    <span>{selectedQuote.volume != null ? selectedQuote.volume.toLocaleString('en-IN') : '—'}</span>
                  </div>
                  <div>
                    <label>Market Cap</label>
                    <span>{formatMarketCap(selectedQuote.marketCap)}</span>
                  </div>
                  <div>
                    <label>Promoter / Insider %</label>
                    <span>{formatPctRatio(selectedQuote.heldByInsiders)}</span>
                  </div>
                  <div>
                    <label>Dividend Yield</label>
                    <span>{formatPctRatio(selectedQuote.dividendYield)}</span>
                  </div>
                </div>

                {signalDetail && signalDetail.checks.length > 0 && (
                  <div className="checks-section">
                    <h4>
                      Automated Fundamental Scorecard ({signalDetail.checksPassed}/{signalDetail.checksTotal} passed ·{' '}
                      {signalDetail.mode === 'FUNDAMENTAL'
                        ? 'Full Fundamental'
                        : signalDetail.mode === 'VALUATION_ONLY'
                        ? 'Valuation Mode'
                        : 'Insufficient Data'}
                      )
                    </h4>
                    <div className="checks-list">
                      {signalDetail.checks.map((c) => (
                        <div key={c.label} className={`check-row check-${c.status.toLowerCase()}`}>
                          <span className="check-glyph">{statusGlyph(c.status)}</span>
                          <div className="check-info">
                            <b>{c.label}</b>
                            <small>
                              {c.category} · Target: {c.target}
                            </small>
                          </div>
                          <span className="check-val">{c.value}</span>
                        </div>
                      ))}
                    </div>
                  </div>
                )}

                <div className="checks-section">
                  <h4>Stock Analysis &amp; Key Answers (Live Fundamentals)</h4>
                  <div className="insight-grid">
                    {buildStockInsights(selectedQuote, signalDetail).map((card) => (
                      <div key={card.title} className={`insight-card insight-${card.tone}`}>
                        <div className="insight-head">
                          <b>{card.title}</b>
                          <span className={`insight-badge badge-${card.tone}`}>{card.verdict}</span>
                        </div>
                        <p className="insight-answer">{card.answer}</p>
                        {card.highlights.length > 0 && (
                          <div className="insight-tags">
                            {card.highlights.map((h) => (
                              <span key={h} className="insight-tag">{h}</span>
                            ))}
                          </div>
                        )}
                      </div>
                    ))}
                  </div>
                </div>

                {selectedQuote.businessSummary && (
                  <div className="checks-section">
                    <h4>Business Overview</h4>
                    <p className="biz-summary">{selectedQuote.businessSummary}</p>
                  </div>
                )}
              </>
            )}
          </div>
        </div>
      )}

      {toastAlert && (
        <div className={`news-toast toast-${toastAlert.impactSignal.toLowerCase()}`}>
          <div className="toast-head">
            <span className={`news-sig sig-${toastAlert.impactSignal.toLowerCase()}`}>
              {toastAlert.impactSignal}
            </span>
            <span className="toast-cat">{toastAlert.category}</span>
            <button type="button" className="toast-close" onClick={() => setToastAlert(null)}>×</button>
          </div>
          <b>{toastAlert.title}</b>
          <p>{toastAlert.impactReason}</p>
          <div className="toast-foot">
            <span>{toastAlert.source}</span>
            <button type="button" className="link-btn" onClick={openNewsDrawer}>
              View all alerts →
            </button>
          </div>
        </div>
      )}

      {newsOpen && (
        <div className="drawer-backdrop" onClick={() => setNewsOpen(false)}>
          <aside className="news-drawer" onClick={(e) => e.stopPropagation()}>
            <div className="drawer-head">
              <div>
                <div className="eyebrow">LIVE RSS · REAL-TIME MARKET ALERTS</div>
                <h3>News &amp; Impact Signals</h3>
                <p>
                  Monitors Economic Times, Livemint &amp; Google News India every 60s for war, oil, RBI &amp; holding impacts
                </p>
              </div>
              <button type="button" className="close-btn" onClick={() => setNewsOpen(false)}>×</button>
            </div>

            <div className="drawer-toolbar">
              <div className="filters">
                {([
                  ['all', `All (${newsItems.length})`],
                  ['holdings', `My Holdings (${holdingsNewsCount})`],
                  ['bearish', 'Caution / Sell Risk'],
                  ['bullish', 'Upside / Bullish'],
                  ['macro', 'War / Oil / RBI'],
                ] as [NewsFilter, string][]).map(([key, label]) => (
                  <button
                    key={key}
                    type="button"
                    className={newsFilter === key ? 'pill active' : 'pill'}
                    onClick={() => setNewsFilter(key)}
                  >
                    {label}
                  </button>
                ))}
              </div>
              <button
                type="button"
                className="btn-secondary"
                disabled={newsLoading}
                onClick={refreshNewsNow}
              >
                {newsLoading ? 'Refreshing…' : '↻ Refresh News'}
              </button>
            </div>

            <div className="drawer-meta">
              <span>
                {newsLastChecked ? `Last checked ${formatMarketTime(newsLastChecked)} IST` : 'Loading live feeds…'}
              </span>
              <span>Keyword/sector heuristic — verify before trading</span>
            </div>

            {newsError && <div className="lookup-error">{newsError}</div>}

            <div className="news-list">
              {filteredNews.length === 0 ? (
                <div className="empty">No news items match this filter right now.</div>
              ) : (
                filteredNews.map((n) => (
                  <article key={n.id} className={`news-card news-${n.impactSignal.toLowerCase()}`}>
                    <div className="news-top">
                      <span className={`news-sig sig-${n.impactSignal.toLowerCase()}`}>{n.impactSignal}</span>
                      <span className="news-hint">{n.actionHint}</span>
                      <span className="news-cat">{n.category}</span>
                    </div>
                    <h4>{n.title}</h4>
                    {n.summary && <p className="news-summary">{n.summary}</p>}
                    <div className="news-impact">{n.impactReason}</div>
                    {n.affectedHoldings.length > 0 && (
                      <div className="news-holdings">
                        <span>Affects your holding:</span>
                        {n.affectedHoldings.map((sym) => (
                          <button
                            key={sym}
                            type="button"
                            className="holding-tag"
                            onClick={() => {
                              setNewsOpen(false);
                              openDetail(sym);
                            }}
                          >
                            {sym}
                          </button>
                        ))}
                      </div>
                    )}
                    <div className="news-foot">
                      <span>
                        {n.source} · {formatMarketTime(n.publishedAt)} IST
                      </span>
                      {n.link && (
                        <a href={n.link} target="_blank" rel="noreferrer">
                          Read article ↗
                        </a>
                      )}
                    </div>
                  </article>
                ))
              )}
            </div>
          </aside>
        </div>
      )}

      <footer>
        <span>
          Holdings: PostgreSQL · Universe: {status?.universeSource ?? 'NSE EQUITY_L.csv'} · Live Quotes &amp; Fundamentals:
          Yahoo Finance
        </span>
        <span>Automated screening only — not investment advice.</span>
      </footer>
    </main>
  );
}
