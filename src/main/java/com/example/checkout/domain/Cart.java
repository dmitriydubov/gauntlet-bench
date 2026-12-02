package com.example.checkout.domain;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A shopping cart: its lines in the order the products were first added.
 */
public final class Cart {

    private final String id;
    private final Map<String, CartLine> lines = new LinkedHashMap<>();

    public Cart(String id) {
        this.id = Objects.requireNonNull(id, "id");
    }

    public String id() {
        return id;
    }

    /**
     * Adds the product. The same product again adds to the quantity of its line.
     */
    public void add(Product product, int quantity) {
        lines.merge(product.sku(), new CartLine(product, quantity),
                (line, added) -> new CartLine(line.product(), line.quantity() + added.quantity()));
    }

    public List<CartLine> lines() {
        return List.copyOf(lines.values());
    }

    public boolean isEmpty() {
        return lines.isEmpty();
    }

    public Money subtotal() {
        return lines.values().stream().map(CartLine::total).reduce(Money.ZERO, Money::plus);
    }
}
