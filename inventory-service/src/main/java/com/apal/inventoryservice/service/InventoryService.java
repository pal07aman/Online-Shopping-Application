package com.apal.inventoryservice.service;

import com.apal.inventoryservice.dto.InventoryResponse;
import com.apal.inventoryservice.dto.ReservationItem;
import com.apal.inventoryservice.dto.ReservationResponse;
import com.apal.inventoryservice.model.Inventory;
import com.apal.inventoryservice.repository.InventoryRepository;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class InventoryService {

    private final InventoryRepository inventoryRepository;

    @Transactional(readOnly = true)
    @SneakyThrows
    public List<InventoryResponse> isInStock(@RequestParam List<String> skuCode) {

        log.info("Wait Started");
        // Artificial latency, kept only on this read-only endpoint so the
        // circuit-breaker / time-limiter behaviour is observable in a demo.
        // The order path uses reserve() below, which has no such delay.
        Thread.sleep(1000);
        log.info("Wait Ended");

        // List of Inventory objects to a different Type
        // Mapping the inventory object to inventoryResponse object as we only need this info
        return inventoryRepository.findBySkuCodeIn(skuCode).stream()
                .map(inventory ->
                        InventoryResponse.builder()
                                .skuCode(inventory.getSkuCode())
                                // quantity is a nullable column, so null-guard before unboxing
                                .isInStock(inventory.getQuantity() != null && inventory.getQuantity() > 0)
                                .build()
                ).toList();
    }

    /**
     * Atomically checks and decrements stock for every requested line.
     *
     * <p>All-or-nothing: if any line cannot be satisfied, nothing is decremented
     * and the unsatisfiable SKUs are returned. Rows are locked with
     * {@code SELECT ... FOR UPDATE} and always in a deterministic (sorted) order,
     * so two concurrent reservations touching overlapping SKUs cannot deadlock.
     */
    @Transactional
    public ReservationResponse reserve(List<ReservationItem> items) {
        // Collapse duplicate lines for the same SKU so "2 + 3" is checked as 5.
        Map<String, Integer> requested = new LinkedHashMap<>();
        for (ReservationItem item : items) {
            int quantity = item.getQuantity() == null ? 0 : item.getQuantity();
            requested.merge(item.getSkuCode(), quantity, Integer::sum);
        }

        List<String> skuCodes = requested.keySet().stream()
                .sorted(Comparator.naturalOrder())
                .toList();

        Map<String, Inventory> bySkuCode = inventoryRepository.findBySkuCodeInForUpdate(skuCodes)
                .stream()
                .collect(Collectors.toMap(Inventory::getSkuCode, Function.identity(), (a, b) -> a));

        List<String> unavailable = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : requested.entrySet()) {
            Inventory inventory = bySkuCode.get(entry.getKey());
            if (inventory == null
                    || inventory.getQuantity() == null
                    || inventory.getQuantity() < entry.getValue()) {
                unavailable.add(entry.getKey());
            }
        }

        if (!unavailable.isEmpty()) {
            log.info("Reservation rejected, insufficient stock for {}", unavailable);
            return ReservationResponse.builder()
                    .success(false)
                    .unavailableSkuCodes(unavailable)
                    .build();
        }

        // Dirty checking flushes these updates when the transaction commits.
        requested.forEach((skuCode, quantity) -> {
            Inventory inventory = bySkuCode.get(skuCode);
            inventory.setQuantity(inventory.getQuantity() - quantity);
        });

        log.info("Reserved {}", requested);
        return ReservationResponse.builder()
                .success(true)
                .unavailableSkuCodes(List.of())
                .build();
    }

    /**
     * Compensating action for {@link #reserve}: returns stock that was reserved for
     * an order that subsequently failed. Unknown SKUs are ignored — releasing
     * something that was never reserved is a no-op rather than an error, which
     * keeps the caller's failure path simple.
     */
    @Transactional
    public void release(List<ReservationItem> items) {
        Map<String, Integer> toRelease = new LinkedHashMap<>();
        for (ReservationItem item : items) {
            int quantity = item.getQuantity() == null ? 0 : item.getQuantity();
            toRelease.merge(item.getSkuCode(), quantity, Integer::sum);
        }

        List<String> skuCodes = toRelease.keySet().stream()
                .sorted(Comparator.naturalOrder())
                .toList();

        for (Inventory inventory : inventoryRepository.findBySkuCodeInForUpdate(skuCodes)) {
            Integer quantity = toRelease.get(inventory.getSkuCode());
            if (quantity != null && inventory.getQuantity() != null) {
                inventory.setQuantity(inventory.getQuantity() + quantity);
            }
        }
        log.info("Released {}", toRelease);
    }
}
