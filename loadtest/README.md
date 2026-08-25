# Load testing

Two tools, for two different questions.

| Script | Question it answers |
|---|---|
| `bot-simulator.ps1`   | Does the shield stop TC04 and TC05? |
| `detection-curve.ps1` | What share of an attack gets stopped, against attack volume? |
| `run-load-test.ps1`   | Does the service hold 1,500 req/sec under 250 ms at p95? (TC06) |

## Before any run

Start the application with delivery suppressed and logging quiet:

```
mvn spring-boot:run "-Dspring-boot.run.arguments=--fam.otp-delivery=NONE --logging.level.root=WARN --logging.level.com.srmcem.fam=WARN"
```

Both flags matter, and neither is optional:

- **Delivery.** Every `/txn/initiate` would otherwise try to send a message.
  A run of any size exhausts a provider allowance in seconds and then measures
  the provider rather than this service. This project has already spent one
  allowance that way.
- **Logging.** Per-request disk logging is what stalls throughput near 400 RPS.
  It is a documented trap on this project, not a precaution.

## Detection is a function of attack volume, not a single number

The shield cannot flag traffic it has not yet seen. Blocking the first request
from an unknown device would mean blocking every first-time customer, so a
fixed number of attempts gets through before there is enough evidence to act.

Measured, on the configured thresholds:

| Attack | Volume | Got through | Detection |
|---|---|---|---|
| TC04 | 30  | 10 | 66.7% |
| TC04 | 60  | 10 | 83.3% |
| TC04 | 120 | 10 | **91.7%** |
| TC04 | 500 | 10 | **98.0%** |
| TC05 | 30  | 4  | 86.7% |
| TC05 | 60  | 4  | **93.3%** |
| TC05 | 250 | 4  | **98.4%** |

The number that gets through is **constant** - 10 for TC04, 4 for TC05 - and
it is the evidence required before the shield can act at all. TC05 needs less
because cross-address correlation saturates at five addresses while IP
velocity needs twenty.

the acceptance criteria's 90% target is therefore met from roughly 120 requests for TC04 and
60 for TC05. Real carding runs test thousands of cards, so the target holds
comfortably in the conditions the metric describes.

## Why the load plan gives every request a fresh identity

1,500 requests per second sharing one fingerprint is an attack, and the shield
would refuse it after about ten requests. The run would then be measuring how
fast the service says no - which is not what TC06 asks. Distinct identities
exercise the whole hot path: fingerprint, three velocity windows, cross-address
correlation, scoring, routing, OTP generation and storage.

## Keep-alive is not optional on Windows

Without connection reuse each request opens a fresh TCP connection. Windows
holds roughly 16,000 dynamic ports, each stuck in TIME_WAIT for two minutes, so
at a few hundred requests a second the port table is exhausted within twenty
seconds.

The first run here produced **24,580 connection failures** for exactly this
reason - a 57% error rate that had nothing to do with the service. The plan now
sets `use_keepalive` and HttpClient4.

If a run shows mass `HttpHostConnectException`, check this before concluding
anything about the application.

## TC06 - measured result

Single machine, 12 logical cores, 16 GB. Application, Redis in Docker, and the
load generator all on the same box - so these numbers are pessimistic relative
to the 2 vCPU / 4 GB dedicated instance the acceptance criteria describes.

| | Throughput | p95 | p99 | Errors |
|---|---|---|---|---|
| **At the required rate** | **1,500/sec** | **93 ms** | 136 ms | 0.00% |
| Unpaced ceiling | 1,677/sec | 329 ms | 432 ms | 0.00% |

**Target met.** 1,500 req/sec held flat for 43 seconds with p95 at 93 ms,
against a budget of 250 ms. Roughly 12% of headroom remains before the latency
budget is spent.

Reproduce with `run-load-test.ps1`, then `python analyse.py loadtest/results.jtl`.
The analyser reads the raw samples independently of JMeter's own HTML report,
so the two are a check on each other, and the `.jtl` can be handed to anyone
who wants to verify the claim themselves.

### Getting there took three fixes, and each one was a real defect

**Connection reuse.** The first run reported 677 req/sec with a 57% error
rate. The errors were `HttpHostConnectException` - Windows had run out of
ephemeral ports because the plan opened a fresh TCP connection per request.
Nothing to do with the service. Keep-alive: 0.00% errors.

**The Lettuce pool.** Still 677 req/sec, now with p95 at 570 ms. The machine
was 21% busy and Redis answered 101,000 ops/sec inside its own container, so
neither was the constraint. The pool was set to 32 connections at P2, and at
roughly six Redis round trips per request that caps out near 880 req/sec.
Threads were queueing for a connection. Raised to 200: 1,500 req/sec, p95 93 ms.

**One round trip too many.** `setAll` issued HSET and EXPIRE separately - two
trips on a path that runs on every transaction, and a window in which an OTP
key existed with no expiry. Now a single script.

The lesson worth keeping: every one of those looked like "the service is slow"
and none of them were.
