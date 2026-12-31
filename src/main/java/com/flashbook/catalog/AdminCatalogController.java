package com.flashbook.catalog;

import jakarta.validation.Valid;
import com.flashbook.shared.ApiException;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.security.Principal;
import static com.flashbook.catalog.CatalogDtos.*;

@RestController
@Profile("demo")
@RequestMapping("/api/v1/admin")
class AdminCatalogController {
    private final CatalogService service;
    private final CatalogQueries read;

    AdminCatalogController(CatalogService service, CatalogQueries read) {
        this.service = service;
        this.read = read;
    }

    @GetMapping("/halls")
    Page<Hall> halls(@RequestParam(defaultValue="0") int page, @RequestParam(defaultValue="20") int size) {
        return read.halls(new Window(page, size));
    }

    @GetMapping("/halls/{id}/seats")
    Page<PhysicalSeat> seats(@PathVariable long id, @RequestParam(defaultValue="0") int page,
                             @RequestParam(defaultValue="20") int size) {
        return read.seats(id, new Window(page, size));
    }

    @PutMapping("/seats/{id}/condition")
    PhysicalSeat condition(@PathVariable long id, @RequestBody @Valid SeatCondition input) {
        return service.condition(id, input.status());
    }

    @GetMapping("/seat-reviews")
    Page<ReviewItem> reviews(@RequestParam(defaultValue="0") int page, @RequestParam(defaultValue="20") int size) {
        return read.reviews(new Window(page, size));
    }

    @GetMapping("/events")
    Page<EventView> list(@RequestParam(required=false) Status status, @RequestParam(defaultValue="0") int page,
                         @RequestParam(defaultValue="20") int size) {
        return read.events(false, status, null, null, null, new Window(page, size));
    }

    @PostMapping("/events")
    ResponseEntity<EventView> create(@RequestBody @Valid Draft input, Principal principal) {
        var event = service.create(input, Long.parseLong(principal.getName()));
        return ResponseEntity.created(URI.create("/api/v1/admin/events/" + event.eventId())).body(event);
    }

    @GetMapping("/events/{id}")
    EventView get(@PathVariable long id) {
        return read.event(id, false);
    }

    @PutMapping("/events/{id}")
    EventView edit(@PathVariable long id, @RequestBody @Valid Draft input) {
        return service.edit(id, input);
    }

    @GetMapping("/events/{id}/inventory")
    Inventory inventory(@PathVariable long id) {
        return read.inventory(id);
    }

    @PutMapping("/events/{id}/inventory")
    Inventory inventory(@PathVariable long id, @RequestBody @Valid Inventory input) {
        return service.replaceInventory(id, input);
    }

    @PutMapping("/events/{id}/publication")
    EventView publish(@PathVariable long id, @RequestBody(required=false) byte[] body) {
        if (body != null && body.length > 0) throw ApiException.invalid("Publication requires no request body.");
        return service.publish(id);
    }

    @PutMapping("/events/{id}/cancellation")
    EventView cancel(@PathVariable long id, @RequestBody(required=false) byte[] body) {
        if (body != null && body.length > 0) throw ApiException.invalid("Cancellation requires no request body.");
        return service.cancel(id);
    }
}
