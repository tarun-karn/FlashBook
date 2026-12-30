# Run after catalog-demo.ps1 with the demo server running. Uses the local customer.
param([int]$Port = 8080)

$ErrorActionPreference = 'Stop'
$base = "http://127.0.0.1:$Port/api/v1"
$config = Get-Content -LiteralPath (Join-Path $PSScriptRoot '..\.env') | ConvertFrom-StringData
if (!$config.DEMO_CUSTOMER_TOKEN) { throw 'Set DEMO_CUSTOMER_TOKEN in .env first.' }
$customer = @{Authorization="Bearer $($config.DEMO_CUSTOMER_TOKEN)"}
$events = Invoke-RestMethod -Uri "$base/events?city=Delhi&size=100" -Headers $customer
$show = $events.items | Where-Object { $_.name -eq 'FlashBook Live' -and $_.salesOpen } | Select-Object -First 1
if (!$show) { throw 'No open FlashBook Live event. Run api/catalog-demo.ps1 first.' }
$offers = Invoke-RestMethod -Uri "$base/events/$($show.eventId)/seats?availableOnly=true" -Headers $customer
if (!$offers.items.Count) { throw 'All seats are taken. Wait until an existing hold expires.' }

$seat = $offers.items[0].seatId
$payload = @{eventId=$show.eventId;seatIds=@($seat)} | ConvertTo-Json
$headers = $customer.Clone()
$headers['Idempotency-Key'] = [Guid]::NewGuid().ToString()
$submit = @{Uri="$base/bookings";Method='Post';ContentType='application/json';Headers=$headers;Body=$payload}
$first = Invoke-RestMethod @submit
$retry = Invoke-RestMethod @submit
if ($first.bookingId -ne $retry.bookingId -or $first.expiresAt -ne $retry.expiresAt) {
    throw 'Retry changed the reservation.'
}
Write-Output "Original and retry both returned booking $($first.bookingId)"
$current = Invoke-RestMethod -Uri "$base/bookings/$($first.bookingId)" -Headers $customer
$current | Select-Object bookingId, status, totalPaise, createdAt, expiresAt
$current.lines | Format-Table seatId,label,pricePaise
