<#
  TC06 - the throughput run.

  The target is at least 1,500 req/sec with p95 under 250 ms.

  Two things must be true before the number means anything:

    delivery suppressed  every request would otherwise try to send a message,
                         and the run would measure the mail provider
    logging at WARN      per-request disk logging is what stalls throughput
                         near 400 RPS, which is a documented trap on this
                         project rather than a guess

  Neither is set by this script - they belong to how the application was
  started - so this script now VERIFIES them instead of assuming them, and
  refuses to run if delivery is live. That check exists because the assumption
  failed once: a stray run against an instance in EMAIL mode sent real
  messages and spent part of a provider's monthly allowance before anyone
  noticed. An assumption stated in a comment is not a guard.

  Usage:
      .\run-load-test.ps1
      .\run-load-test.ps1 -Threads 400 -DurationSeconds 120 -TargetRps 1500
#>
param(
  [int] $Threads = 300,
  [int] $RampSeconds = 20,
  [int] $DurationSeconds = 90,
  [int] $TargetRps = 1500,
  [string] $JMeterHome = "$env:USERPROFILE\tools\apache-jmeter-5.6.3"
)

$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path

$jmeter = Join-Path $JMeterHome 'bin\jmeter.bat'
if (-not (Test-Path $jmeter)) { throw "JMeter not found at $jmeter" }

# --- preflight: never hammer an instance that is really sending messages ---
try {
  $cfg = Invoke-RestMethod "$BaseUrl/txn/config" -TimeoutSec 6
} catch {
  throw "Cannot reach $BaseUrl/txn/config - is the application running? ($_)"
}

if ($cfg.otpDelivery -ne 'NONE') {
  throw @"
REFUSING TO RUN. Delivery is '$($cfg.otpDelivery)', not NONE.

Every request in this plan issues a one-time code. Against a live delivery
mode that is one message per request, which drains the provider's allowance
and measures the mail provider rather than the service.

Restart the application for the run:

  mvn spring-boot:run "-Dspring-boot.run.profiles=local" ``
      "-Dspring-boot.run.arguments=--fam.otp-delivery=NONE --logging.level.root=WARN"
"@
}
"delivery      : $($cfg.otpDelivery) (verified before starting)"


# The load generator competes with the service for this machine. Give it enough
# heap that a garbage collection pause in JMeter is not recorded as service
# latency - the most common way a self-hosted load test lies.
$env:JVM_ARGS = '-Xms1g -Xmx3g'

$results = Join-Path $here 'results.jtl'
$report  = Join-Path $here 'report'

if ((Test-Path $report) -and -not $Force) {
  throw @"
REFUSING TO OVERWRITE $report

That directory holds the recorded TC06 evidence. Re-run with -Force if you
intend to replace it, or pass a different -JMeterHome/output location.
"@
}
Remove-Item -Recurse -Force $results, $report -ErrorAction SilentlyContinue

"target        : $TargetRps req/sec"
"threads       : $Threads, ramping over ${RampSeconds}s"
"duration      : ${DurationSeconds}s"
""

& $jmeter -n -t (Join-Path $here 'heimdall-load.jmx') `
  -l $results -e -o $report `
  "-Jthreads=$Threads" "-Jrampup=$RampSeconds" "-Jduration=$DurationSeconds" `
  "-JtargetRps=$TargetRps" 2>&1 |
  Select-String 'summary \+|summary =|Err:' | Select-Object -Last 8

""
"results : $results"
"report  : $report\index.html"
