<#
  Bot simulator - the two attack shapes the project is judged on.

  TC04  a single address flooding the endpoint. The naive attack, and the one
        every rate limiter already catches.
  TC05  one browser spread thinly across many addresses. No per-IP counter
        ever crosses a threshold, so rate limiting sees nothing at all - this
        is the attack the fingerprint exists for.

  Run the app with delivery off, or the simulator will try to send a message
  per request and measure the mail provider instead:
      mvn spring-boot:run "-Dspring-boot.run.arguments=--fam.otp-delivery=NONE"

  Usage:
      .\bot-simulator.ps1                       both attacks
      .\bot-simulator.ps1 -Attack tc04          just the flood
      .\bot-simulator.ps1 -Attack tc05 -Ips 40  wider spread
#>
param(
  [ValidateSet('both','tc04','tc05')] [string] $Attack = 'both',
  [string] $BaseUrl = 'http://localhost:8080',
  [int]    $FloodRequests = 60,
  [int]    $Ips = 20,
  [string] $AdminKey = ''
)

# ---------------------------------------------------------------------------
# Preflight: never drive transactions against an instance that really delivers.
#
# This script issues a one-time code per attempt. Against a live delivery mode
# that is a message per attempt, which drains the provider's allowance and
# measures the mail provider rather than the shield. This has happened - a
# stale background run reached an instance in EMAIL mode and spent part of a
# monthly quota before anyone noticed. The shield absorbed most of it by
# blocking the traffic, which was luck, not a control.
# ---------------------------------------------------------------------------
try {
  $cfg = Invoke-RestMethod "$BaseUrl/txn/config" -TimeoutSec 6
} catch {
  throw "Cannot reach $BaseUrl/txn/config - is the application running? ($_)"
}
if ($cfg.otpDelivery -ne 'NONE') {
  throw @"
REFUSING TO RUN. Delivery is '$($cfg.otpDelivery)', not NONE.

Every attempt here issues a one-time code, and any that the shield lets
through would be really sent. Restart the application for the run:

  mvn spring-boot:run "-Dspring-boot.run.profiles=local" ``
      "-Dspring-boot.run.arguments=--fam.otp-delivery=NONE"
"@
}
"delivery      : $($cfg.otpDelivery) (verified before starting)"

$ErrorActionPreference = 'Stop'

function Send-Attempt {
  param([string] $Ip, [string] $Fingerprint, [decimal] $Amount = 500.00)

  $ts = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
  $body = @{
    merchantId    = 'merchant-001'
    deviceSignals = @{
      fingerprint   = $Fingerprint
      canvas        = 'c0ffee1234567890'
      webglRenderer = 'ANGLE (NVIDIA GeForce RTX 3050)'
      webglVendor   = 'Google Inc.'
      fontCount     = '29'
      platform      = 'Win32'
      webdriver     = 'false'
    }
    amount    = $Amount
    timestamp = $ts
  } | ConvertTo-Json -Compress

  try {
    Invoke-RestMethod -Uri "$BaseUrl/txn/initiate" -Method Post `
      -ContentType 'application/json' -Headers @{ 'X-Forwarded-For' = $Ip } `
      -Body $body -TimeoutSec 10 | Out-Null
    return 'allowed'
  } catch {
    if ([int]$_.Exception.Response.StatusCode -eq 403) { return 'blocked' }
    return 'error'
  }
}

function Show-Result {
  param([string] $Name, [int] $Allowed, [int] $Blocked, [int] $Errors, [double] $Seconds)
  $total = $Allowed + $Blocked + $Errors
  $rate  = if ($total -gt 0) { [math]::Round($Blocked * 100.0 / $total, 1) } else { 0 }
  ""
  "  attempts   : $total in $([math]::Round($Seconds,1))s"
  "  allowed    : $Allowed"
  "  blocked    : $Blocked   ($rate% of traffic stopped)"
  if ($Errors -gt 0) { "  errors     : $Errors" }
  ""
  # The target is at least 90% detection on simulated carding traffic.
  if ($rate -ge 90) { "  RESULT: $Name detection $rate% - meets the 90% target" }
  else { "  RESULT: $Name detection $rate% - BELOW the 90% target" }
}

'==================================================================='
"  BOT SIMULATOR   target $BaseUrl"
'==================================================================='

if ($Attack -in @('both','tc04')) {
  ''
  '### TC04 - single-address flood ###'
  "  $FloodRequests requests from 198.51.100.5, one device"
  $fp = 'tc04flood' + [guid]::NewGuid().ToString('N').Substring(0,22)
  $a=0; $b=0; $e=0
  $sw = [Diagnostics.Stopwatch]::StartNew()
  1..$FloodRequests | ForEach-Object {
    switch (Send-Attempt '198.51.100.5' $fp) {
      'allowed' { $a++ } 'blocked' { $b++ } default { $e++ }
    }
  }
  $sw.Stop()
  Show-Result 'TC04' $a $b $e $sw.Elapsed.TotalSeconds
}

if ($Attack -in @('both','tc05')) {
  ''
  '### TC05 - distributed low-and-slow ###'
  "  1 request each from $Ips addresses, all the SAME device"
  '  (no address exceeds one attempt - a rate limiter sees nothing)'
  $fp = 'tc05slow' + [guid]::NewGuid().ToString('N').Substring(0,22)
  $a=0; $b=0; $e=0
  $sw = [Diagnostics.Stopwatch]::StartNew()
  1..$Ips | ForEach-Object {
    switch (Send-Attempt "203.0.113.$_" $fp) {
      'allowed' { $a++ } 'blocked' { $b++ } default { $e++ }
    }
  }
  $sw.Stop()
  Show-Result 'TC05' $a $b $e $sw.Elapsed.TotalSeconds
}

if ($AdminKey) {
  ''
  '### what the analyst sees ###'
  try {
    $feed = Invoke-RestMethod -Uri "$BaseUrl/admin/risk-events?blockedOnly=true&limit=3" `
              -Headers @{ 'X-API-Key' = $AdminKey }
    "  $($feed.stopped) stopped events in the feed, newest three:"
    $feed.events | ForEach-Object {
      "    {0,-8} score {1}  ip {2,-15} device {3}" -f `
        $_.level, $_.score.ToString('0.00'), $_.ip, $_.device
    }
  } catch { "  feed unavailable: $($_.Exception.Message)" }
}
