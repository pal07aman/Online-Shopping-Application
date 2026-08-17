package com.apal.orderservice.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Mirrors inventory-service's reservation line. */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class ReservationItem {
    private String skuCode;
    private Integer quantity;
}
