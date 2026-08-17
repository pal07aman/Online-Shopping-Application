package com.apal.orderservice.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** Mirrors inventory-service's reservation request, including the idempotency key. */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class ReservationRequest {
    private String reservationKey;
    private List<ReservationItem> items;
}
