package com.example.checkout.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MoneyTest {

    @Test
    void anAmountAlwaysHasTwoDecimalPlaces() {
        assertEquals("100.00", Money.parse("100").toString());
        assertEquals("99.90", Money.parse("99.9").toString());
        assertEquals("0.05", Money.parse(" 0.05 ").toString());
        assertEquals("0.00", Money.ZERO.toString());
    }

    @Test
    void trailingZerosBeyondKopecksAreAccepted() {
        assertEquals(Money.parse("10.5"), Money.parse("10.500"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.005", "1.001", "abc", "", "  ", "1,50"})
    void anAmountThatIsNotRoublesAndKopecksIsRefused(String text) {
        assertThrows(IllegalArgumentException.class, () -> Money.parse(text));
    }

    @Test
    void noAmountIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> Money.parse(null));
        assertThrows(NullPointerException.class, () -> Money.of(null));
    }

    @Test
    void arithmeticKeepsKopecks() {
        Money price = Money.parse("19.99");
        assertEquals(Money.parse("59.97"), price.times(3));
        assertEquals(Money.parse("29.98"), price.plus(Money.parse("9.99")));
        assertEquals(Money.parse("-0.01"), price.minus(Money.parse("20")));
        assertEquals(Money.ZERO, price.times(0));
    }

    @Test
    void ofRoundsHalfEvenToKopecks() {
        assertEquals("10.02", Money.of(new BigDecimal("10.025")).toString());
        assertEquals("10.04", Money.of(new BigDecimal("10.035")).toString());
    }

    @Test
    void signIsReported() {
        assertTrue(Money.parse("0.01").isPositive());
        assertFalse(Money.ZERO.isPositive());
        assertFalse(Money.ZERO.isNegative());
        assertTrue(Money.parse("-0.01").isNegative());
        assertFalse(Money.parse("0.01").isNegative());
    }

    @Test
    void amountsCompareByValue() {
        assertTrue(Money.parse("10").compareTo(Money.parse("9.99")) > 0);
        assertTrue(Money.parse("9.99").compareTo(Money.parse("10")) < 0);
        assertEquals(0, Money.parse("10").compareTo(Money.parse("10.00")));
        assertEquals(Money.parse("10").hashCode(), Money.parse("10.00").hashCode());
        assertNotEquals(Money.parse("10"), Money.parse("10.01"));
        assertNotEquals(Money.parse("10"), "10.00");
        assertEquals(new BigDecimal("10.00"), Money.parse("10").amount());
    }

    @Test
    void distinctAmountsHaveDistinctHashCodesAndBlankIsReportedAsEmpty() {
        assertNotEquals(Money.parse("10").hashCode(), Money.parse("10.01").hashCode());
        IllegalArgumentException blank = assertThrows(IllegalArgumentException.class, () -> Money.parse("  "));
        assertEquals("the amount is empty", blank.getMessage());
    }
}
