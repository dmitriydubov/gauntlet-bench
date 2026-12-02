package com.example.checkout.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.checkout.adapter.memory.InMemoryCartRepository;
import com.example.checkout.adapter.memory.InMemoryOrderRepository;
import com.example.checkout.adapter.memory.InMemoryProductCatalog;
import com.example.checkout.domain.Cart;
import com.example.checkout.domain.Money;
import com.example.checkout.domain.Order;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class OrderServiceTest {

    private static final Instant NOW = Instant.parse("2027-03-01T09:30:00Z");

    private final InMemoryProductCatalog products = new InMemoryProductCatalog();
    private final InMemoryCartRepository carts = new InMemoryCartRepository();
    private final AtomicInteger counter = new AtomicInteger();
    private final IdGenerator ids = () -> "id-" + counter.incrementAndGet();
    private final CartService cartService = new CartService(carts, products, ids);
    private final OrderService orders = new OrderService(carts, new InMemoryOrderRepository(), ids,
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void anOrderTakesWhatTheCartHolds() {
        new CatalogService(products).create("TEA-1", "Tea", "120.50", false);
        Cart cart = cartService.create();
        cartService.addItem(cart.id(), "TEA-1", 2);

        Order order = orders.place(cart.id());

        assertEquals(cart.id(), order.cartId());
        assertEquals(cart.lines(), order.lines());
        assertEquals(Money.parse("241.00"), order.subtotal());
        assertEquals(Money.parse("241.00"), order.total());
        assertEquals(NOW, order.createdAt());
        assertEquals(order, orders.get(order.id()));
    }

    @Test
    void theSameCartCanBeOrderedAgain() {
        new CatalogService(products).create("TEA-1", "Tea", "1", false);
        Cart cart = cartService.create();
        cartService.addItem(cart.id(), "TEA-1", 1);
        assertNotEquals(orders.place(cart.id()).id(), orders.place(cart.id()).id());
    }

    @Test
    void anEmptyCartCannotBeOrdered() {
        Cart cart = cartService.create();
        CheckoutException e = assertThrows(CheckoutException.class, () -> orders.place(cart.id()));
        assertEquals(CheckoutException.Kind.UNPROCESSABLE, e.kind());
        assertEquals("EMPTY_CART", e.code());
    }

    @Test
    void unknownCartsAndOrdersAreNotFound() {
        assertEquals("cart none", assertThrows(CheckoutException.class, () -> orders.place("none")).detail());
        assertEquals("order none", assertThrows(CheckoutException.class, () -> orders.get("none")).detail());
    }
}
