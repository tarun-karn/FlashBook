package com.flashbook.booking;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.time.Instant;
import java.util.List;

public final class BookingDtos {
    private BookingDtos() {}

    public record Hold(@Positive long eventId, @NotEmpty List<@NotNull @Positive Long> seatIds) {}
    public record TicketLine(long seatId, String label, long pricePaise) {}
    public record Payment(long paymentId, long bookingId, String status, long amountPaise, Instant createdAt) {}
    public record Refund(long refundId, long paymentId, String status, long amountPaise, String reason, Instant createdAt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Booking(long bookingId, long eventId, String status, long totalPaise,
                          Instant createdAt, Instant expiresAt, Instant confirmedAt, Instant closedAt,
                          List<TicketLine> lines, List<Payment> payments, List<Refund> refunds) {}
    public record History(List<Booking> items, int page, int size, boolean hasNext) {}
}
