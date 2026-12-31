package com.flashbook.catalog;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.flashbook.shared.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;

public final class CatalogDtos {
    private CatalogDtos() {}

    public enum Status { DRAFT, PUBLISHED, CANCELLED }
    public enum Condition { ACTIVE, UNDER_MAINTENANCE, RETIRED }

    public record Draft(@Positive long hallId, @NotBlank @Size(max=160) String name,
                        @Size(min=1, max=2000) String description,
                        @NotNull Instant salesOpenAt, @NotNull Instant salesCloseAt,
                        @NotNull Instant startsAt, @NotNull Instant endsAt) {}
    public record Category(@NotBlank @Size(max=80) String name, @Positive long pricePaise,
                           @NotEmpty List<@NotNull @Positive Long> seatIds) {}
    public record Inventory(@NotNull List<@NotNull @Valid Category> categories) {}
    public record SeatCondition(@NotNull Condition status) {}
    public record Hall(long venueId, String venueName, long hallId, String hallName, String city, String timezone) {}
    public record PhysicalSeat(long seatId, String section, String row, int number, String type,
                               long hallId, String status) {}
    public record SeatOffer(long seatId, String section, String row, int number, String type,
                            String category, long pricePaise, boolean available) {}
    public record ReviewItem(long bookingId, long eventId, long seatId, String condition) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EventView(long eventId, long hallId, String name, String description,
                            Instant salesOpenAt, Instant salesCloseAt, Instant startsAt, Instant endsAt,
                            Status status, String venueName, String hallName, String city, String timezone,
                            boolean salesOpen) {}

    public record Page<T>(List<T> items, int page, int size, boolean hasNext) {}

    public record Window(int page, int size) {
        public Window {
            if (page < 0 || size < 1 || size > 100) {
                throw ApiException.invalid("Page must be nonnegative and size must be 1 to 100.");
            }
        }

        long offset() { return (long) page * size; }

        <T> Page<T> slice(List<T> rows) {
            return new Page<>(rows.subList(0, Math.min(size, rows.size())), page, size, rows.size() > size);
        }
    }
}
