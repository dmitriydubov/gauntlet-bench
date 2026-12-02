package com.example.checkout.domain;

import java.util.Objects;

/**
 * A product in a cart and how many of it.
 */
public record CartLine(Product product, int quantity) {

    public CartLine {
        Objects.requireNonNull(product, "product");
    }

    public Money total() {
        return product.price().times(quantity);
    }
}
