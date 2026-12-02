package com.example.checkout.adapter.memory;

import com.example.checkout.application.CartRepository;
import com.example.checkout.domain.Cart;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Carts in memory; they live as long as the process.
 */
public final class InMemoryCartRepository implements CartRepository {

    private final Map<String, Cart> carts = new ConcurrentHashMap<>();

    @Override
    public void save(Cart cart) {
        carts.put(cart.id(), cart);
    }

    @Override
    public Optional<Cart> find(String id) {
        return Optional.ofNullable(carts.get(id));
    }
}
