package com.example.checkout.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class CartTest {

    private static final Product TEA = new Product("TEA-1", "Tea", Money.parse("120.50"), false);
    private static final Product CUP = new Product("CUP-1", "Cup", Money.parse("300"), true);

    @Test
    void aNewCartIsEmpty() {
        Cart cart = new Cart("c1");
        assertEquals("c1", cart.id());
        assertTrue(cart.isEmpty());
        assertEquals(Money.ZERO, cart.subtotal());
        assertEquals(List.of(), cart.lines());
    }

    @Test
    void theSameProductAgainAddsToItsLine() {
        Cart cart = new Cart("c1");
        cart.add(TEA, 2);
        cart.add(CUP, 1);
        cart.add(TEA, 3);
        assertFalse(cart.isEmpty());
        assertEquals(List.of(new CartLine(TEA, 5), new CartLine(CUP, 1)), cart.lines());
        assertEquals(Money.parse("902.50"), cart.subtotal());
    }

    @Test
    void theLinesCannotBeChangedFromOutside() {
        Cart cart = new Cart("c1");
        cart.add(TEA, 1);
        assertThrows(UnsupportedOperationException.class, () -> cart.lines().clear());
    }

    @Test
    void aLineCostsPriceTimesQuantity() {
        assertEquals(Money.parse("361.50"), new CartLine(TEA, 3).total());
    }

    @Test
    void anOrderKeepsItsOwnCopyOfTheLines() {
        List<CartLine> lines = new java.util.ArrayList<>(List.of(new CartLine(TEA, 1)));
        Order order = new Order("o1", "c1", lines, Money.parse("120.50"), Money.parse("120.50"),
                java.time.Instant.parse("2027-01-01T00:00:00Z"));
        lines.clear();
        assertEquals(1, order.lines().size());
    }
}
