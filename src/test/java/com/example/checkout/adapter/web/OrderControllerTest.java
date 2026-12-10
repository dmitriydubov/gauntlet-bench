package com.example.checkout.adapter.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.checkout.adapter.memory.InMemoryCartRepository;
import com.example.checkout.adapter.memory.InMemoryOrderRepository;
import com.example.checkout.adapter.memory.InMemoryProductCatalog;
import com.example.checkout.adapter.web.ApiViews.OrderView;
import com.example.checkout.adapter.web.ApiViews.PlaceOrderRequest;
import com.example.checkout.application.CartService;
import com.example.checkout.application.CatalogService;
import com.example.checkout.application.CheckoutException;
import com.example.checkout.application.IdGenerator;
import com.example.checkout.application.OrderService;
import com.example.checkout.domain.Cart;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

class OrderControllerTest {

    private static final Instant NOW = Instant.parse("2027-03-01T09:30:00Z");

    private final InMemoryProductCatalog products = new InMemoryProductCatalog();
    private final InMemoryCartRepository carts = new InMemoryCartRepository();
    private final AtomicInteger counter = new AtomicInteger();
    private final IdGenerator ids = () -> "id-" + counter.incrementAndGet();
    private final CartService cartService = new CartService(carts, products, ids);
    private final OrderService orderService = new OrderService(carts, new InMemoryOrderRepository(), ids,
            Clock.fixed(NOW, ZoneOffset.UTC));
    private final OrderController controller = new OrderController(orderService);

    @Test
    @Tag("risk-contract")
    @DisplayName("AC-1, AC-2: контроллер передаёт пустой или валидный maxTotal и возвращает OrderView")
    void placesWithAndWithoutMaxTotalAndReadsOrder() {
        new CatalogService(products).create("TEA-1", "Tea", "541.00", false);
        Cart cart = cartService.create();
        cartService.addItem(cart.id(), "TEA-1", 1);

        OrderView withoutLimit = controller.place(new PlaceOrderRequest(cart.id(), null));
        OrderView withLimit = controller.place(new PlaceOrderRequest(cart.id(), new BigDecimal("541.00")));

        assertEquals("541.00", withoutLimit.total());
        assertEquals("541.00", withLimit.total());
        assertEquals(withLimit, controller.get(withLimit.id()));
    }

    @Test
    @Tag("risk-money")
    @DisplayName("AC-4: порядок проверок — cartId до maxTotal, maxTotal до поиска корзины")
    void validatesCartIdBeforeMaxTotalAndMaxTotalBeforeCartLookup() {
        CheckoutException blankCart = assertThrows(CheckoutException.class,
                () -> controller.place(new PlaceOrderRequest("  ", BigDecimal.ZERO)));
        assertEquals("cartId", blankCart.detail());

        CheckoutException nullCart = assertThrows(CheckoutException.class,
                () -> controller.place(new PlaceOrderRequest(null, BigDecimal.ZERO)));
        assertEquals("cartId", nullCart.detail());

        CheckoutException badLimit = assertThrows(CheckoutException.class,
                () -> controller.place(new PlaceOrderRequest("unknown-cart", BigDecimal.ZERO)));
        assertEquals(CheckoutException.Kind.INVALID, badLimit.kind());
        assertEquals("VALIDATION", badLimit.code());
        assertEquals("maxTotal", badLimit.detail());
    }
}
