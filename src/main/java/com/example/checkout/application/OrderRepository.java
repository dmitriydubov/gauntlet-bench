package com.example.checkout.application;

import com.example.checkout.domain.Order;
import java.util.Optional;

/**
 * Where the orders are kept.
 */
public interface OrderRepository {

    void save(Order order);

    Optional<Order> find(String id);
}
