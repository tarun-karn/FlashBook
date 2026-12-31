# Local demo only. Return headers to the calling script, without logging credentials.
function Get-FlashBookHeaders {
    param([int]$Port, [ValidateSet('admin','customer')][string]$Role)
    $settings = Get-Content -LiteralPath (Join-Path $PSScriptRoot '..\.env') -Raw | ConvertFrom-StringData
    $password = $settings["DEMO_$($Role.ToUpperInvariant())_PASSWORD"]
    if (!$password) { throw "Set the $Role demo password in .env first." }
    $payload = @{email="$Role@flashbook.invalid"; password=$password} | ConvertTo-Json
    $session = Invoke-RestMethod -Uri "http://127.0.0.1:$Port/api/v1/auth/login" -Method Post -ContentType application/json -Body $payload -MaximumRedirection 0
    if (!$session.accessToken) { throw 'Login failed.' }
    return @{Authorization="Bearer $($session.accessToken)"}
}
