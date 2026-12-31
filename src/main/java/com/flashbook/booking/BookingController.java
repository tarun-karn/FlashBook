package com.flashbook.booking;

import jakarta.validation.Valid;
import com.flashbook.shared.ApiException;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.security.Principal;
import static com.flashbook.booking.BookingDtos.*;

@RestController
@Profile("demo")
@RequestMapping("/api/v1/bookings")
public class BookingController {
    private final BookingService service;
    private final BookingQueries queries;

    BookingController(BookingService service, BookingQueries queries) {
        this.service = service;
        this.queries = queries;
    }

    @PostMapping
    ResponseEntity<Booking> hold(Principal principal,
                                 @RequestHeader(value="Idempotency-Key", required=false) String key,
                                 @RequestBody @Valid Hold input) {
        Booking result = service.hold(Long.parseLong(principal.getName()), key, input);
        return ResponseEntity.created(URI.create("/api/v1/bookings/" + result.bookingId())).body(result);
    }

    @GetMapping("/{id}")
    Booking get(Principal principal, @PathVariable long id) {
        return queries.find(Long.parseLong(principal.getName()), id);
    }

    @GetMapping
    History list(Principal principal, @RequestParam(defaultValue="0") int page,
                 @RequestParam(defaultValue="20") int size) {
        return queries.history(Long.parseLong(principal.getName()), page, size);
    }

    @PostMapping("/{id}/cancellations")
    Booking cancel(Principal principal, @PathVariable long id,
                   @RequestHeader(value="Idempotency-Key", required=false) String key,
                   @RequestBody(required=false) byte[] body) {
        if (body != null && body.length > 0) throw ApiException.invalid("Cancellation requires no request body.");
        return service.cancel(Long.parseLong(principal.getName()), key, id);
    }
}
