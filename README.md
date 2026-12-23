# LiveTrade Monitor
Indian equity portfolio tracker, fundamental screener, and live market news alert dashboard built with Java 21, Spring Boot, PostgreSQL, React + TypeScript (PWA), WebSocket, and Docker Compose.

- **Holdings in PostgreSQL**: Direct equity/ETF holdings (`holding` table via Flyway) with add/edit/delete from the UI.
- **Live Market Data (No DB/Mock)**: All NSE-listed symbols loaded from NSE `EQUITY_L.csv`; live quotes, P/E, Sectoral P/E, and fundamentals fetched directly from Yahoo Finance.
- **Live News & Impact Alerts**: Polls Economic Times, Livemint, and Google News India RSS every 60s for geopolitical/war, crude oil, RBI, gold, and holding alerts.
- **PWA + Dark/Light Mode + Passcode Lock**: Installable on Android/iOS as a standalone mobile app with optional `APP_PASSCODE` protection.

## Local Run
```bash
docker compose up --build -d
```
Open http://localhost (Frontend) and http://localhost:8080/actuator/health (Backend).
To enable the passcode lock locally, copy `.env.example` to `.env` and set `APP_PASSCODE=your_secret_passcode`.

## Install as Mobile App (PWA)
Once deployed over HTTPS:
- **Android (Chrome)**: Open your app URL → tap **+ Install App** (or Chrome menu → *Install app*).
- **iPhone / iPad (Safari)**: Open your app URL → Share icon → *Add to Home Screen*.

## Cloud Deploy Options

### 1. Render (Blueprint)
1. Push this folder to a GitHub repository.
2. In Render Dashboard, choose **New → Blueprint** and select the repo (`render.yaml` creates `livetrade-db`, `livetrade-backend`, and `livetrade-frontend`).
3. Set `APP_PASSCODE` on `livetrade-backend` and set `BACKEND_URL` on `livetrade-frontend` to your `livetrade-backend` `https://...onrender.com` URL.

### 2. Fly.io (`sin` / Singapore region)
```bash
fly launch --config fly.backend.toml --no-deploy
fly postgres create --name livetrade-db --region sin
fly postgres attach livetrade-db --app livetrade-backend
fly secrets set APP_PASSCODE=your_passcode --app livetrade-backend
fly deploy --config fly.backend.toml

fly launch --config fly.frontend.toml --no-deploy
fly deploy --config fly.frontend.toml
```

### 3. Railway
1. Create a Railway project with a PostgreSQL database, `backend/Dockerfile` service (`DATABASE_URL` + `APP_PASSCODE`), and `frontend/Dockerfile` service (`BACKEND_URL=https://<backend-domain>`).
