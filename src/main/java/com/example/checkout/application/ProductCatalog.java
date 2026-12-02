package com.example.checkout.application;

import com.example.checkout.domain.Product;
import java.util.Optional;

/**
 * Where the products are kept.
 */
public interface ProductCatalog {

    /**
     * Adds a new product; {@code false} when a product with this SKU is already there (nothing changes then).
     */
    boolean add(Product product);

    Optional<Product> find(String sku);
}
