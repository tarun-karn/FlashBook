package com.flashbook.catalog;

import com.flashbook.shared.ApiException;
import jakarta.persistence.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static com.flashbook.catalog.CatalogDtos.*;

@Entity
@Table(name = "events")
class Event {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private long hallId;
    private long createdBy;
    private String name;
    private String description;
    private Instant salesOpenAt;
    private Instant salesCloseAt;
    private Instant startsAt;
    private Instant endsAt;
    @Enumerated(EnumType.STRING)
    private Status status = Status.DRAFT;

    protected Event() {}

    Event(Draft input, long adminId) {
        createdBy = adminId;
        edit(input);
    }

    long id() { return id; }
    long hallId() { return hallId; }
    Status status() { return status; }

    void requireDraft() {
        if (status != Status.DRAFT) throw ApiException.conflict("Only drafts can be edited.");
    }

    void edit(Draft input) {
        requireDraft();
        // PostgreSQL stores timestamps at microsecond precision.
        salesOpenAt = input.salesOpenAt().truncatedTo(ChronoUnit.MICROS);
        salesCloseAt = input.salesCloseAt().truncatedTo(ChronoUnit.MICROS);
        startsAt = input.startsAt().truncatedTo(ChronoUnit.MICROS);
        endsAt = input.endsAt().truncatedTo(ChronoUnit.MICROS);
        if (!salesOpenAt.isBefore(salesCloseAt) || salesCloseAt.isAfter(startsAt) || !startsAt.isBefore(endsAt)) {
            throw new ApiException(400, "INVALID_SCHEDULE", "Expected sales open < close <= start < end.");
        }
        hallId = input.hallId();
        name = input.name().strip();
        description = input.description();
    }

    void publish(Instant now) {
        requireDraft();
        if (!now.isBefore(salesCloseAt)) throw ApiException.conflict("Sales have already closed.");
        status = Status.PUBLISHED;
    }

    void cancel(Instant now) {
        if (status != Status.PUBLISHED || !now.isBefore(startsAt)) {
            throw ApiException.conflict("Only upcoming published events can be cancelled.");
        }
        status = Status.CANCELLED;
    }
}
