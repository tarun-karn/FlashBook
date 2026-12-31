package com.flashbook.catalog;

import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import static com.flashbook.catalog.CatalogDtos.*;

@RestController
@Profile("demo")
@RequestMapping("/api/v1/events")
class EventController {
    private final CatalogQueries read;

    EventController(CatalogQueries read) {
        this.read = read;
    }

    @GetMapping
    Page<EventView> list(@RequestParam(required=false) String city,
                         @RequestParam(required=false) Instant from,
                         @RequestParam(required=false) Instant until,
                         @RequestParam(defaultValue="0") int page, @RequestParam(defaultValue="20") int size) {
        return read.events(true, null, city, from, until, new Window(page, size));
    }

    @GetMapping("/{id}")
    EventView get(@PathVariable long id) {
        return read.event(id, true);
    }

    @GetMapping("/{id}/seats")
    Page<SeatOffer> seats(@PathVariable long id, @RequestParam(required=false) String section,
                          @RequestParam(defaultValue="false") boolean availableOnly,
                          @RequestParam(defaultValue="0") int page, @RequestParam(defaultValue="20") int size) {
        return read.offers(id, section, availableOnly, new Window(page, size));
    }
}
