#requires -Version 7.0
# Run from the repository root against the local Compose demo.
param([ValidateRange(1,65535)][int]$Port = 8081)
$ErrorActionPreference = 'Stop'
$base = "http://127.0.0.1:$Port"
function Read-ProblemBody($response) {
    # Some PowerShell versions treat application/problem+json as binary.
    $content = $response.Content
    if ($content -is [byte[]]) { $content = [Text.Encoding]::UTF8.GetString($content) }
    return ($content | ConvertFrom-Json)
}
foreach ($probe in 'liveness','readiness') {
    $health = Invoke-RestMethod "$base/actuator/health/$probe" -TimeoutSec 10
    if ($health.status -ne 'UP') { throw "$probe failed" }
}
$marker = "smoke-$([guid]::NewGuid())"
$denied = Invoke-WebRequest "$base/api/v1/events?marker=$marker" -SkipHttpErrorCheck -TimeoutSec 10
$trace = (Read-ProblemBody $denied).traceId
if ($denied.StatusCode -ne 401 -or !$trace -or $trace -ne $denied.Headers['X-Trace-Id'][0]) {
    throw 'Missing or inconsistent security trace'
}

$body = @{email='invalid@example.invalid';password=$marker} | ConvertTo-Json
$failed = Invoke-WebRequest "$base/api/v1/auth/login" -Method Post -ContentType application/json -Body $body -SkipHttpErrorCheck -TimeoutSec 10
$problem = Read-ProblemBody $failed
if ($failed.StatusCode -ne 401 -or $problem.code -ne 'INVALID_CREDENTIALS' -or
    !$problem.traceId -or $problem.traceId -eq $trace -or $problem.traceId -ne $failed.Headers['X-Trace-Id'][0]) {
    throw 'Missing or inconsistent API error trace'
}

if ($env:DEMO_CUSTOMER_PASSWORD) {
    $login = @{email='customer@flashbook.invalid';password=$env:DEMO_CUSTOMER_PASSWORD} | ConvertTo-Json
    $session = Invoke-RestMethod "$base/api/v1/auth/login" -Method Post -ContentType application/json -Body $login -TimeoutSec 10
    $headers = @{ Authorization = "Bearer $($session.accessToken)" }
} else {
    . (Join-Path $PSScriptRoot 'demo-login.ps1')
    $headers = Get-FlashBookHeaders $Port customer
}
$ok = Invoke-WebRequest "$base/api/v1/events" -Headers $headers -TimeoutSec 10
if ($ok.StatusCode -ne 200) { throw 'Authenticated catalog read failed' }

$logs = docker compose --profile app logs --no-log-prefix --no-color --tail 150 app
if ($LASTEXITCODE -ne 0) { throw 'Cannot read app logs' }
$token = $headers.Authorization.Substring(7)
if (($logs -match [regex]::Escape($marker)) -or ($logs -match [regex]::Escape($token))) {
    throw 'Sensitive request data found in app logs'
}
$lines = @($logs | Where-Object { $_.Contains($problem.traceId) })
if ($lines.Count -ne 1) { throw 'Expected one access log per API request' }
$entry = $lines[0] | ConvertFrom-Json
if ($entry.message -ne 'http_request' -or $entry.route -ne '/api/v1/auth/login' -or
    $entry.status -ne 401 -or $entry.method -ne 'POST' -or $null -eq $entry.durationMs) {
    throw 'Structured access log fields missing'
}
Write-Output 'PASS probes, login, catalog, error traces and structured log checks'
