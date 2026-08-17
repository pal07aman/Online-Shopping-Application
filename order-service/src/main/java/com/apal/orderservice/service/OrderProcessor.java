package com.apal.orderservice.service;

import com.apal.orderservice.dto.OrderRequest;
import com.apal.orderservice.exception.OutOfStockException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.github.resilience4j.timelimiter.annotation.TimeLimiter;
import io.micrometer.context.ContextSnapshot;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Carries the resilience policies for order placement.
 *
 * <p>These deliberately live here rather than on the controller. The retry
 * re-invokes the annotated method with its <em>original arguments</em>, so
 * anything generated inside the method body changes on every attempt while a
 * parameter stays fixed. Taking {@code reservationKey} as a parameter — resolved
 * once, by the controller — is what makes a retried order idempotent instead of
 * placing a second one.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OrderProcessor {

    private final OrderService orderService;

    @CircuitBreaker(name = "inventory", fallbackMethod = "fallbackMethod")
    @TimeLimiter(name = "inventory")
    @Retry(name = "inventory")
    public CompletableFuture<ResponseEntity<String>> process(OrderRequest orderRequest, String reservationKey) {
        // @TimeLimiter requires an async return type, but supplyAsync runs the work
        // on a different thread, where the tracing context is not visible. Capturing
        // and restoring it keeps the inventory lookup part of this request's trace
        // instead of starting a disconnected one.
        ContextSnapshot contextSnapshot = ContextSnapshot.captureAll();
        return CompletableFuture.supplyAsync(() -> {
            try (ContextSnapshot.Scope scope = contextSnapshot.setThreadLocals()) {
                try {
                    return ResponseEntity.status(HttpStatus.CREATED)
                            .body(orderService.placeOrder(orderRequest, reservationKey));
                } catch (RuntimeException failure) {
                    // Recovery happens here, outside placeOrder's transaction. If the
                    // order exists despite the failure, this attempt was a duplicate
                    // of one that already succeeded — report that original outcome
                    // rather than a fault. Checking the order actually exists keeps
                    // this from swallowing genuine failures.
                    if (orderService.isAlreadyPlaced(reservationKey)) {
                        log.info("Order {} was already placed; replaying that outcome", reservationKey);
                        return ResponseEntity.status(HttpStatus.CREATED)
                                .body("Order Placed Successfully!");
                    }
                    throw failure;
                }
            }
        });
    }

    /**
     * Invoked when the inventory call fails, times out, or the breaker is open.
     *
     * <p>A single fallback taking {@code Throwable} is used deliberately:
     * overloading per exception type hands the choice to Resilience4j's fallback
     * resolution, which is easy to get subtly wrong. Dispatching explicitly here
     * is more predictable.
     */
    public CompletableFuture<ResponseEntity<String>> fallbackMethod(
            OrderRequest orderRequest, String reservationKey, Throwable throwable) {
        Throwable cause = unwrap(throwable);

        // "Sold out" / "unknown SKU" is a business outcome, not an outage. Let it
        // propagate so GlobalExceptionHandler can turn it into a 409 rather than
        // reporting a generic failure the caller can do nothing about.
        if (cause instanceof OutOfStockException) {
            return CompletableFuture.failedFuture(cause);
        }

        log.error("Inventory call failed for reservation {}, serving fallback", reservationKey, cause);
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
