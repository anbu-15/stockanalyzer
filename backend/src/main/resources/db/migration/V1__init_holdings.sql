CREATE TABLE holding (
  id BIGSERIAL PRIMARY KEY,
  symbol VARCHAR(32) NOT NULL UNIQUE,
  display_name VARCHAR(120) NOT NULL,
  sector VARCHAR(80),
  qty INTEGER,
  avg_buy_price NUMERIC(14, 2),
  recorded_price NUMERIC(14, 2),
  recorded_date DATE,
  confirmed BOOLEAN NOT NULL DEFAULT TRUE,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Confirmed NSE holdings stored in PostgreSQL (21 positions, total invested: 31,154.13)
INSERT INTO holding (symbol, display_name, sector, qty, avg_buy_price, recorded_price, recorded_date, confirmed) VALUES
  ('TMPV', 'Tata Motors', 'Automobile', 16, 317.23, 250.65, '2026-12-22', TRUE),
  ('ITC', 'ITC', 'FMCG', 15, 292.64, 301.90, '2026-12-22', TRUE),
  ('ICICIBANK', 'ICICI Bank', 'Banking (Private)', 3, 1308.20, 1620.00, '2026-12-22', TRUE),
  ('INFY', 'Infosys', 'IT', 3, 1187.33, 1118.10, '2026-12-22', TRUE),
  ('TATASTEEL', 'Tata Steel', 'Metals', 12, 168.87, 159.60, '2026-12-22', TRUE),
  ('BEL', 'Bharat Electronics', 'Defence', 4, 423.30, 426.00, '2026-12-22', TRUE),
  ('ASHOKLEY', 'Ashok Leyland', 'Automobile', 8, 156.43, 142.00, '2026-12-22', TRUE),
  ('NMDC', 'NMDC', 'Metals / Mining', 15, 77.63, 65.00, '2026-12-22', TRUE),
  ('UNIONBANK', 'Union Bank', 'Banking (PSU)', 5, 187.70, 193.70, '2026-12-22', TRUE),
  ('WIPRO', 'Wipro', 'IT', 3, 187.59, 189.35, '2026-12-22', TRUE),
  ('IRFC', 'IRFC', 'Railways / PSU Finance', 5, 92.44, 76.37, '2026-12-22', TRUE),
  ('ITCHOTELS', 'ITC Hotels Ltd', 'Hotels & Resorts', 3, 152.07, 196.05, '2026-12-22', TRUE),
  ('ANGELONE', 'Angel One Ltd', 'Financial Services', 1, 301.00, 378.30, '2026-12-22', TRUE),
  ('RECLTD', 'REC', 'Financial Services', 1, 300.00, 278.35, '2026-12-22', TRUE),
  ('NCC', 'NCC Ltd', 'Construction', 2, 134.17, 111.30, '2026-12-22', TRUE),
  ('TRIDENT', 'Trident', 'Textiles / Home Furnishings', 8, 21.86, 24.47, '2026-12-22', TRUE),
  ('SOUTHBANK', 'South Indian Bank', 'Banking', 2, 45.89, 47.80, '2026-12-22', TRUE),
  ('IDEA', 'Vodafone Idea', 'Telecom', 8, 11.30, 10.83, '2026-12-22', TRUE),
  ('NTPC', 'NTPC', 'Thermal Power Corporation', 1, 324.35, 317.90, '2026-12-22', TRUE),
  ('NHPC', 'NHPC', 'Hydroelectric Power Corporation', 5, 82.37, 77.10, '2026-12-22', TRUE),
  ('GOLDBEES', 'Nippon Gold ETF', 'Commodity / ETF', 33, 111.65, 101.20, '2026-12-22', TRUE);
