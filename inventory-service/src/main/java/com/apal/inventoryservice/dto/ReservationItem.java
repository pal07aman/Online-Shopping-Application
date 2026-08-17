package com.apal.inventoryservice.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** A single "reserve this many of this SKU" line in a reservation request. */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class ReservationItem {
    private String skuCode;
    private Integer quantity;
}
