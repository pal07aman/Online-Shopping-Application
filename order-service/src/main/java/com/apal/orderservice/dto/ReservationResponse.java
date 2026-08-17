package com.apal.orderservice.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** Mirrors inventory-service's reservation outcome. */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class ReservationResponse {
    private boolean success;
    private List<String> unavailableSkuCodes;
}
