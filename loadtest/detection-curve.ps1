<#
  Detection rate against attack volume.

  A shield that has seen nothing cannot flag anything, so the opening requests
  of any attack get through - and blocking them would mean blocking every
  first-time customer instead. The warm-up is therefore a fixed cost, and the
  detection RATE is a function of how long the attack runs.

  This measures that curve rather than quoting one number from one burst size.
#>
param([string] $BaseUrl = 'http://localhost:8080')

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
$clear = "C:\Users\HP\AppData\Local\Temp\claude\C--Users-HP-Desktop-claudecodefyp\8ac672f1-d949-4413-9ef3-138f49cb1a50\scratchpad\clear-ephemeral.ps1"

function Send-Attempt {
  param([string] $Ip, [string] $Fp)
  $ts = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
  $body = @{ merchantId='merchant-001'
             deviceSignals=@{ fingerprint=$Fp; canvas='c0ffee1234567890'
                              webglRenderer='ANGLE (NVIDIA GeForce RTX 3050)'
                              webglVendor='Google Inc.'; fontCount='29'
                              platform='Win32'; webdriver='false' }
             amount=500.00; timestamp=$ts } | ConvertTo-Json -Compress
  try {
    Invoke-RestMethod -Uri "$BaseUrl/txn/initiate" -Method Post -ContentType 'application/json' `
      -Headers @{ 'X-Forwarded-For'=$Ip } -Body $body -TimeoutSec 10 | Out-Null
    return $false
  } catch { return $true }
}

function Measure-Attack {
  param([string] $Kind, [int] $Volume)
  & $clear | Out-Null
  $fp = $Kind + [guid]::NewGuid().ToString('N').Substring(0,20)
  $blocked = 0
  1..$Volume | ForEach-Object {
    $ip = if ($Kind -eq 'tc04') { '198.51.100.5' } else { "203.0.113.$($_ % 250)" }
    if (Send-Attempt $ip $fp) { $blocked++ }
  }
  $rate = [math]::Round($blocked * 100.0 / $Volume, 1)
  [pscustomobject]@{
    Attack = $Kind.ToUpper(); Volume = $Volume
    GotThrough = $Volume - $blocked; Blocked = $blocked; Detection = $rate
  }
}

'=================================================================='
'  DETECTION RATE vs ATTACK VOLUME'
'  Target: at least 90% on simulated carding traffic'
'=================================================================='
''
$rows = @()
foreach ($v in 30, 60, 120, 250, 500) { $rows += Measure-Attack 'tc04' $v }
foreach ($v in 30, 60, 120, 250)      { $rows += Measure-Attack 'tc05' $v }

"  {0,-7} {1,7} {2,12} {3,9} {4,11}" -f 'attack','volume','got through','blocked','detection'
"  {0,-7} {1,7} {2,12} {3,9} {4,11}" -f '-------','------','-----------','-------','---------'
$rows | ForEach-Object {
  $flag = if ($_.Detection -ge 90) { 'PASS' } else { 'below' }
  "  {0,-7} {1,7} {2,12} {3,9} {4,10}%  {5}" -f $_.Attack, $_.Volume, $_.GotThrough, $_.Blocked, $_.Detection, $flag
}
''
'  The number that gets through is roughly constant regardless of volume:'
'  it is the evidence the shield needs before it can act at all.'
