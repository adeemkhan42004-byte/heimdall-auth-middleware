# Architecture

How the system is put together, and why the
non-obvious decisions were made. Where the implementation departs from the original plan it
says so rather than glossing over it.

---

## 1. The problem being solved

Card-not-present fraud is countered with authentication steps, and each step costs
conversions. That is the **Security–Friction Paradox**: the measures that reduce fraud are
the same measures that drive cart abandonment.

The usual response is to trade one against the other. This middleware refuses the trade by
separating *the factor* from *the friction of using it*:

- The one-time code stays. It is the primary factor and is never replaced.
- The **manual read-and-type step** is removed by auto-fill.
- The remaining friction is **spent selectively**, on the transactions that warrant it, via
  risk-based routing.

A step-up that every customer sees is a tax. A step-up that fires on the risky fraction is a
control.

---

## 2. Five modules

| # | Module | Package | Responsibility |
|---|---|---|---|
| 1 | Authentication | `auth` | OTP generation, Redis TTL storage, validation, delivery |
| 2 | Anti-Carding Shield | `shield` | Velocity and fingerprint scoring |
| 3 | Risk Decision Engine | `risk` | Route selection; processor client |
| 4 | Biometric Confirmation | `biometric` | WebAuthn challenge and assertion |
| 5 | Session & State | `session` | All ephemeral state in Redis, no session affinity |

**There is no sixth module.** The fraud feed (`GET /admin/risk-events`) is an output
interface on module 3, not a module of its own — decision D3. There are five modules, and
that stays true.

---

## 3. Data flow

```
 Customer ──► Merchant checkout ──► POST /txn/initiate ──┐
                                                          │
                    ┌─────────────────────────────────────▼──────────────┐
                    │ 1. ANTI-CARDING SHIELD                             │
                    │    velocity: card-hash / address / device          │
                    │    fingerprint: canvas, WebGL, fonts               │
                    │    noisy-or combination ──► score 0.0 … 1.0        │
                    └─────────────────────────────────────┬──────────────┘
                                                          │
                    ┌─────────────────────────────────────▼──────────────┐
                    │ 2. RISK DECISION ENGINE                            │
                    │    classify(score) ──► LOW | ELEVATED | BLOCKED    │
                    │    + value ──► route                               │
                    └───────┬──────────────────┬───────────────┬─────────┘
                            │                  │               │
                    REJECT  │        OTP_ONLY  │  OTP_WITH_STEP_UP
                            │                  │               │
                            │      ┌───────────▼──────┐  ┌─────▼──────────┐
                            │      │ 3. OTP issued    │  │ 3. OTP issued  │
                            │      │    auto-filled   │  │    auto-filled │
                            │      └───────────┬──────┘  └─────┬──────────┘
                            │                  │               │
                            │                  │        ┌──────▼──────────┐
                            │                  │        │ 4. WebAuthn     │
                            │                  │        │    assertion    │
                            │                  │        └──────┬──────────┘
                            │                  │               │
                            │                  └───────┬───────┘
                            │                          │
                            │              ┌───────────▼─────────────┐
                            │              │  isAuthorised()         │
                            │              │  THE SINGLE ARBITER     │
                            │              └───────────┬─────────────┘
                            │                          │
                            ▼                          ▼
                     risk event ──► feed      Payment Processor Client
                                                       │
                                                       ▼
                                              merchant confirmation
```

Every path ends at one of two places: refused, or through `isAuthorised()`. There is no third
exit, and no way to reach the processor that bypasses it.

### Why the fraud feed is an endpoint, not a dashboard

The original design was inconsistent: it drew the fraud dashboard as an **external system**
in one place and put report review **inside** the boundary in another. Both cannot be right.

**Resolution (decision D2):** a read-only, API-key-protected JSON endpoint. It serves the use
case without building a dashboard.

---

## 4. Domain model

The original class names and method signatures are preserved. Where the implementation adds
something, it is listed as an addition rather than a rename.

| Designed | Implementation | Notes |
|---|---|---|
| `TransactionRequest` | `model/TransactionRequest` | `validate():boolean` as specified |
| `AntiCardingShield` `+scoreRequest()` `+flagBot()` | `shield/AntiCardingShield` | Scoring split into `VelocityEngine` and `DeviceFingerprint` |
| `RiskDecisionEngine` `+classify()` `+routeDecision()` | `risk/RiskDecisionEngine` | Both signatures retained; `decide()` added, returning the reason alongside the route |
| `AuthenticationService` `+generateOTP()` `+verifyOTP()` | `auth/AuthenticationService` | Delivery abstracted behind `OtpDeliveryChannel` |
| `BiometricConfirmHandler` `+requestConfirmation()` `+verifyAssertion()` | `biometric/BiometricConfirmHandler` | Signature checking extracted to `WebAuthnAssertionVerifier`, shared with the enrolment gate |
| `SessionStore` `+get()/set()` `+expire()` | `session/SessionStore` | Namespace rule enforced by API shape |
| `PaymentProcessorClient` `+send()` `+receiveResponse()` | `risk/PaymentProcessorClient` | Both signatures retained |

`RiskLevel` is `LOW | ELEVATED | BLOCKED`, as designed.

### `publicKeyStore:Map` holds more than one key per user

The design specifies a Map, and `allowCredentials` is a list in the WebAuthn specification. An
account may enrol several authenticators — a phone and a computer are two devices. This is
not a new capability; it is storing more than one of something already stored.

It also closed a real defect. With one credential per user, `save()` overwrote: enrolling a
second device destroyed the first. Worse, once several could coexist, an attacker's key would
have sat silently beside the legitimate one. Hence the enrolment gate in §7.

---

## 5. The single arbiter

`TransactionState.isAuthorised()` is the only place a payment becomes authorised:

```java
public boolean isAuthorised() {
    if (!otpVerified) return false;
    if (route == null) return false;
    if (route == Route.REJECT) return false;
    if (route.requiresStepUp()) return biometricVerified;
    return true;
}
```

Four properties, and each is deliberate:

1. **A null route is refused.** An unknown state is not a permissive one.
2. **The OTP is checked first** — it is the primary factor, and no other check substitutes.
3. **Step-up routes demand the biometric explicitly.** This line *is* TC03.
4. **Nothing falls through to `true`.** The question asked is "can this be proven?", not "is
   there a reason to refuse?".

Centralising it matters more than the logic. A rule repeated in three call sites becomes
three rules the moment one is edited.

---

## 6. Datastore — decision D1

**Redis is the only datastore.** No relational database, no JPA. Two namespaces, and the rule
is enforced by the shape of `SessionStore`'s API rather than by discipline:

| Namespace | TTL | Holds |
|---|---|---|
| `ephemeral:*` | **always** | OTPs, challenges, velocity windows, tickets, risk-event feed, send budget |
| `durable:*` | **never** | WebAuthn public keys, merchant API keys |

`set(key, value, ttl)` rejects a `durable:` key. `set(key, value)` rejects an `ephemeral:`
one. **There is no code path that can attach an expiry to a registered public key** — the
mistake is unreachable rather than merely avoided.

Redis runs with `appendonly yes`. Without AOF, registered authenticators live only in memory
and a restart silently unregisters every device — a failure that surfaces days later as a
WebAuthn bug rather than as data loss.

### Why the hot path is fast

The 1,500 req/sec target constrains the design. Every multi-step Redis operation is a single
Lua script, so it is one round trip and atomic:

- `SLIDING_WINDOW` — record and count three velocity windows at once
- `PUSH_CAPPED` — `LPUSH` + `LTRIM` + `EXPIRE` + `LLEN` in one call
- `SET_ALL_WITH_TTL` — write a hash and set its expiry together

Lettuce is pooled at 200 connections. At 32 the pool itself was the ceiling — 677 req/sec
with the machine 21% busy and Redis serving 101k ops/sec.

---

## 7. Security design

### Bound to a transaction, not a session

A WebAuthn challenge records the `txnId` it was issued for, and verification refuses any
mismatch. Session-bound challenges would let an assertion captured while confirming a ₹200
purchase authorise a ₹90,000 one — both live in the same session.

### Challenges are typed

Two flows now issue challenges: the payment gate and the enrolment proof. Each challenge
carries a `purpose` that is checked on the way back. Without it, an assertion collected while
proving possession to *add a device* could be presented at the *payment* gate — genuine
signature, enrolled credential, every other check passing, and a customer who consented to
registering a device rather than to paying.

### Enrolment requires an existing authenticator

Registration was open: a POST carrying a `userId` returned a valid challenge, so anyone
reaching the API could put their own fingerprint on any account.

The obvious fix — requiring a one-time code — would have **destroyed TC03**. That test models
a thief who *has* the code. If a code could enrol a device, the thief enrols their own finger
and passes the gate that just refused them, and the gate still passes its own test while
being trivially bypassable.

The rule instead: the **first** authenticator is ungated, because there is nothing yet to
prove possession of and the merchant has authenticated the customer upstream. **Every one
after it** requires an assertion from a device already on file, exchanged for a single-use
ticket valid two minutes.

### Fails closed throughout

Verification returns `false` or throws on every path. An unreachable processor is a decline,
never an approval — an unreachable processor has charged nobody.

### The score is never exposed

`/txn/initiate` returns only `txnId`, `challengeId`, `otpLength`, `expiresInSeconds`,
`maxAttempts`, `stepUpRequired`. A caller who can read its own risk score has an oracle to
tune inputs against.

### No card data, ever

There is no PAN field anywhere in the codebase, so the outbound request has nothing
card-shaped to carry even if a caller supplied one. Card details are collected by the
processor's hosted checkout. This is what keeps the middleware outside full PCI-DSS scope.

---

## 8. Scoring

Component signals are combined with a **noisy-or**:

```
score = 1 − Π(1 − wᵢ·cᵢ)
```

Chosen over a weighted sum because the signals are not independent evidence of the same
thing, and because a sum lets one strong indicator be diluted by several weak ones. Under
noisy-or, any single confident signal drives the score up on its own — which is the desired
behaviour when one signal alone is sufficient grounds for suspicion.

| Signal | Weight |
|---|---|
| Card velocity | 0.90 |
| Address spread (one device, many addresses) | 0.90 |
| Device velocity | 0.85 |
| IP velocity | 0.80 |
| Fingerprint anomaly | 0.55 |

Address spread is weighted highest alongside card velocity because it is the TC05 signal: it
is what catches an attack that no per-IP counter can see.

Thresholds, all configurable:

| Setting | Value | Effect |
|---|---|---|
| `risk-threshold` | 0.65 | `ELEVATED` — step-up |
| `bot-threshold` | 0.80 | `BLOCKED` — rejected |
| `step-up-amount` | ₹5,000 | Step-up regardless of score |

Value escalates independently of score. A high-value transaction at zero risk still takes the
step-up route — risk and value are separate reasons to want more assurance.

---

## 9. Deviations from the submitted documents

Stated plainly, with reasoning.

**Razorpay instead of Stripe.** Stripe does not onboard Indian accounts without an invitation. An equivalent Indian sandbox is used. Nothing above
`PaymentProcessorClient` knows which processor is behind it, so the middleware's behaviour is
unchanged.

**The fraud capability is an endpoint, not a UI.** See §3.

**Cloud deployment replaced by a tunnel.** Containerisation was always optional, and the
documented descope order puts cloud deployment first. The application runs locally behind
an ngrok static domain, which satisfies the HTTPS requirement that WebAuthn and WebOTP both
impose. Docker and Compose are provided and working.

---

## 10. Known limits

- **Device-bound credentials inherit the device's lock as their security floor.** WebAuthn
  reports only *that* user verification occurred, never whether it was a biometric or the
  device passcode — the relying party is given one bit. An attacker with the handset and its
  PIN is therefore indistinguishable from the owner. This is true of every platform
  authenticator deployed anywhere; the control is revocation, which belongs to the issuer.
- **Revocation is not exposed over HTTP.** `CredentialStore` can remove a credential, but no
  endpoint calls it.
- **Bot detection is threshold-based, not learned.** Machine learning is future scope,
  deliberately excluded from v1.
- **Indian carriers filter OTP-worded person-to-person SMS**, so the WebOTP demonstration
  message must be reduced to its bare origin-bound line. Measured and documented in
  [EVIDENCE.md](EVIDENCE.md).
