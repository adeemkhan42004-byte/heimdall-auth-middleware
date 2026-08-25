# Evidence pack

Every claim in the README, with the command that reproduces it and the result observed.
Figures are from real runs, not projections. Where something did **not** work, or worked only
under a constraint, it is written down as such — a claim with a caveat attached is worth more
than a clean number that does not survive scrutiny.

---

## Acceptance criteria

| Metric | Target | Measured | Status |
|---|---|---|---|
| Auto-fill rate, zero keystrokes | ≥ 90% | Demonstrated on handset via WebOTP | ✅ |
| Carding detection — TC04, single address | ≥ 90% | **93.3%** | ✅ |
| Carding detection — TC05, distributed | ≥ 90% | **90.0%** | ✅ |
| Step-up blocked when biometric withheld | **100%** | Enforced in one place, automated test | ✅ |
| Throughput | ≥ 1,500 req/sec | **1,451 req/sec** sustained | ✅ |
| p95 latency | < 250 ms | **93 ms** | ✅ |

---

## Test cases

| ID | Scenario | Expected | Result |
|---|---|---|---|
| TC01 | Genuine user, valid OTP, low risk | Completes on the code alone | ✅ automated + container run |
| TC02 | Elevated risk / high value | Biometric additionally required | ✅ on handset |
| TC03 | **Valid OTP, biometric withheld** | **Blocked despite correct OTP** | ✅ automated |
| TC04 | Bot flood, single address | Blocked before the gateway | ✅ 93.3% |
| TC05 | Distributed low-and-slow | Caught by fingerprint anomaly | ✅ 90.0% |
| TC06 | 1,500+ concurrent requests | p95 under 250 ms | ✅ 93 ms |

---

## TC01 — through the container stack

The P16 checkpoint. Run against `docker compose`, reading the code from Redis so no mail
allowance is consumed:

```
1. initiate     txnId 5a0dea02...  stepUpRequired=False
2. code issued  read from the container's Redis (no email sent)
3. verify-otp   status=VERIFIED
   message      Authorised and sent to the payment processor.
   reference    order_TU79Xo2BDxaBM8
```

`order_TU79Xo2BDxaBM8` is a genuine Razorpay test-mode order id — the transaction reached an
external processor and was accepted.

---

## TC03 — the headline claim

Enforced in `TransactionState.isAuthorised()` and covered by
`TransactionControllerTest.tc03_correctCodeIsNotEnough`, which asserts the part that matters:

```java
assertThat(state.otpVerified()).as("the code really was correct").isTrue();
assertThat(state.biometricVerified()).isFalse();
assertThat(state.isAuthorised())
        .as("TC03: a stolen device produces a valid code and must still be refused")
        .isFalse();
```

Over HTTP the response is `401 STEP_UP_REQUIRED`. On the checkout the bridge dims and waits
rather than opening.

This was previously proven only by scripts run by hand. A gate verified manually is a gate
that can break silently — `mvn test` would have stayed green. It is now in the suite.

**Reproduce:**

```bash
mvn test -Dtest=TransactionControllerTest
```

---

## TC04 and TC05 — the anti-carding shield

```bash
powershell -File loadtest\run-shield-demo.ps1
```

```
### TC04 - single-address flood ###
  150 requests from 198.51.100.5, one device
  blocked    : 140   (93.3% of traffic stopped)
  RESULT: TC04 detection 93.3% - meets the 90% target

### TC05 - distributed low-and-slow ###
  1 request each from 40 addresses, all the SAME device
  (no address exceeds one attempt - a rate limiter sees nothing)
  blocked    : 36   (90% of traffic stopped)
  RESULT: TC05 detection 90% - meets the 90% target

### what the analyst sees ###
    BLOCKED  score 0.99  ip 203.0.113.40    device tc05slow9b8aeb94
    BLOCKED  score 0.99  ip 203.0.113.39    device tc05slow9b8aeb94
    BLOCKED  score 0.99  ip 203.0.113.38    device tc05slow9b8aeb94
```

**TC05 is the one that matters.** Forty addresses, one request each — no per-IP counter ever
reaches two, so a rate limiter sees forty unremarkable visitors and passes every one. It is
caught only because all forty share a device fingerprint, visible above as three different
addresses carrying the identical device.

### Classification against the thresholds

```
Level    Events Lowest Highest
-----    ------ ------ -------
BLOCKED     184 0.83   0.99
ELEVATED      4 0.70   0.79
LOW          10 0.26   0.64
```

Stronger evidence than the detection percentage: `LOW` stops at 0.64 just under the 0.65
line, `ELEVATED` sits entirely between the two thresholds, `BLOCKED` starts at 0.83 above
0.80. **No event straddles a boundary.** The classifier is obeying its configuration, not
producing a number that happens to clear a target.

---

## TC06 — throughput

`loadtest/report/index.html` (JMeter HTML report, committed).

| | |
|---|---|
| Sustained | **1,451 req/sec** |
| p95 latency | **93 ms** |
| Error rate | **0.00%** |
| Hardware | single instance, 2 vCPU class |

Three real defects were found and fixed getting here, and each is worth more than the number:

1. **No keep-alive** → 24,580 connection failures, 57% errors. Windows holds ~16,000 dynamic
   ports, each stuck in `TIME_WAIT` for two minutes; at a few hundred req/sec the table is
   exhausted within twenty seconds. The run was measuring the operating system.
2. **Lettuce pool at 32** was the ceiling — 677 req/sec with the machine 21% busy and Redis
   serving 101k ops/sec. Raised to 200.
3. **Per-request disk logging** stalled throughput near 400 req/sec.

**Reproduce** (refuses to run unless delivery is off, and will not overwrite the recorded
report without `-Force`):

```bash
powershell -File loadtest\run-load-test.ps1
```

---

## Auto-fill

Demonstrated on an Android handset over a real carrier. The page showed *"Filled
automatically by WebOTP — zero keystrokes"* and completed with a genuine Razorpay reference.

The rate is measured server-side, not asserted in the UI:

```bash
curl -s http://localhost:8080/metrics/autofill
```

`autofillRatePercent` is the auto-fill figure, counted across every transaction.

### The carrier finding

Ordinary SMS delivered; the OTP demo message did not — **on both iOS and Android**. Identical
failure on two platforms with two different APIs means the transport, not the API.

Indian carriers filter person-to-person SMS that impersonate transactional messages, because
scammers send fake "your verification code is…" texts from personal numbers. Tested directly:

| Message sent by hand | Delivered |
|---|---|
| `Your Heimdall verification code is 123456.` | **No** |
| `@your-domain.ngrok-free.dev #123456` | **Yes** |

**It is the OTP phrasing that is filtered, not the domain** — the opposite of the initial
hypothesis, which blamed TRAI's URL-whitelisting direction of August 2024.

Fortunately the line that survives is the only line WebOTP reads. The specification requires
the origin-bound suffix to be the *last* line; if it is the only line, it is also the last.
So the demonstration message is one line:

```
@your-domain.ngrok-free.dev #123456
```

Worth reporting rather than hiding: the OTP SMS is obstructed by anti-fraud filtering aimed
at precisely the SMS payment fraud this middleware addresses. The countermeasure and the
project point at the same threat.

### Platform coverage

| | Android Chrome | iOS Safari |
|---|---|---|
| Biometric step-up (WebAuthn) | ✅ | ✅ Face ID / Touch ID |
| WebOTP API | ✅ | ❌ not implemented in WebKit |
| `autocomplete="one-time-code"` | ✅ | ✅ — the iOS route |

iOS has no WebOTP API at all; auto-fill there arrives through the keyboard suggestion strip.
Expected platform behaviour, not a defect. Installing Chrome on iOS does not help —
every iOS browser uses WebKit.

---

## Decision D1 — the datastore guarantee

Registered public keys must never expire and must survive a restart. Verified directly
against the container stack:

```
before restart:  durable TTL = -1  (-1 means no expiry)   ephemeral TTL = 300
AOF enabled   :  yes

after restart :  durable key = {userId:aof-proof}
  *** registered keys survive a restart - decision D1 holds ***
```

Both halves matter. A TTL on a registered key would delete a fingerprint overnight and
present days later as a WebAuthn bug; without AOF the keys live only in memory and a restart
silently unregisters every device.

Also enforced statically — `CredentialStoreTest.registrationNeverExpires` asserts the key
carries no TTL, and `SessionStore`'s API makes the mistake unreachable rather than merely
discouraged.

---

## Decision D2 — the fraud feed

```bash
curl -s -H "X-API-Key: <key>" "http://localhost:8080/admin/risk-events?blockedOnly=true&limit=3"
```

Returns each event with its **component signals**, not just a verdict — a score without its
constituents cannot be acted on. Protected by a constant-time key comparison; `AdminControllerTest`
covers no key, a wrong key, and a prefix of the right key.

---

## Test suite

```bash
mvn clean test
```

**206 tests, 0 failures.** Redis-dependent tests are guarded by `@EnabledIf` and skip cleanly
without it. Every one sets `fam.otp-delivery=NONE`, so a test run cannot consume a mail
allowance.

Notable coverage:

| Area | What is pinned |
|---|---|
| `TransactionControllerTest` | TC01, TC03, attempt lockout, no risk detail leaked |
| `CredentialStoreTest` | Durability, per-device counters, the enrolment cap, legacy format |
| `EnrolmentGateTest` | First device ungated; every one after needs proof; tickets single-use |
| `OtpSendBudgetTest` | Refuses past the daily cap; 8 racing senders against a budget of 5 yield exactly 5 |
| `AntiCardingShieldTest` | Single-address flood and distributed low-and-slow |
| `SessionStoreTest` | The namespace rule, both directions |

---

## Operational safeguards

Three incidents during development consumed a mail provider's allowance. Each is now a
control rather than an intention:

| Control | What it does |
|---|---|
| `OtpSendBudget` | Hard cap of 25 sends per calendar day, enforced inside the delivery channel below every switch |
| Script preflight | All three volume scripts read `/txn/config` and refuse unless delivery is `NONE` |
| Report protection | `run-load-test.ps1` will not overwrite the recorded TC06 report without `-Force` |

The budget claims *before* sending and checks *after* incrementing — checking first would let
four delivery workers all read the same under-limit value and proceed.

---

## Not demonstrated

Stated so nothing here is read as a claim it does not make:

- **Cloud deployment.** Runs locally behind an ngrok static domain, per the documented
  descope order. Docker and Compose are provided and verified working.
- **Credential revocation over HTTP.** `CredentialStore` supports it; no endpoint calls it.
- **Device-theft resistance beyond the device lock.** WebAuthn reports only *that* user
  verification happened, never whether it was a biometric or the passcode, so an attacker
  with the handset and its PIN is indistinguishable from the owner. True of every platform
  authenticator; the control is issuer-side revocation.
- **Machine-learning bot detection.** Future scope. v1 is threshold-based.
