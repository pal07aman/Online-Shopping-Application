package com.apal.inventoryservice.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Outcome of a reservation attempt. When {@code success} is false nothing was
 * decremented — reservations are all-or-nothing — and {@code unavailableSkuCodes}
 * says which lines could not be satisfied.
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class ReservationResponse {
    private boolean success;
    private List<String> unavailableSkuCodes;
}
