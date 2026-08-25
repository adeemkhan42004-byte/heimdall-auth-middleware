<#
  TC04 and TC05 - the anti-carding shield, end to end.

  Runs both attack shapes and restores the application afterwards.

  The simulator issues a one-time code per attempt, so it refuses to run
  against an instance that is really delivering mail. That check exists
  because the assumption failed twice: a stray run reached a live instance
  and spent part of a monthly allowance before anyone noticed. So this script
  does the switching itself rather than leaving it to be remembered:

      stop  ->  start with delivery OFF  ->  attack  ->  restore delivery

  The restore runs in a finally block, so an attack that fails part way
  through still leaves the application able to send codes for a demo.

  Usage:
      .\run-shield-demo.ps1
      .\run-shield-demo.ps1 -FloodRequests 150 -Ips 40
#>
param(
  [string] $BaseUrl        = 'http://localhost:8080',
  [int]    $FloodRequests  = 150,
  [int]    $Ips            = 40,
  [string] $ProjectRoot    = (Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path))
)

$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path

function Stop-App {
  $ids = netstat -ano | Select-String ':8080' | Select-String 'LISTENING' |
         ForEach-Object { $_.ToString().Trim().Split()[-1] } | Sort-Object -Unique
  foreach ($id in $ids) {
    $ci = Get-CimInstance Win32_Process -Filter "ProcessId=$id" -ErrorAction SilentlyContinue
    Stop-Process -Id $id -Force -Confirm:$false -ErrorAction SilentlyContinue
    if ($ci -and $ci.ParentProcessId) {
      Stop-Process -Id $ci.ParentProcessId -Force -Confirm:$false -ErrorAction SilentlyContinue
    }
  }
}

function Start-App {
  param([string] $DeliveryMode)

  $runArgs = @('-q','-o','spring-boot:run','-Dspring-boot.run.profiles=local')
  if ($DeliveryMode -eq 'NONE') {
    $runArgs += '-Dspring-boot.run.arguments=--fam.otp-delivery=NONE'
  }
  $log = Join-Path $env:TEMP "heimdall-shield-demo.log"
  Start-Process -FilePath 'mvn.cmd' -ArgumentList $runArgs `
      -WorkingDirectory $ProjectRoot -RedirectStandardOutput $log `
      -RedirectStandardError "$log.err" -WindowStyle Hidden

  for ($i = 0; $i -lt 40; $i++) {
    try {
      $cfg = Invoke-RestMethod "$BaseUrl/txn/config" -TimeoutSec 4
      if ($cfg.otpDelivery -eq $DeliveryMode) { return $cfg }
    } catch { Start-Sleep -Seconds 3 }
  }
  throw "application did not come up in '$DeliveryMode' mode - see $log"
}

# The fraud feed's key lives in the gitignored local config, never in the repo.
function Get-AdminKey {
  $file = Join-Path $ProjectRoot 'application-local.yml'
  if (-not (Test-Path $file)) { return '' }
  $m = Select-String -Path $file -Pattern 'admin-api-key:\s*(\S+)'
  if ($m) { return $m.Matches[0].Groups[1].Value.Trim() }
  return ''
}

'=========================================================='
'  Anti-carding shield - TC04 and TC05'
'=========================================================='
''
'Stopping the application and restarting with delivery OFF...'
Stop-App
$cfg = Start-App -DeliveryMode 'NONE'
"  delivery is now $($cfg.otpDelivery) - no message can be sent during the run"
''

try {
  & (Join-Path $here 'bot-simulator.ps1') `
      -BaseUrl $BaseUrl -FloodRequests $FloodRequests -Ips $Ips `
      -AdminKey (Get-AdminKey)
}
finally {
  ''
  'Restoring the application with delivery ON...'
  Stop-App
  $cfg = Start-App -DeliveryMode 'EMAIL'
  "  delivery is back to $($cfg.otpDelivery) - the checkout can send codes again"
  ''
  '=========================================================='
}
