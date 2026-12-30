# Run from the project root against a local demo server. Never print bearer tokens.
param([int]$Port = 8080)

$ErrorActionPreference = 'Stop'
$base = "http://127.0.0.1:$Port/api/v1"
$local = Get-Content -LiteralPath (Join-Path $PSScriptRoot '..\.env') | ConvertFrom-StringData
if (!$local.DEMO_ADMIN_TOKEN -or !$local.DEMO_CUSTOMER_TOKEN) {
    throw 'Set DEMO_ADMIN_TOKEN and DEMO_CUSTOMER_TOKEN in .env before starting the demo.'
}
$admin = @{Authorization = "Bearer $($local.DEMO_ADMIN_TOKEN)"}
$customer = @{Authorization = "Bearer $($local.DEMO_CUSTOMER_TOKEN)"}

$halls = Invoke-RestMethod -Uri "$base/admin/halls?size=100" -Headers $admin
$hall = $halls.items | Where-Object { $_.venueName -eq 'FlashBook Demo' } | Select-Object -First 1
if (!$hall) { throw 'Start the service using the demo profile.' }
$seats = Invoke-RestMethod -Uri "$base/admin/halls/$($hall.hallId)/seats" -Headers $admin
$ids = @($seats.items | Where-Object status -eq 'ACTIVE' | Select-Object -First 3 -ExpandProperty seatId)
if ($ids.Count -lt 3) { throw 'Need three active seats in the demo hall.' }

# Reuse the existing demo on subsequent runs.
$name = 'FlashBook Live'
$events = Invoke-RestMethod -Uri "$base/events?city=Delhi&size=100" -Headers $customer
$event = $events.items | Where-Object { $_.name -eq $name -and $_.hallId -eq $hall.hallId } | Select-Object -First 1
if (!$event) {
    $now = [DateTime]::UtcNow
    $body = @{
        hallId = $hall.hallId
        name = $name
        salesOpenAt = $now.AddMinutes(-1).ToString('o')
        salesCloseAt = $now.AddDays(6).ToString('o')
        startsAt = $now.AddDays(7).ToString('o')
        endsAt = $now.AddDays(7).AddHours(2).ToString('o')
    } | ConvertTo-Json
    $draft = Invoke-RestMethod -Method Post -Uri "$base/admin/events" -Headers $admin -ContentType application/json -Body $body
    Write-Output "Created draft $($draft.eventId)"
    $inventory = @{categories = @(
        @{name='Gold';pricePaise=50000;seatIds=@($ids[0],$ids[1])}
        @{name='Silver';pricePaise=30000;seatIds=@($ids[2])}
    )} | ConvertTo-Json -Depth 5
    $uri = "$base/admin/events/$($draft.eventId)"
    Invoke-RestMethod -Method Put -Uri "$uri/inventory" -Headers $admin -ContentType application/json -Body $inventory | Out-Null
    $event = Invoke-RestMethod -Method Put -Uri "$uri/publication" -Headers $admin
}
Write-Output "Event $($event.eventId) | $($event.name) | $($event.status)"
$offers = Invoke-RestMethod -Uri "$base/events/$($event.eventId)/seats" -Headers $customer
$offers.items | Format-Table seatId, row, number, category, pricePaise, available
