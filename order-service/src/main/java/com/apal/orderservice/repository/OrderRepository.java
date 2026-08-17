package com.apal.orderservice.repository;

import com.apal.orderservice.model.Order;
import org.springframework.data.jpa.repository.JpaRepository;

// Here Type is Order and primary key is Long
public interface OrderRepository extends JpaRepository<Order, Long> {

    /** Guards against a retry re-persisting an order that already succeeded. */
    boolean existsByOrderNumber(String orderNumber);
}
