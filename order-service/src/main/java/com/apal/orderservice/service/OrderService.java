package com.apal.orderservice.service;

import com.apal.orderservice.dto.OrderLineItemsDto;
import com.apal.orderservice.dto.OrderRequest;
import com.apal.orderservice.dto.ReservationItem;
import com.apal.orderservice.dto.ReservationResponse;
import com.apal.orderservice.event.OrderPlacedEvent;
import com.apal.orderservice.exception.OutOfStockException;
import com.apal.orderservice.model.Order;
import com.apal.orderservice.model.OrderLineItems;
import com.apal.orderservice.repository.OrderRepository;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.List;
import java.util.UUID;

// Transactional = spring framework will automatically take care of the transactions

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class OrderService {

    private final OrderRepository orderRepository;
    private final WebClient.Builder webClientBuilder;
    private final Tracer tracer;
    private final KafkaTemplate<String,OrderPlacedEvent> kafkaTemplate;

    public String placeOrder(OrderRequest orderRequest) {
        Order order = new Order();
        String orderNumber = UUID.randomUUID().toString();
        order.setOrderNumber(orderNumber);
        List<OrderLineItems> orderLineItems =  orderRequest.getOrderLineItemsDtoList()
                .stream()
                .map(orderLineItemsDto -> mapToOrderLineItems(orderLineItemsDto, orderNumber))
                .toList();

        order.setOrderLineItemsList(orderLineItems);

        // What we want to take out of stock, not just which SKUs to look at.
        List<ReservationItem> reservationItems = orderLineItems.stream()
                .map(lineItem -> ReservationItem.builder()
                        .skuCode(lineItem.getSkuCode())
                        .quantity(lineItem.getQuantity())
                        .build())
                .toList();

        log.info("Calling the inventory service");

        //assigns the span Id for the particular piece of code that is executed inside try
        Span inventoryServiceLookUp=tracer.nextSpan().name("InventoryServiceLookUp");

        try(Tracer.SpanInScope spanInScope = tracer.withSpan(inventoryServiceLookUp.start())) {

            // Reserve (check + decrement atomically) rather than only checking:
            // a plain check leaves a race in which two callers both see the last
            // unit and both succeed.
            ReservationResponse reservation = webClientBuilder.build().post()
                    .uri("http://inventory-service/api/inventory/reserve")
                    .bodyValue(reservationItems)
                    .retrieve()
                    .bodyToMono(ReservationResponse.class)
                    .block();

            if (reservation == null) {
                throw new IllegalStateException("No response from inventory service");
            }

            if (!reservation.isSuccess()) {
                throw new OutOfStockException(
                        "Not in stock: " + String.join(", ", reservation.getUnavailableSkuCodes()));
            }

            try {
                orderRepository.save(order);
            } catch (RuntimeException persistFailure) {
                // Stock has already been decremented, so put it back before giving
                // up. Without this a failed save silently loses inventory.
                log.error("Saving order {} failed, releasing reserved stock", orderNumber, persistFailure);
                releaseQuietly(reservationItems);
                throw persistFailure;
            }

            kafkaTemplate.send("notificationTopic", new OrderPlacedEvent(order.getOrderNumber()));
            return "Order Placed Successfully!";

        } finally {
            inventoryServiceLookUp.end();
        }


    }

    private void releaseQuietly(List<ReservationItem> reservationItems) {
        try {
            webClientBuilder.build().post()
                    .uri("http://inventory-service/api/inventory/release")
                    .bodyValue(reservationItems)
                    .retrieve()
                    .bodyToMono(new ParameterizedTypeReference<Void>() {})
                    .block();
        } catch (RuntimeException releaseFailure) {
            // Never mask the original failure with a compensation failure.
            log.error("Compensating release failed; inventory may be understated", releaseFailure);
        }
    }

    // Maps the incoming DTO onto the entity. (Previously named mapToDto, which had
    // the direction backwards, and left orderNumber unset on every line item.)
    private OrderLineItems mapToOrderLineItems(OrderLineItemsDto orderLineItemsDto, String orderNumber) {
        OrderLineItems orderLineItems = new OrderLineItems();
        orderLineItems.setOrderNumber(orderNumber);
        orderLineItems.setPrice(orderLineItemsDto.getPrice());
        orderLineItems.setQuantity(orderLineItemsDto.getQuantity());
        orderLineItems.setSkuCode(orderLineItemsDto.getSkuCode());
        return orderLineItems;
    }
}
