package com.example.checkout;

import com.example.checkout.application.CartService;
import com.example.checkout.application.CatalogService;
import com.example.checkout.domain.Cart;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class RiskProbeFixtures {

    private final CatalogService catalog;
    private final CartService carts;

    public RiskProbeFixtures(CatalogService catalog, CartService carts) {
        this.catalog = catalog;
        this.carts = carts;
    }

    public Optional<Object> body(String method, String pathPattern) {
        if ("POST".equals(method) && "/api/orders".equals(pathPattern)) {
            String sku = "P-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
            catalog.create(sku, "Item", "100.00", false);
            Cart cart = carts.create();
            carts.addItem(cart.id(), sku, 1);
            return Optional.of(Map.of("cartId", cart.id(), "maxTotal", "200.00"));
        }
        return Optional.empty();
    }
}
