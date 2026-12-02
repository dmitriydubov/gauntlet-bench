package com.example.checkout.adapter.memory;

import com.example.checkout.application.ProductCatalog;
import com.example.checkout.domain.Product;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Products in memory; they live as long as the process.
 */
public final class InMemoryProductCatalog implements ProductCatalog {

    private final Map<String, Product> products = new ConcurrentHashMap<>();

    @Override
    public boolean add(Product product) {
        return products.putIfAbsent(product.sku(), product) == null;
    }

    @Override
    public Optional<Product> find(String sku) {
        return Optional.ofNullable(products.get(sku));
    }
}
