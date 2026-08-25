# API reference

All endpoints accept and return `application/json`. Base URL is the deployment origin — the
same origin the WebAuthn RP ID is pinned to.

Two conventions run through the whole surface and are worth stating once:

- **The risk score is never returned to a caller.** Not on any endpoint, not in any error. A
  client that can read its own score has an oracle to tune inputs against, which is precisely
  what a carding operation wants. There is a test enforcing this.
- **Everything fails closed.** An unrecognised state, an unreachable dependency and an
  unparseable input all produce a refusal, never a pass.

---

## Transactions

### `POST /txn/initiate`

Scores the request, routes it, and issues a one-time code. This is the entry point.

**Request**

```json
{
  "merchantId": "merchant-001",
  "deviceSignals": {
    "fingerprint": "a1b2c3d4e5f6...",
    "canvas": "c0ffee1234567890",
    "webglRenderer": "ANGLE (NVIDIA GeForce RTX 3050)",
    "webglVendor": "Google Inc.",
    "fontCount": "29",
    "platform": "Win32",
    "webdriver": "false"
  },
  "amount": 1999.00,
  "timestamp": "2026-08-26T00:15:00Z"
}
```

The client address is taken from `X-Forwarded-For` when present, so the velocity windows work
correctly behind a tunnel or proxy.

**`200 OK`**

```json
{
  "txnId": "b69f1180-009f-48aa-8c6c-f956a91519f8",
  "challengeId": "kJ3nR8...",
  "otpLength": 6,
  "expiresInSeconds": 120,
  "maxAttempts": 3,
  "stepUpRequired": false
}
```

`stepUpRequired` tells the page which screen to prepare. It is *not* an authorisation
decision — the server re-decides at verification time, so a client that lies about it gains
nothing.

**Other responses**

| Status | Meaning |
|---|---|
| `400` | Structurally invalid — blank merchant, non-positive amount, missing signals |
| `403` | Refused by the anti-carding shield. No code is issued and none is sent |
| `502` | The code could not be delivered |

---

### `POST /txn/verify-otp`

**Request**

```json
{ "txnId": "b69f1180-...", "code": "483920" }
```

**Responses**

| Status | `status` | Meaning |
|---|---|---|
| `200` | `VERIFIED` | Complete. The payment was authorised and sent to the processor |
| `401` | `STEP_UP_REQUIRED` | **The code was correct and the payment is not authorised.** A biometric is required |
| `401` | `INVALID` | Wrong code. `attemptsRemaining` counts down |
| `423` | `LOCKED` | Three wrong attempts. The challenge is destroyed |
| `410` | `EXPIRED` | Unknown or expired — deliberately indistinguishable from one another |

`401 STEP_UP_REQUIRED` is **TC03 in HTTP form**. It is not an error: the primary factor was
satisfied and the transaction still is not authorised. Any client treating a correct code as
completion is wrong, and the server will not act on that belief.

---

### `GET /txn/config`

What the checkout page needs before rendering. Public, read-only, carries nothing sensitive.

```json
{ "brandName": "Heimdall", "otpLength": 6, "otpDelivery": "EMAIL" }
```

`otpDelivery` is reported so a load test can refuse to run against an instance that would
really send mail — `loadtest/*.ps1` check it before starting.

---

## Biometric — enrolment

### `POST /webauthn/register/start`

```json
{ "userId": "demo-user", "ticket": null }
```

Returns the options for `navigator.credentials.create()`, including `excludeCredentialIds`
listing every device already enrolled so an authenticator refuses to register itself twice.

**`ticket` is required once the account already holds a credential.** The first enrolment is
ungated — there is nothing yet to prove possession of, and in a deployed system the merchant
has authenticated the customer before they arrive. Every enrolment after the first must
present a ticket from `/webauthn/reauth/finish`, or the request is refused `401`.

> Gating this on a one-time code instead would have defeated TC03. That test models a thief
> who *has* the code; if a code could enrol a device, they would enrol their own finger and
> pass the very gate that had just refused them.

### `POST /webauthn/register/finish`

```json
{
  "userId": "demo-user",
  "challengeId": "...",
  "clientDataJSON": "<base64url>",
  "attestationObject": "<base64url>"
}
```

Stores the public key at `durable:pubkey:{userId}` with **no TTL**.

---

## Biometric — proving an existing device

### `POST /webauthn/reauth/start`

```json
{ "userId": "demo-user" }
```

Returns a challenge plus `credentialIds` for every enrolled device, so any of them can
confirm. `400` if the account has nothing enrolled — there is nothing to prove.

### `POST /webauthn/reauth/finish`

Takes the assertion and returns a **single-use ticket**, valid 120 seconds:

```json
{ "ticket": "9f3c...", "expiresInSeconds": 120 }
```

`401` if anything fails. One proof buys exactly one enrolment.

---

## Biometric — the step-up gate

### `POST /webauthn/assert/start`

```json
{ "txnId": "b69f1180-..." }
```

Returns a challenge **bound to that transaction**, plus `credentialIds` for every enrolled
device and the `amount` being confirmed — a customer asked for a fingerprint should be able
to see what they are approving.

Refused `400` unless the transaction exists, its OTP is verified, its route requires step-up,
and it has not already been confirmed.

### `POST /webauthn/assert/finish`

```json
{
  "txnId": "...", "challengeId": "...", "credentialId": "<base64url>",
  "clientDataJSON": "<base64url>", "authenticatorData": "<base64url>",
  "signature": "<base64url>", "userHandle": "<base64url>"
}
```

Verifies signature, origin, RP ID hash, the user-verification flag, and that the signature
counter advanced. On success the payment is authorised and sent.

| Status | Meaning |
|---|---|
| `200` | Confirmed and sent |
| `401` | Refused — `status: "BLOCKED"`, and the transaction is left exactly as found |
| `402` | Verified, but the processor declined |

The challenge is consumed **before** verification, not after: one that is burned only on
success can be retried indefinitely against a captured assertion.

### `GET /webauthn/status?userId=demo-user`

```json
{
  "userId": "demo-user", "registered": true, "registeredCount": 2,
  "rpId": "your-domain.ngrok-free.dev",
  "origin": "https://your-domain.ngrok-free.dev",
  "secureContextExempt": false
}
```

---

## Fraud feed — decision D2

### `GET /admin/risk-events`

**Requires `X-API-Key`.** Read-only. This is the fraud-analyst capability: a JSON endpoint,
deliberately not a dashboard.

| Parameter | Default | Meaning |
|---|---|---|
| `limit` | 100 | Most recent events, newest first |
| `blockedOnly` | false | Only traffic that was stopped |

```json
{
  "returned": 200, "stopped": 184, "capacity": 500,
  "events": [
    {
      "txnId": "...", "level": "BLOCKED", "route": "REJECT", "score": 0.99,
      "ip": "203.0.113.40", "device": "tc05slow9b8aeb94",
      "signals": { "crossAddress": 1.0, "ipVelocity": 0.05 }
    }
  ]
}
```

The component `signals` matter more than the verdict: a score without its constituents cannot
be acted on. The example above is TC05 — several addresses, one device.

Backed by a capped Redis list (`LPUSH` + `LTRIM`), in the `ephemeral:` namespace with a TTL.
Fraud logs proper flow outward to the analyst per the 0-level DFD; this endpoint is a live
view, not the system of record.

### `DELETE /admin/risk-events`

Empties the feed. `204`. Also requires the key.

---

## Metrics

### `GET /metrics/autofill`

```json
{
  "total": 24, "webotp": 11, "autocomplete": 8, "typed": 5,
  "autofillRatePercent": 79.17
}
```

`autofillRatePercent` is the figure the auto-fill claim is assessed on, measured server-side across
every transaction. This is the evidence for the auto-fill claim — not a caption on a page.

`DELETE /metrics/autofill` resets the counters before a measured run.

### `GET /metrics/delivery`

Delivery attempts, failures, and suppressed sends — the last being transactions that issued a
code while `fam.otp-delivery=NONE`.

---

## Health

### `GET /actuator/health`

```json
{ "status": "UP", "components": { "redis": { "status": "UP" } } }
```

Redis is included: an instance reporting `UP` while its datastore is unreachable would be
lying. **The mail health indicator is disabled deliberately** — Spring's version opens an
authenticated SMTP connection on *every* call, so any polling becomes a stream of logins and
the provider starts refusing them, which then presents as a credentials bug.
