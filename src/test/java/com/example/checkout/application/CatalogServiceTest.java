package com.example.checkout.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.checkout.adapter.memory.InMemoryProductCatalog;
import com.example.checkout.domain.Money;
import com.example.checkout.domain.Product;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class CatalogServiceTest {

    private final CatalogService catalog = new CatalogService(new InMemoryProductCatalog());

    @Test
    void aProductIsAddedAndFound() {
        Product created = catalog.create("TEA-1", "  Green tea ", "120.5", true);
        assertEquals(new Product("TEA-1", "Green tea", Money.parse("120.50"), true), created);
        assertEquals(created, catalog.get("TEA-1"));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "tea-1", "TEA 1", "TEA_1", "123456789012345678901234567890123"})
    void aMalformedSkuIsRefused(String sku) {
        CheckoutException e = assertThrows(CheckoutException.class, () -> catalog.create(sku, "Tea", "1", false));
        assertEquals(CheckoutException.Kind.INVALID, e.kind());
        assertEquals("VALIDATION", e.code());
        assertEquals("sku", e.detail());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    void aBlankNameIsRefused(String name) {
        CheckoutException e = assertThrows(CheckoutException.class, () -> catalog.create("TEA-1", name, "1", false));
        assertEquals("name", e.detail());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"0", "0.00", "-1", "1.005", "free"})
    void aPriceThatIsNotPositiveRoublesIsRefused(String price) {
        CheckoutException e = assertThrows(CheckoutException.class, () -> catalog.create("TEA-1", "Tea", price, false));
        assertEquals("price", e.detail());
    }

    @Test
    void theLongestSkuIsAccepted() {
        String sku = "A".repeat(32);
        assertEquals(sku, catalog.create(sku, "Tea", "1", false).sku());
    }

    @Test
    void aSecondProductWithTheSameSkuIsAConflict() {
        catalog.create("TEA-1", "Tea", "1", false);
        CheckoutException e = assertThrows(CheckoutException.class, () -> catalog.create("TEA-1", "Other", "2", true));
        assertEquals(CheckoutException.Kind.CONFLICT, e.kind());
        assertEquals("DUPLICATE_SKU", e.code());
        assertEquals("Tea", catalog.get("TEA-1").name());
    }

    @Test
    void anUnknownProductIsNotFound() {
        CheckoutException e = assertThrows(CheckoutException.class, () -> catalog.get("NONE"));
        assertEquals(CheckoutException.Kind.NOT_FOUND, e.kind());
        assertEquals("product NONE", e.detail());
    }

    @Test
    void theCatalogAddsOnlyOnce() {
        InMemoryProductCatalog store = new InMemoryProductCatalog();
        Product tea = new Product("TEA-1", "Tea", Money.parse("1"), false);
        assertTrue(store.add(tea));
        assertFalse(store.add(new Product("TEA-1", "Other", Money.parse("2"), false)));
        assertEquals(tea, store.find("TEA-1").orElseThrow());
    }
}
