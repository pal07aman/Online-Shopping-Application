package com.apal.inventoryservice.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * A reservation attempt.
 *
 * <p>{@code reservationKey} is the idempotency key. Repeating a request with the
 * same key returns the original outcome without touching stock again, which is
 * what makes the caller's retry policy safe.
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class ReservationRequest {
    private String reservationKey;
    private List<ReservationItem> items;
}
