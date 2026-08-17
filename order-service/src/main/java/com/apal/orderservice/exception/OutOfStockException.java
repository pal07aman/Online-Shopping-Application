package com.apal.orderservice.exception;

/**
 * Raised when one or more requested SKUs cannot be fulfilled — either the SKU is
 * unknown to the inventory service or it currently has no stock.
 *
 * <p>This is a normal business outcome rather than a fault, so it is listed under
 * {@code ignoreExceptions} for both the Resilience4j circuit breaker and the retry
 * policy: it must not count toward the failure rate, and retrying it would never
 * succeed.
 */
public class OutOfStockException extends RuntimeException {

    public OutOfStockException(String message) {
        super(message);
    }
}
