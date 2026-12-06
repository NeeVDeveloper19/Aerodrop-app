# AeroDrop Zero-Wait Global Relay

A lightweight, **zero-storage** RAM-to-RAM WebSocket + Apple/Web Bridge relay so **AeroDrop** streams files live across 4G/5G/different Wi-Fi networks worldwide (24/7 with your laptop off) without storing files on any server disk.

## Deploy 24/7 for Free (Recommended: Render.com)
1. Push this repository to GitHub (the root `render.yaml` configures everything automatically).
2. On [render.com](https://render.com), click **New → Web Service** (or **New → Blueprint**), select your repo:
   - **Root Directory:** `relay-server`
   - **Build Command:** `npm install`
   - **Start Command:** `npm start`
   - **Health Check Path:** `/health`
3. Copy your deployed URL (`https://aerodrop-relay.onrender.com`) and replace `https://` with `wss://`:
   `wss://aerodrop-relay.onrender.com`
4. Paste it into `DEFAULT_PUBLIC_RELAY_URL` in `app/src/main/java/com/example/sendanywhere/network/NetworkUtils.kt` and build `app:assembleRelease`.

## Keep It Awake 24/7 (Optional Free Ping)
On Render Free Tier, idle services sleep after 15 minutes. Add a free monitor on **UptimeRobot.com** (HTTP(S), every 5 minutes) pointing to:
`https://your-service-name.onrender.com/health`
Then the relay responds in `<200ms` all day and night without any cold-start delay.
