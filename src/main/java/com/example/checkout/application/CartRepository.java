package com.example.checkout.application;

import com.example.checkout.domain.Cart;
import java.util.Optional;

/**
 * Where the carts are kept.
 */
public interface CartRepository {

    void save(Cart cart);

    Optional<Cart> find(String id);
}
