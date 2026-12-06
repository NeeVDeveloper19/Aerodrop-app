#!/usr/bin/env bash
set -euo pipefail

# One-command AeroDrop Free Indian Relay setup for Ubuntu 22.04/24.04 on Oracle Cloud (Mumbai / Hyderabad)
# Includes: Node.js 22 LTS + PM2 (24/7 auto-restart) + Caddy automatic HTTPS/WSS via sslip.io (no domain purchase required)

echo "=== [1/5] Opening firewall ports 80 & 443 (iptables) ==="
sudo iptables -I INPUT 6 -m state --state NEW -p tcp --dport 80 -j ACCEPT || true
sudo iptables -I INPUT 6 -m state --state NEW -p tcp --dport 443 -j ACCEPT || true
sudo netfilter-persistent save || true

echo "=== [2/5] Installing Node.js 22 LTS & PM2 ==="
curl -fsSL https://deb.nodesource.com/setup_22.x | sudo -E bash -
sudo apt-get update -y
sudo apt-get install -y nodejs debian-keyring debian-archive-keyring apt-transport-https curl
sudo npm install -g pm2

echo "=== [3/5] Installing AeroDrop Relay dependencies ==="
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"
npm install --omit=dev
pm2 delete aerodrop-relay || true
PORT=8080 pm2 start server.js --name aerodrop-relay
pm2 save
sudo env PATH=$PATH:/usr/bin pm2 startup systemd -u "$USER" --hp "$HOME" || true

echo "=== [4/5] Installing Caddy for Free Automatic HTTPS/WSS ==="
curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | sudo gpg --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' | sudo tee /etc/apt/sources.list.d/caddy-stable.list
sudo apt-get update -y
sudo apt-get install -y caddy

PUBLIC_IP="$(curl -s https://api.ipify.org)"
DOMAIN="${PUBLIC_IP}.sslip.io"

sudo tee /etc/caddy/Caddyfile > /dev/null <<EOF
${DOMAIN} {
    reverse_proxy 127.0.0.1:8080 {
        flush_interval -1
    }
}
EOF

sudo systemctl enable caddy
sudo systemctl restart caddy

echo "=== [5/5] Done! ==="
echo "Your Free Indian HTTPS/WSS Relay URL is:"
echo "  wss://${DOMAIN}"
echo "Test health at:"
echo "  https://${DOMAIN}/health"
