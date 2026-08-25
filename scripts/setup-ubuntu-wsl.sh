#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Frictionless Authentication Middleware - local environment setup
# Target: Ubuntu 22.04 / 24.04, Debian, or WSL2 (Ubuntu)
#
#   chmod +x setup-ubuntu-wsl.sh
#   ./setup-ubuntu-wsl.sh
#
# Safe to re-run. Installs only what is missing.
# ---------------------------------------------------------------------------
set -euo pipefail

# Detect WSL - GUI apps (IntelliJ, Postman) should go on the Windows side there
IS_WSL=0
if grep -qi microsoft /proc/version 2>/dev/null; then IS_WSL=1; fi

CODENAME="$(. /etc/os-release && echo "${UBUNTU_CODENAME:-$VERSION_CODENAME}")"
ARCH="$(dpkg --print-architecture)"

say() { printf '\n\033[1;36m==> %s\033[0m\n' "$1"; }

say "Base packages"
sudo apt-get update
sudo apt-get install -y \
  ca-certificates curl wget gnupg apt-transport-https \
  git unzip jq redis-tools build-essential

# --------------------------------------------------------------- Java 17
say "Java 17 (Eclipse Temurin) - required by Spring Boot 3.x"
if ! java -version 2>&1 | grep -q '"17'; then
  sudo install -m 0755 -d /etc/apt/keyrings
  wget -qO- https://packages.adoptium.net/artifactory/api/gpg/key/public \
    | sudo gpg --dearmor -o /etc/apt/keyrings/adoptium.gpg
  echo "deb [signed-by=/etc/apt/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb ${CODENAME} main" \
    | sudo tee /etc/apt/sources.list.d/adoptium.list > /dev/null
  sudo apt-get update
  sudo apt-get install -y temurin-17-jdk
fi

say "Maven"
sudo apt-get install -y maven

# --------------------------------------------------------------- Docker
say "Docker Engine + Compose plugin"
if ! command -v docker > /dev/null; then
  sudo install -m 0755 -d /etc/apt/keyrings
  sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
  sudo chmod a+r /etc/apt/keyrings/docker.asc
  echo "deb [arch=${ARCH} signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu ${CODENAME} stable" \
    | sudo tee /etc/apt/sources.list.d/docker.list > /dev/null
  sudo apt-get update
  sudo apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
  sudo usermod -aG docker "$USER"
  echo "NOTE: log out and back in (or run 'newgrp docker') before using docker without sudo."
fi

# --------------------------------------------------------------- Redis
say "Redis 7 container with AOF persistence enabled"
if ! sudo docker ps -a --format '{{.Names}}' | grep -qx redis; then
  sudo docker run -d --name redis --restart unless-stopped \
    -p 6379:6379 -v redis-data:/data \
    redis:7-alpine redis-server --appendonly yes
fi

# --------------------------------------------------------------- Node
say "Node.js 20 LTS (needed for Claude Code and JS tooling)"
if ! command -v node > /dev/null; then
  curl -fsSL https://deb.nodesource.com/setup_20.x | sudo -E bash -
  sudo apt-get install -y nodejs
fi

# --------------------------------------------------------------- ngrok
say "ngrok - HTTPS tunnel, mandatory for WebOTP and WebAuthn"
if ! command -v ngrok > /dev/null; then
  curl -sSL https://ngrok-agent.s3.amazonaws.com/ngrok.asc \
    | sudo gpg --dearmor -o /etc/apt/keyrings/ngrok.gpg
  echo "deb [signed-by=/etc/apt/keyrings/ngrok.gpg] https://ngrok-agent.s3.amazonaws.com bookworm main" \
    | sudo tee /etc/apt/sources.list.d/ngrok.list > /dev/null
  sudo apt-get update
  sudo apt-get install -y ngrok
fi

# --------------------------------------------------------------- JMeter
say "Apache JMeter"
JMETER_VER="5.6.3"
if [ ! -d "/opt/apache-jmeter-${JMETER_VER}" ]; then
  cd /tmp
  wget -q "https://dlcdn.apache.org/jmeter/binaries/apache-jmeter-${JMETER_VER}.tgz"
  sudo tar -xzf "apache-jmeter-${JMETER_VER}.tgz" -C /opt
  sudo ln -sf "/opt/apache-jmeter-${JMETER_VER}/bin/jmeter" /usr/local/bin/jmeter
  rm -f "apache-jmeter-${JMETER_VER}.tgz"
fi

# --------------------------------------------------------------- GUI tools
if [ "$IS_WSL" -eq 0 ]; then
  say "IDE and API client (snap)"
  sudo snap install intellij-idea-community --classic || true
  sudo snap install code --classic || true
  sudo snap install postman || true
else
  say "WSL detected - install IntelliJ, VS Code and Postman on the WINDOWS side"
  echo "  winget install JetBrains.IntelliJIDEA.Community"
  echo "  winget install Microsoft.VisualStudioCode"
  echo "  winget install Postman.Postman"
  echo "  (VS Code then connects into WSL with the 'WSL' extension)"
fi

# --------------------------------------------------------------- Claude Code
say "Claude Code"
sudo npm install -g @anthropic-ai/claude-code || true

# --------------------------------------------------------------- Verify
say "Verification"
printf 'java    : %s\n' "$(java -version 2>&1 | head -1)"
printf 'maven   : %s\n' "$(mvn -v 2>/dev/null | head -1)"
printf 'git     : %s\n' "$(git --version)"
printf 'node    : %s\n' "$(node -v)"
printf 'docker  : %s\n' "$(sudo docker --version)"
printf 'redis   : %s\n' "$(redis-cli -h 127.0.0.1 ping 2>/dev/null || echo 'not reachable yet')"
printf 'ngrok   : %s\n' "$(ngrok version 2>/dev/null || echo 'installed, needs authtoken')"
printf 'jmeter  : %s\n' "$(jmeter --version 2>/dev/null | head -2 | tail -1 || echo 'installed')"

cat <<'EOF'

------------------------------------------------------------------
NEXT - three manual steps the script cannot do for you
------------------------------------------------------------------
1. ngrok account + STATIC domain (free tier includes one):
     ngrok config add-authtoken <YOUR_TOKEN>
     ngrok http --url=<your-static-domain>.ngrok-free.app 8080
   Fix this domain BEFORE writing any WebAuthn code. The RP ID is
   pinned to it, and changing it invalidates every registered key.

2. Mailtrap.io free inbox for OTP email delivery - copy the SMTP
   host, port, username and password into application.yml.

3. Stripe test-mode account (or Razorpay sandbox) - copy the
   publishable and secret test keys.
------------------------------------------------------------------
EOF
