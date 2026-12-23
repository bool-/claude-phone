#!/usr/bin/env bash
# Puts the Claude Phone bridge behind HTTPS at your own hostname. Run once on your server as root:
#   sudo bash ~/bridge/setup-nginx.sh bridge.example.com [certificate name]
# The certificate name is its folder in /etc/letsencrypt/live (default: the hostname). Pass it when
# a certificate for the parent domain covers the bridge. BRIDGE_HOST and BRIDGE_CERT work too.
# Safe to run again: it rewrites the same site file and reloads nginx.
set -euo pipefail

HOST="${1:-${BRIDGE_HOST:-}}"
if [[ -z "${HOST}" ]]; then
    echo "Usage: setup-nginx.sh <hostname> [certificate name]. Nothing changed." >&2
    exit 1
fi
CERT_DIR="/etc/letsencrypt/live/${2:-${BRIDGE_CERT:-${HOST}}}"
SITE="/etc/nginx/sites-available/${HOST}"
ENABLED="/etc/nginx/sites-enabled/${HOST}"

if [[ ! -f "${CERT_DIR}/fullchain.pem" ]]; then
    echo "No certificate at ${CERT_DIR}. Nothing changed." >&2
    exit 1
fi

cat > "${SITE}" <<EOF
server {
    listen 443 ssl;
    listen [::]:443 ssl;
    server_name ${HOST};

    ssl_certificate     ${CERT_DIR}/fullchain.pem;
    ssl_certificate_key ${CERT_DIR}/privkey.pem;

    client_max_body_size 10m;

    location / {
        proxy_pass http://127.0.0.1:8088;
        proxy_set_header Host \$host;
        proxy_read_timeout 90s;
    }
}
EOF

ln -sfn "${SITE}" "${ENABLED}"
nginx -t
systemctl reload nginx
echo "nginx reloaded. Checking the bridge answers over HTTPS:"
curl -s --max-time 10 "https://${HOST}/health" || echo "(no answer yet: check DNS and the bridge container)"
echo
