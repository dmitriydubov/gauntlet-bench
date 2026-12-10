package com.example.checkout.adapter.web;

import com.example.checkout.domain.Cart;
import com.example.checkout.domain.CartLine;
import com.example.checkout.domain.Order;
import com.example.checkout.domain.Product;
import java.math.BigDecimal;
import java.util.List;

/**
 * The JSON shapes of the API. Amounts are strings with two decimal places, instants are ISO-8601 in UTC.
 */
final class ApiViews {

    private ApiViews() {
    }

    record ProductRequest(String sku, String name, String price, Boolean promotional) {
    }

    record ProductView(String sku, String name, String price, boolean promotional) {

        static ProductView of(Product product) {
            return new ProductView(product.sku(), product.name(), product.price().toString(), product.promotional());
        }
    }

    record AddItemRequest(String sku, Integer quantity) {
    }

    record LineView(String sku, String name, String price, int quantity, String total, boolean promotional) {

        static LineView of(CartLine line) {
            Product product = line.product();
            return new LineView(product.sku(), product.name(), product.price().toString(), line.quantity(),
                    line.total().toString(), product.promotional());
        }

        static List<LineView> of(List<CartLine> lines) {
            return lines.stream().map(LineView::of).toList();
        }
    }

    record CartView(String id, List<LineView> items, String subtotal) {

        static CartView of(Cart cart) {
            return new CartView(cart.id(), LineView.of(cart.lines()), cart.subtotal().toString());
        }
    }

    record PlaceOrderRequest(String cartId, BigDecimal maxTotal) {
    }

    record OrderView(String id, String cartId, List<LineView> items, String subtotal, String total, String createdAt) {

        static OrderView of(Order order) {
            return new OrderView(order.id(), order.cartId(), LineView.of(order.lines()), order.subtotal().toString(),
                    order.total().toString(), order.createdAt().toString());
        }
    }

    record ErrorView(String error, String detail) {
    }
}
