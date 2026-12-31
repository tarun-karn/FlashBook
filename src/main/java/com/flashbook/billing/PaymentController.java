package com.flashbook.billing;

import com.flashbook.booking.BookingDtos.Payment;
import com.flashbook.shared.ApiException;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.security.Principal;

@RestController
@Profile("demo")
@RequestMapping("/api/v1/bookings")
class PaymentController {
    private final PaymentService payments;

    PaymentController(PaymentService payments) { this.payments = payments; }

    @PostMapping("/{id}/payments")
    ResponseEntity<Payment> submit(Principal principal, @PathVariable long id,
                                   @RequestHeader(value="Idempotency-Key", required=false) String key,
                                   @RequestBody(required=false) byte[] body) {
        if (body != null && body.length > 0) throw ApiException.invalid("Payment requires no request body.");
        var receipt = payments.accept(Long.parseLong(principal.getName()), id, key);
        return ResponseEntity.accepted().location(URI.create("/api/v1/bookings/" + id)).body(receipt);
    }
}
