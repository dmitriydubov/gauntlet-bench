package com.example.checkout.adapter.web;

import com.example.checkout.adapter.web.ApiViews.AddItemRequest;
import com.example.checkout.adapter.web.ApiViews.CartView;
import com.example.checkout.application.CartService;
import com.example.checkout.application.CheckoutException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/carts")
class CartController {

    private final CartService carts;

    CartController(CartService carts) {
        this.carts = carts;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    CartView create() {
        return CartView.of(carts.create());
    }

    @PostMapping("/{cartId}/items")
    CartView addItem(@PathVariable String cartId, @RequestBody AddItemRequest request) {
        if (request.quantity() == null) {
            throw CheckoutException.invalid("quantity");
        }
        return CartView.of(carts.addItem(cartId, request.sku(), request.quantity()));
    }

    @GetMapping("/{cartId}")
    CartView get(@PathVariable String cartId) {
        return CartView.of(carts.get(cartId));
    }
}
