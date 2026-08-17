package com.apal.orderservice.controller;

import com.apal.orderservice.dto.OrderRequest;
import com.apal.orderservice.service.OrderProcessor;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

@RestController
@RequestMapping("/api/order")
@RequiredArgsConstructor
@Slf4j
public class OrderController {

    private final OrderProcessor orderProcessor;

    /**
     * Places an order.
     *
     * <p>Callers may supply an {@code Idempotency-Key} header; repeating a request
     * with the same key returns the original outcome without placing a second
     * order or taking stock twice. When the header is absent a key is generated
     * here — once per HTTP request, before the retry-wrapped call — so an internal
     * retry is still safe even though a client-initiated one would not be
     * deduplicated.
     *
     * <p>No @ResponseStatus: it would apply to every return path, so the fallback
     * would report a failure as 201. Each path sets its own status.
     */
    @PostMapping
    public CompletableFuture<ResponseEntity<String>> placeOrder(
            @Valid @RequestBody OrderRequest orderRequest,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {

        String reservationKey = (idempotencyKey == null || idempotencyKey.isBlank())
                ? UUID.randomUUID().toString()
                : idempotencyKey;

        return orderProcessor.process(orderRequest, reservationKey);
    }
}
