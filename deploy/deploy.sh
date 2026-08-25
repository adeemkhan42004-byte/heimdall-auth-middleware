#!/usr/bin/env bash
# =============================================================================
#  Heimdall - one-shot deployment onto a fresh Ubuntu VM.
#
#  Written for Oracle Cloud "Always Free" (Ampere A1, arm64), and works on any
#  Ubuntu 22.04+ host with a public address and a hostname pointing at it.
#
#  Run from the repository root ON THE SERVER:
#      chmod +x deploy/deploy.sh
#      sudo ./deploy/deploy.sh your-name.duckdns.org you@example.com
#
#  Idempotent: safe to run again after fixing something.
# =============================================================================
set -euo pipefail

DOMAIN="${1:-}"
EMAIL="${2:-}"

if [[ -z "$DOMAIN" || -z "$EMAIL" ]]; then
    echo "usage: sudo ./deploy/deploy.sh <domain> <email-for-letsencrypt>"
    exit 1
fi

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

say() { printf '\n\033[1;33m==> %s\033[0m\n' "$*"; }

# ---------------------------------------------------------------- 1. docker --
if ! command -v docker >/dev/null 2>&1; then
    say "Installing Docker"
    apt-get update -qq
    apt-get install -y -qq ca-certificates curl gnupg
    install -m 0755 -d /etc/apt/keyrings
    curl -fsSL https://download.docker.com/linux/ubuntu/gpg \
        | gpg --dearmor -o /etc/apt/keyrings/docker.gpg
    chmod a+r /etc/apt/keyrings/docker.gpg
    echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.gpg] \
https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
        > /etc/apt/sources.list.d/docker.list
    apt-get update -qq
    apt-get install -y -qq docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
    systemctl enable --now docker
else
    say "Docker already installed"
fi

# ---------------------------------------------------------------- 2. ports --
# THE most common reason an Oracle deployment appears dead. There are TWO
# firewalls and both must allow 80/443:
#
#   - the OCI Security List / NSG, in the web console (this script cannot
#     touch it - see docs/DEPLOYMENT.md)
#   - iptables ON the instance. Oracle's Ubuntu images ship with a REJECT rule
#     near the end of the INPUT chain, so opening the console side alone
#     changes nothing and the symptom is a connection that simply times out.
say "Opening ports 80 and 443 on the instance firewall"
iptables -C INPUT -p tcp --dport 80  -j ACCEPT 2>/dev/null || \
    iptables -I INPUT 1 -p tcp --dport 80  -j ACCEPT
iptables -C INPUT -p tcp --dport 443 -j ACCEPT 2>/dev/null || \
    iptables -I INPUT 1 -p tcp --dport 443 -j ACCEPT

# Persist, or the rules vanish at the next reboot and the site dies overnight.
if ! command -v netfilter-persistent >/dev/null 2>&1; then
    DEBIAN_FRONTEND=noninteractive apt-get install -y -qq iptables-persistent
fi
netfilter-persistent save >/dev/null

# ------------------------------------------------------------------ 3. env --
if [[ ! -f .env ]]; then
    say "No .env found - creating one from the example"
    cp .env.example .env
    sed -i "s|^FAM_STATIC_DOMAIN=.*|FAM_STATIC_DOMAIN=${DOMAIN}|" .env
    echo
    echo "  .env created. Fill in these before the application will work:"
    echo "    FAM_ADMIN_API_KEY        (generate: openssl rand -hex 24)"
    echo "    SPRING_MAIL_USERNAME / SPRING_MAIL_PASSWORD"
    echo "    FAM_PROCESSOR_KEY_ID / FAM_PROCESSOR_SECRET_KEY"
    echo
    read -rp "  Press Enter once .env is filled in, or Ctrl-C to stop. "
fi

# The domain is load-bearing: it is the WebAuthn RP ID and the origin-bound
# suffix. A mismatch between .env and the certificate breaks both silently.
sed -i "s|^FAM_STATIC_DOMAIN=.*|FAM_STATIC_DOMAIN=${DOMAIN}|" .env

# ---------------------------------------------------------- 4. nginx config --
say "Rendering nginx config for ${DOMAIN}"
sed "s|\${DOMAIN}|${DOMAIN}|g" deploy/nginx/heimdall.conf > deploy/nginx/heimdall.active.conf

# ----------------------------------------------------------- 5. certificate --
COMPOSE="docker compose -f deploy/docker-compose.prod.yml"

if [[ ! -d "/var/lib/docker/volumes/deploy_certbot-conf/_data/live/${DOMAIN}" ]]; then
    say "Requesting a certificate for ${DOMAIN}"

    # nginx must be answering on port 80 for the HTTP-01 challenge, but it will
    # not start without a certificate it does not have yet. Break the cycle with
    # a throwaway HTTP-only server that serves the challenge and nothing else.
    mkdir -p deploy/nginx
    cat > deploy/nginx/bootstrap.conf <<EOF
server {
    listen 80;
    server_name ${DOMAIN};
    location /.well-known/acme-challenge/ { root /var/www/certbot; }
    location / { return 200 'awaiting certificate\n'; add_header Content-Type text/plain; }
}
EOF

    docker volume create deploy_certbot-www >/dev/null 2>&1 || true
    docker volume create deploy_certbot-conf >/dev/null 2>&1 || true

    docker run -d --name heimdall-bootstrap \
        -p 80:80 \
        -v "$(pwd)/deploy/nginx/bootstrap.conf:/etc/nginx/conf.d/default.conf:ro" \
        -v deploy_certbot-www:/var/www/certbot \
        nginx:alpine >/dev/null

    sleep 3

    docker run --rm \
        -v deploy_certbot-conf:/etc/letsencrypt \
        -v deploy_certbot-www:/var/www/certbot \
        certbot/certbot certonly --webroot -w /var/www/certbot \
        -d "${DOMAIN}" --email "${EMAIL}" \
        --agree-tos --no-eff-email --non-interactive

    docker rm -f heimdall-bootstrap >/dev/null
    rm -f deploy/nginx/bootstrap.conf
else
    say "Certificate for ${DOMAIN} already present"
fi

# --------------------------------------------------------------- 6. deploy --
say "Building and starting the stack"
$COMPOSE up -d --build

say "Waiting for the application to report healthy"
for i in $(seq 1 40); do
    if docker exec heimdall-app wget -q -O- http://localhost:8080/actuator/health 2>/dev/null \
        | grep -q '"status":"UP"'; then
        echo "  healthy after ${i} attempt(s)"
        break
    fi
    sleep 5
done

say "Deployed"
echo
echo "  https://${DOMAIN}"
echo
echo "  Check it:      curl -s https://${DOMAIN}/txn/config"
echo "  Logs:          docker compose -f deploy/docker-compose.prod.yml logs -f app"
echo "  Stop:          docker compose -f deploy/docker-compose.prod.yml down"
echo
echo "  IMPORTANT: the WebAuthn RP ID is now ${DOMAIN}. Any authenticator"
echo "  enrolled against a different domain will no longer work - re-enrol at"
echo "  https://${DOMAIN}/enroll.html"
echo
