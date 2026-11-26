package com.apal.orderservice.service;

import com.apal.orderservice.dto.OrderLineItemsDto;
import com.apal.orderservice.dto.OrderRequest;
import com.apal.orderservice.dto.ReservationRequest;
import com.apal.orderservice.dto.ReservationResponse;
import com.apal.orderservice.event.OrderPlacedEvent;
import com.apal.orderservice.exception.OutOfStockException;
import com.apal.orderservice.model.Order;
import com.apal.orderservice.repository.OrderRepository;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the order workflow: reserve stock, persist, publish — and the
 * compensation path when persisting fails. The WebClient call chain is stubbed so
 * no inventory-service, database or broker is needed.
 */
@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    private static final String KEY = "key-1";
    private static final String RESERVE_URI = "http://inventory-service/api/inventory/reserve";
    private static final String RELEASE_URI = "http://inventory-service/api/inventory/release";

    @Mock private OrderRepository orderRepository;
    @Mock private KafkaTemplate<String, OrderPlacedEvent> kafkaTemplate;
    @Mock private WebClient.Builder webClientBuilder;
    @Mock private WebClient webClient;
    @Mock private WebClient.RequestBodyUriSpec uriSpec;
    @Mock private WebClient.RequestBodySpec bodySpec;
    @Mock private WebClient.RequestHeadersSpec<?> headersSpec;
    @Mock private WebClient.ResponseSpec responseSpec;

    private OrderService orderService;

    @BeforeEach
    void setUp() {
        orderService = new OrderService(orderRepository, webClientBuilder, Tracer.NOOP, kafkaTemplate);

        // lenient: the replay test short-circuits before any HTTP call is made.
        lenient().when(webClientBuilder.build()).thenReturn(webClient);
        lenient().when(webClient.post()).thenReturn(uriSpec);
        lenient().when(uriSpec.uri(anyString())).thenReturn(bodySpec);
        lenient().doReturn(headersSpec).when(bodySpec).bodyValue(any());
        lenient().when(headersSpec.retrieve()).thenReturn(responseSpec);
        lenient().when(responseSpec.bodyToMono(any(ParameterizedTypeReference.class))).thenReturn(Mono.empty());
    }

    @Test
    void replaysAnAlreadyPlacedOrderWithoutCallingInventory() {
        when(orderRepository.existsByOrderNumber(KEY)).thenReturn(true);

        String result = orderService.placeOrder(orderOf("iphone_13", 1), KEY);

        assertThat(result).isEqualTo("Order Placed Successfully!");
        verifyNoInteractions(webClientBuilder, kafkaTemplate);
        verify(orderRepository, never()).saveAndFlush(any());
    }

    @Test
    void reservesPersistsAndPublishesOnSuccess() {
        reservationReturns(true);

        String result = orderService.placeOrder(orderOf("iphone_13", 2), KEY);

        assertThat(result).isEqualTo("Order Placed Successfully!");

        ReservationRequest sent = sentReservation();
        assertThat(sent.getReservationKey()).isEqualTo(KEY);
        assertThat(sent.getItems()).singleElement().satisfies(item -> {
            assertThat(item.getSkuCode()).isEqualTo("iphone_13");
            assertThat(item.getQuantity()).isEqualTo(2);
        });

        ArgumentCaptor<Order> saved = ArgumentCaptor.forClass(Order.class);
        verify(orderRepository).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getOrderNumber()).isEqualTo(KEY);
        assertThat(saved.getValue().getOrderLineItemsList())
                .allSatisfy(line -> assertThat(line.getOrderNumber()).isEqualTo(KEY));

        ArgumentCaptor<OrderPlacedEvent> event = ArgumentCaptor.forClass(OrderPlacedEvent.class);
        verify(kafkaTemplate).send(eq("notificationTopic"), event.capture());
        assertThat(event.getValue().getOrderNumber()).isEqualTo(KEY);
    }

    @Test
    void rejectsWithOutOfStockAndPersistsNothing() {
        when(responseSpec.bodyToMono(ReservationResponse.class)).thenReturn(Mono.just(
                ReservationResponse.builder().success(false).unavailableSkuCodes(List.of("iphone_14")).build()));

        assertThatThrownBy(() -> orderService.placeOrder(orderOf("iphone_14", 1), KEY))
                .isInstanceOf(OutOfStockException.class)
                .hasMessage("Not in stock: iphone_14");

        verify(orderRepository, never()).saveAndFlush(any());
        verifyNoInteractions(kafkaTemplate);
    }

    @Test
    void failsWhenInventoryReturnsNoBody() {
        when(responseSpec.bodyToMono(ReservationResponse.class)).thenReturn(Mono.empty());

        assertThatThrownBy(() -> orderService.placeOrder(orderOf("iphone_13", 1), KEY))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void releasesReservedStockWhenPersistingFails() {
        reservationReturns(true);
        RuntimeException dbDown = new RuntimeException("database unavailable");
        when(orderRepository.saveAndFlush(any())).thenThrow(dbDown);

        assertThatThrownBy(() -> orderService.placeOrder(orderOf("iphone_13", 1), KEY)).isSameAs(dbDown);

        verify(uriSpec).uri(RELEASE_URI);
        verifyNoInteractions(kafkaTemplate);
    }

    @Test
    void keepsTheStockWhenTheOrderWasAlreadyPersistedConcurrently() {
        reservationReturns(true);
        DataIntegrityViolationException duplicate = new DataIntegrityViolationException("uk_order_number");
        when(orderRepository.saveAndFlush(any())).thenThrow(duplicate);

        assertThatThrownBy(() -> orderService.placeOrder(orderOf("iphone_13", 1), KEY)).isSameAs(duplicate);

        // The stock belongs to the order that won, so it must not be released.
        verify(uriSpec, never()).uri(RELEASE_URI);
    }

    @Test
    void stillRaisesTheOriginalFailureWhenCompensationAlsoFails() {
        reservationReturns(true);
        RuntimeException dbDown = new RuntimeException("database unavailable");
        when(orderRepository.saveAndFlush(any())).thenThrow(dbDown);
        when(responseSpec.bodyToMono(any(ParameterizedTypeReference.class)))
                .thenReturn(Mono.error(new RuntimeException("inventory unreachable")));

        assertThatThrownBy(() -> orderService.placeOrder(orderOf("iphone_13", 1), KEY)).isSameAs(dbDown);
    }

    private void reservationReturns(boolean success) {
        when(responseSpec.bodyToMono(ReservationResponse.class)).thenReturn(Mono.just(
                ReservationResponse.builder().success(success).unavailableSkuCodes(List.of()).build()));
    }

    private ReservationRequest sentReservation() {
        verify(uriSpec).uri(RESERVE_URI);
        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        verify(bodySpec).bodyValue(body.capture());
        return (ReservationRequest) body.getValue();
    }

    private static OrderRequest orderOf(String skuCode, int quantity) {
        OrderLineItemsDto line = new OrderLineItemsDto(0, null, skuCode, BigDecimal.valueOf(140000), quantity);
        return new OrderRequest(List.of(line));
    }
}
