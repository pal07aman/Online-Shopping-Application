package com.apal.inventoryservice.controller;

import com.apal.inventoryservice.dto.InventoryResponse;
import com.apal.inventoryservice.dto.ReservationItem;
import com.apal.inventoryservice.dto.ReservationResponse;
import com.apal.inventoryservice.service.InventoryService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/inventory")
@RequiredArgsConstructor
public class InventoryController {

    private final InventoryService inventoryService;

    /** Read-only stock check. Does not reserve anything. */
    @GetMapping
    @ResponseStatus(HttpStatus.OK)
    public List<InventoryResponse> isInStock(@RequestParam List<String> skuCode) {
        // List of Inventory objects to a different Type
        return inventoryService.isInStock(skuCode);
    }

    /**
     * Atomically reserves stock. Always returns 200 with a body describing the
     * outcome — a rejected reservation is a valid answer, not a transport error,
     * and keeping it out of the 4xx range stops the caller's circuit breaker from
     * treating "sold out" as a fault.
     */
    @PostMapping("/reserve")
    @ResponseStatus(HttpStatus.OK)
    public ReservationResponse reserve(@RequestBody List<ReservationItem> items) {
        return inventoryService.reserve(items);
    }

    /** Compensating action: returns previously reserved stock. */
    @PostMapping("/release")
    @ResponseStatus(HttpStatus.OK)
    public void release(@RequestBody List<ReservationItem> items) {
        inventoryService.release(items);
    }
}
