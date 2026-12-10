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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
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

    @Test
    @Tag("risk-money")
    @DisplayName("AC-2: заказ создаётся при сумме равной или меньше maxTotal")
    void orderIsPlacedWhenSubtotalIsAtOrBelowMaxTotal() {
        Cart cart = cartWith541();

        Order exact = orders.place(cart.id(), Optional.of(Money.parse("541.00")));
        Order under = orders.place(cart.id(), Optional.of(Money.parse("600.00")));

        assertEquals(Money.parse("541.00"), exact.total());
        assertEquals(Money.parse("541.00"), under.total());
        assertEquals(exact, orders.get(exact.id()));
        assertEquals(under, orders.get(under.id()));
    }

    @Test
    @Tag("risk-money")
    @DisplayName("AC-3: превышение maxTotal отклоняется без сохранения заказа и изменения корзины")
    void orderIsRefusedWhenSubtotalExceedsMaxTotal() {
        Cart cart = cartWith541();
        List<Order> saved = new ArrayList<>();
        OrderRepository repo = new OrderRepository() {
            @Override
            public void save(Order order) {
                saved.add(order);
            }

            @Override
            public Optional<Order> find(String id) {
                return Optional.empty();
            }
        };
        OrderService service = new OrderService(carts, repo, ids, Clock.fixed(NOW, ZoneOffset.UTC));

        CheckoutException e = assertThrows(CheckoutException.class,
                () -> service.place(cart.id(), Optional.of(Money.parse("540.99"))));

        assertEquals(CheckoutException.Kind.UNPROCESSABLE, e.kind());
        assertEquals("MAX_TOTAL_EXCEEDED", e.code());
        assertEquals("541.00", e.detail());
        assertEquals(List.of(), saved);
        Cart unchanged = carts.find(cart.id()).orElseThrow();
        assertEquals(cart.lines(), unchanged.lines());
        assertEquals(Money.parse("541.00"), unchanged.subtotal());
    }

    @Test
    @DisplayName("AC-7: пустая корзина с валидным maxTotal отклоняется с EMPTY_CART")
    void emptyCartWithMaxTotalIsRefusedAsEmptyCart() {
        Cart cart = cartService.create();

        CheckoutException e = assertThrows(CheckoutException.class,
                () -> orders.place(cart.id(), Optional.of(Money.parse("100.00"))));

        assertEquals(CheckoutException.Kind.UNPROCESSABLE, e.kind());
        assertEquals("EMPTY_CART", e.code());
        assertEquals(cart.id(), e.detail());
    }

    @Test
    @DisplayName("AC-8: place без лимита и с Optional.empty() эквивалентны, null вместо Optional запрещён")
    void placeWithoutLimitAndNullOptionalContract() {
        Cart cart = cartWith541();

        Order viaOptional = orders.place(cart.id(), Optional.empty());
        Order viaOverload = orders.place(cart.id());

        assertEquals(Money.parse("541.00"), viaOptional.total());
        assertEquals(Money.parse("541.00"), viaOverload.total());
        assertThrows(NullPointerException.class, () -> orders.place(cart.id(), null));
    }

    private Cart cartWith541() {
        CatalogService catalog = new CatalogService(products);
        catalog.create("TEA-1", "Tea", "120.50", false);
        catalog.create("CUP-1", "Cup", "300.00", true);
        Cart cart = cartService.create();
        cartService.addItem(cart.id(), "TEA-1", 2);
        cartService.addItem(cart.id(), "CUP-1", 1);
        return carts.find(cart.id()).orElseThrow();
    }
}
