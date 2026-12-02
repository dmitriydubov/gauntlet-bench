package com.example.checkout.application;

import com.example.checkout.domain.Cart;
import com.example.checkout.domain.Product;

/**
 * Carts: creating one, adding products to it, reading it.
 */
public final class CartService {

    private final CartRepository carts;
    private final ProductCatalog catalog;
    private final IdGenerator ids;

    public CartService(CartRepository carts, ProductCatalog catalog, IdGenerator ids) {
        this.carts = carts;
        this.catalog = catalog;
        this.ids = ids;
    }

    public Cart create() {
        Cart cart = new Cart(ids.next());
        carts.save(cart);
        return cart;
    }

    public Cart addItem(String cartId, String sku, int quantity) {
        Cart cart = get(cartId);
        Product product = catalog.find(sku).orElseThrow(() -> CheckoutException.notFound("product", sku));
        cart.add(product, quantity);
        carts.save(cart);
        return cart;
    }

    public Cart get(String cartId) {
        return carts.find(cartId).orElseThrow(() -> CheckoutException.notFound("cart", cartId));
    }
}
