package com.example.checkout.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.checkout.adapter.memory.InMemoryCartRepository;
import com.example.checkout.adapter.memory.InMemoryProductCatalog;
import com.example.checkout.domain.Cart;
import com.example.checkout.domain.Money;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CartServiceTest {

    private final InMemoryProductCatalog products = new InMemoryProductCatalog();
    private final InMemoryCartRepository carts = new InMemoryCartRepository();
    private final AtomicInteger counter = new AtomicInteger();
    private final CartService service = new CartService(carts, products, () -> "cart-" + counter.incrementAndGet());

    @Test
    void aNewCartIsEmptyAndKept() {
        Cart cart = service.create();
        assertEquals("cart-1", cart.id());
        assertTrue(cart.isEmpty());
        assertSame(cart, service.get("cart-1"));
    }

    @Test
    void productsAreAddedToTheCart() {
        new CatalogService(products).create("TEA-1", "Tea", "120.50", false);
        Cart cart = service.create();
        service.addItem(cart.id(), "TEA-1", 2);
        Cart again = service.addItem(cart.id(), "TEA-1", 1);
        assertEquals(3, again.lines().get(0).quantity());
        assertEquals(Money.parse("361.50"), service.get(cart.id()).subtotal());
    }

    @Test
    void anUnknownCartIsNotFound() {
        CheckoutException e = assertThrows(CheckoutException.class, () -> service.get("none"));
        assertEquals(CheckoutException.Kind.NOT_FOUND, e.kind());
        assertEquals("cart none", e.detail());
        assertThrows(CheckoutException.class, () -> service.addItem("none", "TEA-1", 1));
    }

    @Test
    void anUnknownProductIsNotFound() {
        Cart cart = service.create();
        CheckoutException e = assertThrows(CheckoutException.class, () -> service.addItem(cart.id(), "NONE", 1));
        assertEquals("product NONE", e.detail());
        assertTrue(service.get(cart.id()).isEmpty());
    }

    @Test
    void addingAnItemPersistsTheUpdatedCart() {
        new CatalogService(products).create("TEA-1", "Tea", "10.00", false);
        AtomicInteger saves = new AtomicInteger();
        CartRepository tracking = new CartRepository() {
            @Override
            public void save(Cart cart) {
                saves.incrementAndGet();
                carts.save(cart);
            }

            @Override
            public Optional<Cart> find(String id) {
                return carts.find(id);
            }
        };
        CartService tracked = new CartService(tracking, products, () -> "cart-" + counter.incrementAndGet());
        Cart cart = tracked.create();
        int savesBefore = saves.get();

        tracked.addItem(cart.id(), "TEA-1", 1);

        assertEquals(savesBefore + 1, saves.get());
    }
}
