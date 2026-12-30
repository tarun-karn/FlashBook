# Development only. One simulated charge and optional full cancellation.
param([int]$Port=8080, [switch]$Cancel)

$ErrorActionPreference='Stop'
. (Join-Path $PSScriptRoot 'demo-login.ps1')
$customer = Get-FlashBookHeaders $Port customer
$base = "http://127.0.0.1:$Port/api/v1"
$events = Invoke-RestMethod -Uri "$base/events?city=Delhi&size=100" -Headers $customer
$show = $events.items | Where-Object { $_.name -eq 'FlashBook Live' -and $_.salesOpen } | Select-Object -First 1
if (!$show) { throw 'Run api/catalog-demo.ps1 to publish the demo event first.' }
$offers = Invoke-RestMethod -Uri "$base/events/$($show.eventId)/seats?availableOnly=true" -Headers $customer
if (!$offers.items.Count) { throw 'No available demo seats.' }
$hold = $customer.Clone()
$hold['Idempotency-Key'] = [Guid]::NewGuid().ToString()
$payload = @{eventId=$show.eventId;seatIds=@($offers.items[0].seatId)} | ConvertTo-Json
$booking = Invoke-RestMethod -Uri "$base/bookings" -Headers $hold -Method Post -ContentType application/json -Body $payload
$url = "$base/bookings/$($booking.bookingId)"
Write-Output "Booking $($booking.bookingId) | $($booking.status) | $($booking.totalPaise) paise"
$pay = $customer.Clone()
$pay['Idempotency-Key'] = [Guid]::NewGuid().ToString()
$payment = Invoke-RestMethod -Uri "$url/payments" -Headers $pay -Method Post
$retry = Invoke-RestMethod -Uri "$url/payments" -Headers $pay -Method Post
if ($payment.paymentId -ne $retry.paymentId) {throw 'The retry returned another attempt.'}
Write-Output "Simulated payment $($payment.paymentId) | $($payment.status) | same ID on retry"
for ($i=0; $i -lt 30; $i++) {
    Start-Sleep -Milliseconds 500
    $state = Invoke-RestMethod -Uri $url -Headers $customer
    if ($state.status -ne 'HELD') {break}
}
if ($state.status -ne 'CONFIRMED' -or $state.payments.Count -ne 1) {throw "Check booking $url before retrying."}
Write-Output "Booking $($state.bookingId) | $($state.status) | payment $($state.payments[0].status)"
if ($Cancel) {
    $cancelHeaders = $customer.Clone()
    $cancelHeaders['Idempotency-Key'] = [Guid]::NewGuid().ToString()
    $null = Invoke-RestMethod -Uri "$url/cancellations" -Method Post -Headers $cancelHeaders
    for ($i=0; $i -lt 30; $i++) {
        Start-Sleep -Milliseconds 500
        $state = Invoke-RestMethod -Uri $url -Headers $customer
        if ($state.refunds[0].status -eq 'SUCCEEDED') {break}
    }
    if ($state.status -ne 'CANCELLED' -or $state.refunds.Count -ne 1 -or $state.refunds[0].status -ne 'SUCCEEDED') {
        throw "Check refund status on $url."
    }
    Write-Output "Booking $($state.bookingId) | $($state.status) | refund $($state.refunds[0].status)"
}
