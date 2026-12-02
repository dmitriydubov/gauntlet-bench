package com.example.checkout.application;

import com.example.checkout.domain.Cart;
import com.example.checkout.domain.Money;
import com.example.checkout.domain.Order;
import java.time.Clock;

/**
 * Orders: placing one from a cart and reading it. The cart stays as it is after the order.
 */
public final class OrderService {

    private final CartRepository carts;
    private final OrderRepository orders;
    private final IdGenerator ids;
    private final Clock clock;

    public OrderService(CartRepository carts, OrderRepository orders, IdGenerator ids, Clock clock) {
        this.carts = carts;
        this.orders = orders;
        this.ids = ids;
        this.clock = clock;
    }

    public Order place(String cartId) {
        Cart cart = carts.find(cartId).orElseThrow(() -> CheckoutException.notFound("cart", cartId));
        if (cart.isEmpty()) {
            throw CheckoutException.unprocessable("EMPTY_CART", cartId);
        }
        Money subtotal = cart.subtotal();
        Order order = new Order(ids.next(), cart.id(), cart.lines(), subtotal, subtotal, clock.instant());
        orders.save(order);
        return order;
    }

    public Order get(String orderId) {
        return orders.find(orderId).orElseThrow(() -> CheckoutException.notFound("order", orderId));
    }
}
