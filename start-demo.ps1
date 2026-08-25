<#
  Heimdall - bring everything up for a demonstration.

  Three things have to be running, and the site is dead without any one of
  them:

      Docker + Redis   all state lives here - codes, sessions, and the
                       registered fingerprints
      the application  serves port 8080
      ngrok            the public HTTPS address the phone actually reaches

  Idempotent: anything already running is left alone, so it is safe to run
  twice if you are not sure.

  Usage:
      .\start-demo.ps1
      .\start-demo.ps1 -Delivery NONE     (for load runs - sends no email)
#>
param(
  [ValidateSet('EMAIL','NONE')] [string] $Delivery = 'EMAIL',
  [string] $Domain = ''
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $root

# The tunnel domain is deployment configuration, not source. It is read from
# application-local.yml, which is gitignored, so a public checkout of this
# repository carries no one's personal address.
if (-not $Domain) {
    $local = Join-Path $root 'application-local.yml'
    if (Test-Path $local) {
        $m = Select-String -Path $local -Pattern 'static-domain:\s*(\S+)'
        if ($m) { $Domain = $m.Matches[0].Groups[1].Value.Trim() }
    }
}
if (-not $Domain) {
    Write-Host "No domain configured." -ForegroundColor Red
    Write-Host "  Set fam.static-domain in application-local.yml, or pass -Domain <host>."
    exit 1
}

function Step($n, $text) { Write-Host "`n[$n] $text" -ForegroundColor Yellow }
function Ok($text)       { Write-Host "    OK  $text" -ForegroundColor Green }
function Bad($text)      { Write-Host "    !!  $text" -ForegroundColor Red }

Write-Host ""
Write-Host "  Heimdall - starting up" -ForegroundColor Cyan
Write-Host "  ---------------------" -ForegroundColor Cyan

# ------------------------------------------------------------------ Docker --
Step 1 "Docker and Redis"
try {
    docker info 2>&1 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "not responding" }
    Ok "Docker is running"
} catch {
    Bad "Docker Desktop is not running."
    Write-Host "        Start Docker Desktop from the Start menu, wait for the whale"
    Write-Host "        icon to stop animating, then run this again."
    exit 1
}

$redis = docker ps --filter 'name=redis' --format '{{.Names}}'
if (-not $redis) {
    # Start the existing container rather than creating one: a new container
    # would have an empty volume, and the registered authenticators live in
    # the old one.
    docker start redis 2>&1 | Out-Null
    Start-Sleep -Seconds 2
    $redis = docker ps --filter 'name=redis' --format '{{.Names}}'
}
if ($redis) {
    $keys = docker exec redis redis-cli --scan --pattern 'durable:pubkey:*'
    Ok "Redis up. Registered devices: $(if ($keys) { ($keys | Measure-Object).Count } else { 0 })"
} else {
    Bad "Redis did not start. Try:  docker start redis"
    exit 1
}

# ------------------------------------------------------------- application --
Step 2 "Application (delivery $Delivery)"
$listening = netstat -ano | Select-String ':8080' | Select-String 'LISTENING'
if ($listening) {
    $cfg = Invoke-RestMethod 'http://localhost:8080/txn/config' -TimeoutSec 5
    if ($cfg.otpDelivery -ne $Delivery) {
        Write-Host "    restarting - currently $($cfg.otpDelivery), wanted $Delivery"
        $ids = $listening | ForEach-Object { $_.ToString().Trim().Split()[-1] } | Sort-Object -Unique
        foreach ($id in $ids) {
            $ci = Get-CimInstance Win32_Process -Filter "ProcessId=$id" -ErrorAction SilentlyContinue
            Stop-Process -Id $id -Force -Confirm:$false -ErrorAction SilentlyContinue
            if ($ci -and $ci.ParentProcessId) {
                Stop-Process -Id $ci.ParentProcessId -Force -Confirm:$false -ErrorAction SilentlyContinue
            }
        }
        Start-Sleep -Seconds 2
        $listening = $null
    } else {
        Ok "Already running, delivery $($cfg.otpDelivery)"
    }
}

if (-not $listening) {
    $runArgs = @('-q','-o','spring-boot:run','-Dspring-boot.run.profiles=local')
    if ($Delivery -eq 'NONE') { $runArgs += '-Dspring-boot.run.arguments=--fam.otp-delivery=NONE' }
    $log = Join-Path $env:TEMP 'heimdall-demo.log'
    Start-Process -FilePath 'mvn.cmd' -ArgumentList $runArgs -WorkingDirectory $root `
        -RedirectStandardOutput $log -RedirectStandardError "$log.err" -WindowStyle Hidden

    Write-Host "    starting (this takes about 20 seconds)..."
    $up = $false
    for ($i = 0; $i -lt 30 -and -not $up; $i++) {
        try { $cfg = Invoke-RestMethod 'http://localhost:8080/txn/config' -TimeoutSec 4; $up = $true }
        catch { Start-Sleep -Seconds 3 }
    }
    if ($up) { Ok "Started, delivery $($cfg.otpDelivery)" }
    else { Bad "Did not start. Check $log"; exit 1 }
}

# ------------------------------------------------------------------- ngrok --
Step 3 "ngrok tunnel"
if (Get-Process ngrok -ErrorAction SilentlyContinue) {
    Ok "Already running"
} else {
    # --url pins the static domain. It must NOT change: it is the WebAuthn RP
    # ID and the origin-bound OTP suffix, so a different domain silently
    # invalidates every registered device.
    Start-Process -FilePath 'ngrok' -ArgumentList 'http', "--url=$Domain", '8080' -WindowStyle Minimized
    Start-Sleep -Seconds 5
    if (Get-Process ngrok -ErrorAction SilentlyContinue) { Ok "Started" }
    else { Bad "ngrok did not start. Run manually:  ngrok http --url=$Domain 8080"; exit 1 }
}

# ------------------------------------------------------------------ verify --
Step 4 "End-to-end check"
try {
    $r = Invoke-WebRequest "https://$Domain/" -TimeoutSec 20 -UseBasicParsing `
            -Headers @{'ngrok-skip-browser-warning'='1'}
    Ok "https://$Domain answered HTTP $($r.StatusCode)"
} catch {
    Bad "The public URL did not answer: $($_.Exception.Message)"
    Write-Host "        The tunnel can take a few seconds. Try the URL in a browser."
}

$budgetKey = docker exec redis redis-cli --scan --pattern 'ephemeral:otp:budget:*' | Select-Object -First 1
$used = if ($budgetKey) { docker exec redis redis-cli HGET $budgetKey sent } else { '0' }

Write-Host ""
Write-Host "  Ready" -ForegroundColor Cyan
Write-Host "  -----" -ForegroundColor Cyan
Write-Host "    checkout    https://$Domain"
Write-Host "    enrolment   https://$Domain/enroll.html"
Write-Host "    emails used today: $used of 25"
Write-Host ""
