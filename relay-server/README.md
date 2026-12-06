# AeroDrop Zero-Wait Global Relay

A lightweight, **zero-storage** RAM-to-RAM multi-stream HTTP `/pipe` + WebSocket relay so **AeroDrop** streams files live across 4G/5G/different Wi-Fi networks worldwide without storing files on any server disk.

---

## Option A — Fastest Free Indian Server (Oracle Cloud Mumbai / Hyderabad, Always Free, 10 TB/mo)
If you want a **true Indian server** with zero sleep and gigabit NIC bandwidth:
1. Create an **Oracle Cloud Free Tier** account (`ap-mumbai-1` or `ap-hyd-1`) and launch an **Always Free Ubuntu** VM.
2. In your Oracle VCN **Security List**, allow **Ingress TCP ports `80` and `443`** (`0.0.0.0/0`).
3. SSH into the VM and run:
   ```bash
   git clone https://github.com/NeeVDeveloper19/Aerodrop-app.git
   cd Aerodrop-app/relay-server
   chmod +x oracle-india-setup.sh
   ./oracle-india-setup.sh
   ```
4. The script installs **Node.js 22 + PM2 + Caddy** and automatically gives you a free HTTPS/WSS domain like `wss://<your-ip>.sslip.io`!

---

## Option B — Card-Free PaaS (Render.com — Singapore Region)
1. Push this repository to GitHub (`render.yaml` sets **Singapore** for Blueprint deploys).
2. On [render.com](https://render.com), click **New → Web Service** (or **New → Blueprint**), select `NeeVDeveloper19/Aerodrop-app`:
   - **Region:** **Singapore** *(closest to India, ~50 ms)*
   - **Root Directory:** `relay-server`
   - **Build Command:** `npm install`
   - **Start Command:** `npm start`
   - **Health Check Path:** `/health`
3. Verify `https://<your-service>.onrender.com/health` returns `{"status":"ok","activeSessions":0,"pipe":true}`.

---

## Multi-Region Auto-Selection (Zero Config Routing)
AeroDrop automatically picks the **closest lowest-latency relay** based on where the devices are located:
- **In-App Settings:** Paste comma-separated URLs in **Settings → Custom / Multi-Region Relays** (e.g. `wss://<india-vm>.sslip.io, wss://<sg>.onrender.com, wss://aerodrop-relay.onrender.com`).
- **Built-In APK Default:** Update `DEFAULT_PUBLIC_RELAY_URL` in `app/src/main/java/com/example/sendanywhere/network/NetworkUtils.kt` with comma-separated regional URLs and rebuild `app:assembleRelease`.
- When creating a key, the **Sender** benchmarks all regions and picks the fastest one; when entering a 6-digit key, the **Receiver** races all regions in parallel and connects automatically.
