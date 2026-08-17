package com.apal.orderservice.controller;

import com.apal.orderservice.dto.OrderRequest;
import com.apal.orderservice.exception.OutOfStockException;
import com.apal.orderservice.service.OrderService;
import io.micrometer.context.ContextSnapshot;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.github.resilience4j.timelimiter.annotation.TimeLimiter;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

@RestController
@RequestMapping("/api/order")
@RequiredArgsConstructor
@Slf4j
public class OrderController {

    private final OrderService orderService;

    // Note: no @ResponseStatus here. It would apply to every return path,
    // including the fallback below, which would then report a failure as 201.
    @PostMapping
    @CircuitBreaker(name = "inventory", fallbackMethod = "fallbackMethod") // To apply the circuit breaker pattern inside this function's calls
    @TimeLimiter(name = "inventory")
    @Retry(name = "inventory")
    public CompletableFuture<ResponseEntity<String>> placeOrder(@Valid @RequestBody OrderRequest orderRequest) {
        // @TimeLimiter requires an async return type, but supplyAsync runs the work
        // on a different thread, where the tracing context is not visible. Capturing
        // and restoring it keeps the inventory lookup part of this request's trace
        // instead of starting a disconnected one.
        ContextSnapshot contextSnapshot = ContextSnapshot.captureAll();
        return CompletableFuture.supplyAsync(() -> {
            try (ContextSnapshot.Scope scope = contextSnapshot.setThreadLocals()) {
                return ResponseEntity.status(HttpStatus.CREATED)
                        .body(orderService.placeOrder(orderRequest));
            }
        });
    }

    /**
     * Invoked when the inventory lookup fails, times out, or the breaker is open.
     *
     * <p>A single fallback method (taking {@code Throwable}) is used deliberately:
     * overloading it per exception type makes Resilience4j's fallback resolution
     * decide which one applies, which is easy to get subtly wrong. Dispatching
     * explicitly here is more predictable.
     */
    public CompletableFuture<ResponseEntity<String>> fallbackMethod(OrderRequest orderRequest, Throwable throwable) {
        Throwable cause = unwrap(throwable);

        // "Sold out" / "unknown SKU" is a business outcome, not an outage. Let it
        // propagate so GlobalExceptionHandler can turn it into a 409 rather than
        // reporting a generic failure the caller can do nothing about.
        if (cause instanceof OutOfStockException) {
            return CompletableFuture.failedFuture(cause);
        }

        log.error("Inventory lookup failed, serving fallback response", cause);
        return CompletableFuture.completedFuture(
                ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body("Oops! Something went wrong. Please order after some time!"));
    }

    // Work thrown from inside supplyAsync arrives wrapped in a CompletionException.
    private Throwable unwrap(Throwable throwable) {
        if (throwable instanceof CompletionException && throwable.getCause() != null) {
            return throwable.getCause();
        }
        return throwable;
    }
}
