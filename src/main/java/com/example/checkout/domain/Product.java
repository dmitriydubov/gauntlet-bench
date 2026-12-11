package com.example.checkout.domain;

import java.util.Objects;

/**
 * A catalog item. A promotional product is already sold at a special price and cannot receive extra promo discounts.
 */
public record Product(String sku, String name, Money price, boolean promotional) {

    public Product {
        Objects.requireNonNull(sku, "sku");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(price, "price");
    }
}
