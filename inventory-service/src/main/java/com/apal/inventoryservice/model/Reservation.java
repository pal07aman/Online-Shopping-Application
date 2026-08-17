package com.apal.inventoryservice.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Record of a reservation that has already been applied, keyed by the caller's
 * idempotency key.
 *
 * <p>This is what makes {@code /api/inventory/reserve} safe to retry. The unique
 * constraint on {@code reservationKey} is the actual guarantee: two concurrent
 * replays of the same key race to insert, exactly one wins, and the loser reads
 * back the winner's stored outcome instead of decrementing a second time.
 */
@Entity
@Table(
        name = "t_reservation",
        uniqueConstraints = @UniqueConstraint(name = "uk_reservation_key", columnNames = "reservationKey")
)
@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
public class Reservation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String reservationKey;

    /** Outcome of the original attempt, replayed verbatim to any retry. */
    @Column(nullable = false)
    private boolean successful;

    /** Comma-separated SKUs that could not be satisfied; empty when successful. */
    @Column(length = 2000)
    private String unavailableSkuCodes;

    /** What was actually taken, so {@code /release} can put back the right amounts. */
    @Column(length = 2000)
    private String reservedItems;

    @Column(nullable = false)
    private Instant createdAt;
}
