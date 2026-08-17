package com.apal.orderservice.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;

@Entity
// orderNumber doubles as the idempotency key, so the database enforces
// at-most-once persistence even if the application check races.
@Table(name="t_orders", uniqueConstraints = @UniqueConstraint(name = "uk_order_number", columnNames = "orderNumber"))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class Order {

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private long id;
    private String orderNumber;
    // Without an explicit @JoinColumn, Hibernate would create a separate join
    // table for what is a simple parent/child relationship.
    @OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
    @JoinColumn(name = "order_id")
    private List<OrderLineItems> orderLineItemsList;
}
