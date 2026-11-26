package com.apal.orderservice.service;

import com.apal.orderservice.dto.OrderRequest;
import com.apal.orderservice.exception.OutOfStockException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests the processor's own logic: duplicate recovery and fallback dispatch.
 *
 * <p>The instance is constructed directly, not through Spring, so the Resilience4j
 * annotations are inert here — that is intentional. Retry, timeout and the circuit
 * breaker are framework behaviour and are exercised end to end by smoke-test.sh.
 */
@ExtendWith(MockitoExtension.class)
class OrderProcessorTest {

    private static final String KEY = "key-1";

    @Mock
    private OrderService orderService;

    @InjectMocks
    private OrderProcessor orderProcessor;

    private final OrderRequest request = new OrderRequest();

    @Test
    void returns201WhenTheOrderIsPlaced() throws Exception {
        when(orderService.placeOrder(request, KEY)).thenReturn("Order Placed Successfully!");

        ResponseEntity<String> response = orderProcessor.process(request, KEY).get();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).isEqualTo("Order Placed Successfully!");
    }

    @Test
    void reportsTheOriginalSuccessWhenAFailedAttemptWasADuplicate() throws Exception {
        when(orderService.placeOrder(request, KEY)).thenThrow(new IllegalStateException("unique constraint"));
        when(orderService.isAlreadyPlaced(KEY)).thenReturn(true);

        ResponseEntity<String> response = orderProcessor.process(request, KEY).get();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void propagatesAGenuineFailure() {
        IllegalStateException failure = new IllegalStateException("inventory down");
        when(orderService.placeOrder(request, KEY)).thenThrow(failure);
        when(orderService.isAlreadyPlaced(KEY)).thenReturn(false);

        CompletableFuture<ResponseEntity<String>> result = orderProcessor.process(request, KEY);

        assertThatThrownBy(result::get).isInstanceOf(ExecutionException.class).hasCause(failure);
    }

    @Test
    void doesNotCheckForDuplicatesOnSuccess() throws Exception {
        when(orderService.placeOrder(request, KEY)).thenReturn("Order Placed Successfully!");

        orderProcessor.process(request, KEY).get();

        verify(orderService, never()).isAlreadyPlaced(KEY);
    }

    @Test
    void fallbackLetsOutOfStockThroughSoItBecomesA409() {
        OutOfStockException outOfStock = new OutOfStockException("Not in stock: iphone_14");

        // Exceptions from supplyAsync arrive wrapped; the fallback must unwrap them.
        CompletableFuture<ResponseEntity<String>> result =
                orderProcessor.fallbackMethod(request, KEY, new CompletionException(outOfStock));

        assertThatThrownBy(result::get).isInstanceOf(ExecutionException.class).hasCause(outOfStock);
    }

    @Test
    void fallbackReturns503ForAnInfrastructureFailure() throws Exception {
        ResponseEntity<String> response =
                orderProcessor.fallbackMethod(request, KEY, new RuntimeException("connection refused")).get();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
