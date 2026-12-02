package com.example.checkout.application;

import com.example.checkout.domain.Money;
import com.example.checkout.domain.Product;
import java.util.regex.Pattern;

/**
 * The product catalog: adding products and looking them up.
 */
public final class CatalogService {

    private static final Pattern SKU = Pattern.compile("[A-Z0-9-]{1,32}");

    private final ProductCatalog catalog;

    public CatalogService(ProductCatalog catalog) {
        this.catalog = catalog;
    }

    /**
     * Adds a product. The SKU is 1 to 32 characters of upper-case Latin letters, digits and hyphens; the name is not
     * blank; the price is positive with at most two decimal places.
     */
    public Product create(String sku, String name, String price, boolean promotional) {
        if (sku == null || !SKU.matcher(sku).matches()) {
            throw CheckoutException.invalid("sku");
        }
        if (name == null || name.isBlank()) {
            throw CheckoutException.invalid("name");
        }
        Product product = new Product(sku, name.trim(), positive(price), promotional);
        if (!catalog.add(product)) {
            throw CheckoutException.conflict("DUPLICATE_SKU", sku);
        }
        return product;
    }

    public Product get(String sku) {
        return catalog.find(sku).orElseThrow(() -> CheckoutException.notFound("product", sku));
    }

    private static Money positive(String price) {
        Money amount;
        try {
            amount = Money.parse(price);
        } catch (IllegalArgumentException e) {
            throw CheckoutException.invalid("price");
        }
        if (!amount.isPositive()) {
            throw CheckoutException.invalid("price");
        }
        return amount;
    }
}
