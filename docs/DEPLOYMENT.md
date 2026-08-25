# Deployment — Oracle Cloud Always Free

Puts Heimdall on a public HTTPS URL that stays up with your laptop closed.

**Cost: zero.** Oracle's Always Free tier is free indefinitely, not a trial. The domain below
is free too.

**Time: about an hour**, most of it waiting for Oracle.

---

## Before you start — three things to know

**You must create the account yourself.** Oracle asks for a card to verify identity. It is
not charged for Always Free resources, but nobody should enter your payment details except
you.

**Your enrolled phone will stop working on the new domain.** The WebAuthn RP ID is pinned to
the hostname, and a credential registered against `your-domain.ngrok-free.dev` is not
valid on any other domain. That is the single most expensive mistake available in this
project, and it is silent - the failure presents as a WebAuthn bug rather than as a
configuration change. You re-enrol once at `https://<new-domain>/enroll.html` and it is done.

**Your local setup keeps working.** Deploying changes nothing on your laptop. If the demo
matters more than the deployment, run the demo locally on ngrok and treat the cloud instance
as a bonus.

---

## 1. Oracle account

1. Go to **oracle.com/cloud/free** and sign up.
2. **Choose your home region carefully — it cannot be changed.** Pick one near you
   (`India South (Hyderabad)` or `India West (Mumbai)`).
3. Verify with a card. Confirm the account is **Always Free eligible** on the dashboard.

> Capacity for the free ARM shape is often exhausted in popular regions. If you get *"Out of
> host capacity"*, either retry over a few hours or pick the smaller `VM.Standard.E2.1.Micro`
> AMD shape, which is also Always Free and enough for this application.

---

## 2. Create the instance

**Compute → Instances → Create Instance**

| Field | Value |
|---|---|
| Image | **Ubuntu 22.04** (not Oracle Linux — the script assumes `apt`) |
| Shape | **VM.Standard.A1.Flex**, 2 OCPU / 12 GB (or `E2.1.Micro` if capacity is short) |
| Networking | Assign a **public IPv4 address** |
| SSH keys | **Save the private key.** It is shown once and cannot be recovered |

Note the **public IP** once it starts.

---

## 3. Open the ports — both firewalls

**This is the step that catches everyone.** Oracle has two, and opening one alone produces a
connection that simply times out with no error to search for.

**Firewall 1 — the console:** Networking → Virtual Cloud Networks → your VCN → Subnet →
Security List → **Add Ingress Rules**:

| Source CIDR | Protocol | Destination port |
|---|---|---|
| `0.0.0.0/0` | TCP | `80` |
| `0.0.0.0/0` | TCP | `443` |

**Firewall 2 — the instance's own iptables.** Oracle's Ubuntu images ship with a `REJECT` rule
in the `INPUT` chain. `deploy.sh` handles this and persists it, so it survives a reboot.

---

## 4. A free domain

Let's Encrypt will not issue a certificate for a bare IP address, so you need a hostname.
**DuckDNS** gives one free, permanently:

1. Go to **duckdns.org**, sign in with Google/GitHub.
2. Create a subdomain, e.g. `heimdall-srmcem` → `heimdall-srmcem.duckdns.org`.
3. Put your instance's **public IP** in the box and press **update ip**.
4. Confirm it resolves:

```bash
nslookup heimdall-srmcem.duckdns.org
```

Wait until it returns your IP before continuing — certificate issuance fails otherwise, and
Let's Encrypt rate-limits repeated failures.

---

## 5. Get the code onto the server

From your laptop:

```bash
ssh -i C:\path\to\your-key.key ubuntu@YOUR_PUBLIC_IP
```

Then on the server:

```bash
sudo apt-get update && sudo apt-get install -y git && git clone YOUR_REPO_URL heimdall && cd heimdall
```

No repository yet? Copy it up instead, from your laptop:

```bash
scp -i C:\path\to\your-key.key -r C:\Users\HP\Desktop\claudecodefyp ubuntu@YOUR_PUBLIC_IP:~/heimdall
```

---

## 6. Deploy

On the server, in the project directory:

```bash
chmod +x deploy/deploy.sh && sudo ./deploy/deploy.sh heimdall-srmcem.duckdns.org you@example.com
```

The script installs Docker, opens and persists the firewall rules, creates `.env` and pauses
for you to fill it in, obtains the certificate, then builds and starts the stack.

When it pauses, fill in `.env` in another SSH session (or press Ctrl-C, edit, and re-run — it
is idempotent):

```bash
nano .env
```

Generate the admin key with:

```bash
openssl rand -hex 24
```

The mail and processor credentials are the same ones in your local `application-local.yml`.

---

## 7. Check it

```bash
curl -s https://heimdall-srmcem.duckdns.org/txn/config
```

Expect `{"brandName":"Heimdall","otpLength":6,"otpDelivery":"EMAIL"}`.

Then open the URL on your phone. **Re-enrol at `/enroll.html`** — the RP ID has changed, so
your old credential is not valid here.

Also update your SMS template, since the origin-bound suffix must match the new domain:

```
@heimdall-srmcem.duckdns.org #123456
```

---

## Everyday commands

| | |
|---|---|
| Logs | `docker compose -f deploy/docker-compose.prod.yml logs -f app` |
| Restart | `docker compose -f deploy/docker-compose.prod.yml restart app` |
| Update after a code change | `git pull && docker compose -f deploy/docker-compose.prod.yml up -d --build` |
| Stop | `docker compose -f deploy/docker-compose.prod.yml down` |
| **Never** | `down -v` — that destroys registered authenticators |

---

## What is different in production

**The application is not published to the host.** Only nginx is reachable. This is not
tidiness: nginx **overwrites** `X-Forwarded-For` with the real peer address, and
`ClientIpResolver` reads the leftmost entry. If the app port were exposed, an attacker could
supply a fabricated address on every request, no per-address velocity window would ever
accumulate, and the shield's address dimension would be defeated. Publishing 8080 would
reopen exactly that hole.

**Certificates renew themselves.** certbot attempts twice daily; nginx reloads every twelve
hours to collect a new one without dropping connections.

**Redis is not exposed at all.** An internet-reachable Redis with no password is one of the
most reliable ways to lose a machine.

---

## When it does not work

| Symptom | Cause |
|---|---|
| Connection times out, no error | A firewall. Check **both** — console Security List *and* `sudo iptables -L INPUT -n --line-numbers` |
| Certificate request fails | DNS not propagated. `nslookup` the domain, wait, retry |
| `Out of host capacity` | Free ARM capacity exhausted in that region. Retry later or use `E2.1.Micro` |
| App unhealthy, Redis fine | Almost always a missing value in `.env`. `docker compose -f deploy/docker-compose.prod.yml logs app` |
| Biometric fails after deploying | Expected. The RP ID changed — re-enrol at `/enroll.html` |
| Auto-fill stops offering the code | The SMS suffix still names the old domain |

---

## Honest assessment

This is worth doing if you want the project reachable after submission, or want to say "it is
deployed" and mean it.

It is **not** required. Containerisation was always optional, and the documented
descope order puts cloud deployment first — run locally behind the tunnel. If time is
short, the ngrok setup already satisfies HTTPS, your phone is already enrolled, and every
test case has been demonstrated on it.

The strongest position is both: demo from the laptop where you know it works, and mention the
deployment exists.
