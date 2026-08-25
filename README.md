# Heimdall

**A Frictionless Authentication Middleware: OTP Auto-Fill with Biometric Transaction
Confirmation and Anti-Carding Protection for Card-Not-Present Payments.**

A standalone, API-driven middleware that sits between a merchant checkout page and a payment
processor. It addresses the **Security–Friction Paradox**: the measures that reduce
card-not-present fraud are the same measures that drive cart abandonment.

---

## Screenshots

<img src="docs/screenshots/01-checkout.png" width="100%" alt="Checkout showing order, card, editable total and amount presets">

The checkout. The total is editable and the presets straddle the step-up threshold, so the
routing can be demonstrated live rather than by editing a constant and rebuilding.

<img src="docs/screenshots/02-payment-confirmed.png" width="100%" alt="Payment confirmed, with the background erupting">

A confirmed payment, carrying the processor's own reference. The background is a canvas
animation that reads transaction state directly: it gathers as the code is cut, erupts on
success, and dies when a payment is refused.

<img src="docs/screenshots/03-blocked.png" width="100%" alt="Payment blocked after three incorrect codes">

Three incorrect codes and the challenge is destroyed. A later correct code will not open it —
the transaction is gone, not merely locked.

<p align="center">
  <img src="docs/screenshots/04-enrolment.png" width="330" alt="Registering a device for biometric confirmation">
</p>

Enrolment, on the device itself — the private key is generated in that phone's secure hardware
and never leaves it, and only the public half is stored. The wording is deliberately neutral:
WebAuthn reports only *that* the user was verified, never whether by a face, a finger or the
device passcode, so the page does not claim one.

The gate is visible here. The account already holds a device, so this one cannot be added
without an assertion from the device already on file. Requiring a one-time code instead would
have defeated the whole point — a thief who has the code would simply enrol their own finger
and pass the gate that had just refused them.

### The anti-carding shield

<img src="docs/screenshots/05-shield-detection.png" width="100%" alt="Terminal output showing 93.3% and 90% detection">

Both attack shapes. The second is the one that matters: forty addresses making one request
each, so no per-address counter ever reaches two and a rate limiter sees forty unremarkable
visitors. It is caught because all forty share a device fingerprint — visible in the feed as
three different addresses carrying the identical device.

<img src="docs/screenshots/06-risk-scores.png" width="100%" alt="Risk scores grouped by level, each within its threshold band">

Stronger evidence than the detection percentage. `LOW` stops at 0.64 just under the 0.65
line, `ELEVATED` sits entirely between the two thresholds, and `BLOCKED` starts at 0.83 above
0.80. No event straddles a boundary — the classifier is obeying its configuration rather than
producing a number that happens to clear a target.

---

## What it does

Three capabilities, and the relationship between them is the point.

**1. OTP auto-fill.** The one-time code remains the *primary authentication factor*. What is
removed is only the manual read-and-type step — via the WebOTP API on Android/Chrome, and
`autocomplete="one-time-code"` everywhere else including iOS Safari. **The OTP is never
replaced.** Friction is removed from the delivery of security, not from security itself.

**2. Anti-carding shield.** Sliding-window velocity scoring per card-hash, per address and
per device, combined with browser fingerprinting (canvas, WebGL, font enumeration). Built to
catch the distributed low-and-slow pattern that per-IP rate limiting cannot see: forty
addresses making one request each never trip a counter, but they share one device.

**3. Biometric transaction confirmation.** A WebAuthn platform authenticator, used **only**
as a per-transaction step-up above a configurable risk or value threshold. Additive to the
OTP, never a substitute for it.

### The headline claim

> **A correct one-time code is not sufficient.** On a transaction routed to step-up, a valid
> OTP with the biometric withheld is **refused**.

That is TC03, and it is the claim the whole project rests on. It is enforced in one place —
`TransactionState.isAuthorised()` — which fails closed, and it is covered by an automated
test rather than a manual script.

---

## Quick start

### With Docker (recommended)

```bash
cp .env.example .env      # then fill in FAM_STATIC_DOMAIN and FAM_ADMIN_API_KEY
docker compose up -d --build
```

The checkout is then at `http://localhost:8080`.

### Without Docker

Requires JDK 17+, Maven 3.9+, and a Redis 7 container:

```bash
docker run -d --name redis -p 6379:6379 redis:7-alpine redis-server --appendonly yes
```

```bash
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

Real credentials go in `application-local.yml` (gitignored) — copy
`application-local.yml.example` and fill it in.

### HTTPS is mandatory

WebAuthn and WebOTP both refuse to run on an insecure origin, and `localhost` is the only
exemption. To reach the app from a phone, put it behind a tunnel with a **static** domain:

```bash
ngrok http --url=your-static-domain.ngrok-free.dev 8080
```

> **The domain must be fixed before anyone enrols a device.** It is the WebAuthn RP ID *and*
> the origin-bound suffix in the OTP message. A rotating URL silently invalidates every
> registered public key, and the failure looks like a WebAuthn bug rather than a
> configuration change.

---

## Architecture

```
   Merchant checkout  ──► POST /txn/initiate
                              │
                              ▼
                    ┌───────────────────────┐
                    │  Anti-Carding Shield  │  velocity + fingerprint → score
                    └───────────┬───────────┘
                                ▼
                    ┌───────────────────────┐
                    │ Risk Decision Engine  │  score + value → route
                    └───────────┬───────────┘
                 ┌──────────────┼──────────────┐
                 ▼              ▼              ▼
              REJECT        OTP_ONLY   OTP_WITH_STEP_UP
                 │              │              │
                 │              ▼              ▼
                 │        one-time code   code + WebAuthn assertion
                 │              │              │
                 │              └──────┬───────┘
                 ▼                     ▼
             blocked          isAuthorised() ── the single arbiter
                                       │
                                       ▼
                            Payment Processor Client
```

Five modules: `auth`, `shield`, `risk`, `biometric`, `session`. Full detail, including the mapping to the design diagrams, is in
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

### Routing

| Condition | Route | Outcome |
|---|---|---|
| score ≥ `bot-threshold` (0.80) | `REJECT` | Blocked before an OTP is issued |
| score ≥ `risk-threshold` (0.65) | `OTP_WITH_STEP_UP` | Code **and** biometric |
| amount ≥ `step-up-amount` (₹5,000) | `OTP_WITH_STEP_UP` | Code **and** biometric, at any score |
| otherwise | `OTP_ONLY` | Code alone |

Value escalates independently of score, which is why a ₹9,000 payment demands a biometric
even at zero risk.

---

## Technology

| Layer | Choice |
|---|---|
| Language / framework | Java 17, Spring Boot 3.3.5 |
| Datastore | Redis 7 with AOF — **the only datastore** |
| Biometric | WebAuthn4J 0.28.5 |
| OTP auto-fill | WebOTP API; `autocomplete="one-time-code"` |
| Frontend | HTML5 + vanilla JavaScript. No framework, no CSS library |
| Testing | JUnit 5, Mockito, MockMvc |
| Load testing | Apache JMeter 5.6.3 |
| Containers | Docker + Compose |
| Tunnel | ngrok, static domain |

### Two rules the datastore enforces

`SessionStore` is the single Redis access point, and the namespace rule is enforced by the
shape of its API rather than by discipline:

- **`ephemeral:*`** — always carries a TTL. OTPs, challenges, velocity counters, the capped
  risk-event list. The write method *requires* a TTL argument.
- **`durable:*`** — never carries one. WebAuthn public keys, API keys. The write method
  *rejects* a TTL argument.

There is deliberately no code path that can attach an expiry to a registered public key.

---

## Results

| Metric | Target | Measured |
|---|---|---|
| Auto-fill rate | ≥ 90%, zero keystrokes | ✅ demonstrated on handset via WebOTP |
| Carding detection (TC04, single address) | ≥ 90% | **93.3%** |
| Carding detection (TC05, distributed) | ≥ 90% | **90.0%** |
| Step-up block when biometric withheld | **100%** | ✅ enforced and tested |
| Throughput | ≥ 1,500 req/sec | **1,451 req/sec sustained** |
| p95 latency | < 250 ms | **93 ms** |

Risk classification, from a live run of the shield — every event on the correct side of a
configured threshold, none straddling:

| Level | Events | Score range |
|---|---|---|
| `LOW` | 12 | 0.26 – **0.64** |
| `ELEVATED` | 4 | **0.70** – **0.79** |
| `BLOCKED` | 184 | **0.83** – 0.99 |

Full evidence, including how to reproduce each figure, is in
[docs/EVIDENCE.md](docs/EVIDENCE.md).

---

## Testing

```bash
mvn clean test
```

**206 tests.** Tests that need Redis are guarded by `@EnabledIf` and skip cleanly without it;
all of them set `fam.otp-delivery=NONE`, so a test run can never consume a mail allowance.

To demonstrate the anti-carding shield end to end:

```bash
powershell -File loadtest\run-shield-demo.ps1
```

That script switches delivery off, runs both attack shapes, prints the analyst feed, and
restores the application afterwards. See [loadtest/README.md](loadtest/README.md).

---

## API

Full reference in [docs/API.md](docs/API.md). In brief:

| Endpoint | Purpose |
|---|---|
| `POST /txn/initiate` | Score, route, and issue a code |
| `POST /txn/verify-otp` | Verify the code; may return `STEP_UP_REQUIRED` |
| `POST /webauthn/register/start` · `/finish` | Enrol an authenticator |
| `POST /webauthn/reauth/start` · `/finish` | Prove an existing device before adding another |
| `POST /webauthn/assert/start` · `/finish` | The step-up gate |
| `GET /admin/risk-events` | Read-only fraud feed (API key) |
| `GET /metrics/autofill` | Auto-fill rate |

---

## Security notes

- **No card data ever reaches this server.** There is no PAN field anywhere in the codebase.
  Card details are collected by the processor's hosted checkout, which is what keeps this
  middleware outside full PCI-DSS scope.
- **Codes are drawn from `SecureRandom`**, compared in constant time, capped at three
  attempts, and deleted on success and on lock.
- **The risk score is never returned to a client.** A caller who can see its own score has an
  oracle to tune against.
- **WebAuthn challenges are bound to a transaction, not a session**, so an assertion captured
  while confirming a small purchase cannot authorise a large one. Challenges are also typed,
  so an assertion collected to enrol a device cannot authorise a payment.
- **Adding an authenticator requires one already enrolled.** The first is ungated; every one
  after it needs an assertion from a device already on file. Gating on an OTP instead would
  have defeated TC03, whose threat model is a thief who already has the code.

### Known limits, stated plainly

- **Device-bound credentials inherit the device's lock as their security floor.** WebAuthn
  reports only *that* user verification happened, never whether it was a biometric or the
  device PIN, so an attacker with the handset and its passcode is not distinguishable from
  the owner. This is true of every platform authenticator; the control for it is revocation,
  which belongs to the issuer.
- **Revocation is not exposed over HTTP.** `CredentialStore` supports removing a credential,
  but no endpoint calls it.
- **Indian carriers filter OTP-worded person-to-person SMS.** The WebOTP demonstration
  message must be trimmed to its bare origin-bound line. See
  [docs/EVIDENCE.md](docs/EVIDENCE.md).

---

## Scope

The scope was fixed before implementation began and the build follows it. Deliberately **out
of scope**: UPI and multi-rail abstraction, passkeys as a sole login factor, formal regulatory certification, the merchant frontend and the payment processor themselves, any fraud-analyst
dashboard UI, machine learning for bot detection, and any relational database.

Two deviations from the original plan, both recorded with their reasoning:

1. **Razorpay test mode instead of Stripe.** Stripe does not onboard Indian accounts without
   an invitation. An equivalent Indian sandbox is used, and nothing above
   `PaymentProcessorClient` knows or cares which.
2. **The fraud-analyst capability is a JSON endpoint, not a UI.** A read-only
   `GET /admin/risk-events` serves the use case without building a dashboard.

---

## Repository layout

```
src/main/java/com/srmcem/fam/
  auth/        OTP generation, delivery, verification, auto-fill metrics
  shield/      velocity engine, fingerprinting, scoring
  risk/        decision engine, processor client, fraud feed
  biometric/   WebAuthn registration, assertion, enrolment gate
  session/     SessionStore, transaction state
src/main/resources/static/    checkout and enrolment pages
loadtest/                     JMeter plan, bot simulator, shield demo
docs/                         architecture, API, evidence, deployment
```

---

## Licence

Not licensed for production use.
