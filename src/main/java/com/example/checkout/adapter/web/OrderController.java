package com.example.checkout.adapter.web;

import com.example.checkout.adapter.web.ApiViews.OrderView;
import com.example.checkout.adapter.web.ApiViews.PlaceOrderRequest;
import com.example.checkout.application.CheckoutException;
import com.example.checkout.application.OrderService;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders")
class OrderController {

    private final OrderService orders;

    OrderController(OrderService orders) {
        this.orders = orders;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    OrderView place(@RequestBody PlaceOrderRequest request) {
        if (request.cartId() == null || request.cartId().isBlank()) {
            throw CheckoutException.invalid("cartId");
        }
        return OrderView.of(orders.place(
                request.cartId(),
                Optional.ofNullable(request.maxTotal()).map(OrderMaxTotal::parse)));
    }

    @GetMapping("/{orderId}")
    OrderView get(@PathVariable String orderId) {
        return OrderView.of(orders.get(orderId));
    }
}
