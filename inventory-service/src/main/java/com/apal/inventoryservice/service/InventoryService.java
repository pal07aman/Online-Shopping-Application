package com.apal.inventoryservice.service;

import com.apal.inventoryservice.dto.InventoryResponse;
import com.apal.inventoryservice.dto.ReservationItem;
import com.apal.inventoryservice.dto.ReservationRequest;
import com.apal.inventoryservice.dto.ReservationResponse;
import com.apal.inventoryservice.model.Inventory;
import com.apal.inventoryservice.model.Reservation;
import com.apal.inventoryservice.repository.InventoryRepository;
import com.apal.inventoryservice.repository.ReservationRepository;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class InventoryService {

    private final InventoryRepository inventoryRepository;
    private final ReservationRepository reservationRepository;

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
     *
     * <p>Idempotent when the caller supplies a {@code reservationKey}: a repeat of
     * the same key replays the original outcome instead of taking stock twice.
     */
    @Transactional
    public ReservationResponse reserve(ReservationRequest request) {
        String key = request.getReservationKey();
        List<ReservationItem> items = request.getItems() == null ? List.of() : request.getItems();

        if (key != null && !key.isBlank()) {
            Optional<Reservation> existing = reservationRepository.findByReservationKey(key);
            if (existing.isPresent()) {
                log.info("Replaying reservation {} - stock not touched again", key);
                return toResponse(existing.get());
            }
        }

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

        boolean successful = unavailable.isEmpty();
        if (successful) {
            // Dirty checking flushes these updates when the transaction commits.
            requested.forEach((skuCode, quantity) -> {
                Inventory inventory = bySkuCode.get(skuCode);
                inventory.setQuantity(inventory.getQuantity() - quantity);
            });
            log.info("Reserved {} (key={})", requested, key);
        } else {
            log.info("Reservation rejected, insufficient stock for {} (key={})", unavailable, key);
        }

        if (key != null && !key.isBlank()) {
            try {
                reservationRepository.saveAndFlush(recordOf(key, successful, unavailable, requested));
            } catch (DataIntegrityViolationException duplicateKey) {
                // Another replay of the same key committed first. Its outcome is the
                // authoritative one; ours must be abandoned rather than applied twice.
                log.info("Concurrent replay of reservation {} lost the race, deferring to it", key);
                throw new ConcurrentReplayException(key);
            }
        }

        return ReservationResponse.builder()
                .success(successful)
                .unavailableSkuCodes(successful ? List.of() : unavailable)
                .build();
    }

    /**
     * Reads back the winning outcome for a key whose insert lost the unique-constraint
     * race. Runs in its own transaction because the caller's has been rolled back.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public ReservationResponse replay(String reservationKey) {
        return reservationRepository.findByReservationKey(reservationKey)
                .map(this::toResponse)
                .orElseGet(() -> ReservationResponse.builder()
                        .success(false)
                        .unavailableSkuCodes(List.of())
                        .build());
    }

    /**
     * Compensating action for {@link #reserve}: returns stock that was reserved for
     * an order that subsequently failed. Keyed by the same reservation key, so it
     * only ever gives back what was actually taken, and only once.
     */
    @Transactional
    public void release(ReservationRequest request) {
        String key = request.getReservationKey();
        if (key == null || key.isBlank()) {
            log.warn("Release called without a reservation key; ignoring");
            return;
        }

        // Locked read: a concurrent release blocks here, and once the winner
        // commits its delete this one finds nothing and no-ops, rather than both
        // giving the stock back or failing on a vanished row.
        Optional<Reservation> record = reservationRepository.findByReservationKeyForUpdate(key);
        if (record.isEmpty() || !record.get().isSuccessful()) {
            log.info("Nothing to release for reservation {}", key);
            return;
        }

        Map<String, Integer> toRelease = parseItems(record.get().getReservedItems());
        List<String> skuCodes = toRelease.keySet().stream().sorted(Comparator.naturalOrder()).toList();

        for (Inventory inventory : inventoryRepository.findBySkuCodeInForUpdate(skuCodes)) {
            Integer quantity = toRelease.get(inventory.getSkuCode());
            if (quantity != null && inventory.getQuantity() != null) {
                inventory.setQuantity(inventory.getQuantity() + quantity);
            }
        }

        // Removing the record makes the release itself idempotent: a second call
        // finds nothing to give back.
        reservationRepository.delete(record.get());
        log.info("Released {} (key={})", toRelease, key);
    }

    private Reservation recordOf(String key, boolean successful,
                                 List<String> unavailable, Map<String, Integer> requested) {
        Reservation reservation = new Reservation();
        reservation.setReservationKey(key);
        reservation.setSuccessful(successful);
        reservation.setUnavailableSkuCodes(String.join(",", unavailable));
        reservation.setReservedItems(successful ? formatItems(requested) : "");
        reservation.setCreatedAt(Instant.now());
        return reservation;
    }

    private ReservationResponse toResponse(Reservation reservation) {
        String unavailable = reservation.getUnavailableSkuCodes();
        return ReservationResponse.builder()
                .success(reservation.isSuccessful())
                .unavailableSkuCodes(unavailable == null || unavailable.isBlank()
                        ? List.of()
                        : List.of(unavailable.split(",")))
                .build();
    }

    private String formatItems(Map<String, Integer> items) {
        return items.entrySet().stream()
                .map(e -> e.getKey() + ":" + e.getValue())
                .collect(Collectors.joining(","));
    }

    private Map<String, Integer> parseItems(String encoded) {
        Map<String, Integer> items = new LinkedHashMap<>();
        if (encoded == null || encoded.isBlank()) {
            return items;
        }
        for (String pair : encoded.split(",")) {
            int separator = pair.lastIndexOf(':');
            if (separator > 0) {
                items.put(pair.substring(0, separator),
                        Integer.parseInt(pair.substring(separator + 1)));
            }
        }
        return items;
    }

    /** Signals that a concurrent request already committed this reservation key. */
    public static class ConcurrentReplayException extends RuntimeException {
        private final String reservationKey;

        public ConcurrentReplayException(String reservationKey) {
            super("Reservation " + reservationKey + " was already applied concurrently");
            this.reservationKey = reservationKey;
        }

        public String getReservationKey() {
            return reservationKey;
        }
    }
}
