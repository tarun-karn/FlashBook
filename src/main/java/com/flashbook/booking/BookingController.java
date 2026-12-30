package com.flashbook.booking;

import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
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
    ResponseEntity<Booking> hold(@RequestAttribute long customerId,
                                 @RequestHeader(value="Idempotency-Key", required=false) String key,
                                 @RequestBody @Valid Hold input) {
        Booking result = service.hold(customerId, key, input);
        return ResponseEntity.created(URI.create("/api/v1/bookings/" + result.bookingId())).body(result);
    }

    @GetMapping("/{id}")
    Booking get(@RequestAttribute long customerId, @PathVariable long id) {
        return queries.find(customerId, id);
    }

    @GetMapping
    History list(@RequestAttribute long customerId, @RequestParam(defaultValue="0") int page,
                 @RequestParam(defaultValue="20") int size) {
        return queries.history(customerId, page, size);
    }

    @PostMapping("/{id}/cancellations")
    Booking cancel(@RequestAttribute long customerId, @PathVariable long id,
                   @RequestHeader(value="Idempotency-Key", required=false) String key) {
        return service.cancel(customerId, key, id);
    }
}
