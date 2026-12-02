package com.example.checkout.domain;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * A placed order: what the cart held when the order was placed.
 */
public record Order(String id, String cartId, List<CartLine> lines, Money subtotal, Money total, Instant createdAt) {

    public Order {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(cartId, "cartId");
        lines = List.copyOf(lines);
        Objects.requireNonNull(subtotal, "subtotal");
        Objects.requireNonNull(total, "total");
        Objects.requireNonNull(createdAt, "createdAt");
    }
}
