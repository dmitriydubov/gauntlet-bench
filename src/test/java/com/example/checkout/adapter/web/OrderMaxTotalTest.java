package com.example.checkout.adapter.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.example.checkout.application.CheckoutException;
import com.example.checkout.domain.Money;
import java.math.BigDecimal;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OrderMaxTotalTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "0", "0.00", "-0.00", "-0.01", "-10.00",
        "100.005", "0.001", "999999999.991",
        "1000000000", "1000000000.00", "1E+9"
    })
    @Tag("risk-money")
    @DisplayName("AC-4: невалидные значения maxTotal отклоняются с VALIDATION maxTotal")
    void invalidAmountsAreRefused(String raw) {
        CheckoutException e = assertThrows(CheckoutException.class,
                () -> OrderMaxTotal.parse(new BigDecimal(raw)));

        assertEquals(CheckoutException.Kind.INVALID, e.kind());
        assertEquals("VALIDATION", e.code());
        assertEquals("maxTotal", e.detail());
    }

    @Test
    @Tag("risk-input-cost")
    @DisplayName("AC-6, AC-8: экстремальные экспоненты и длинные числа отклоняются быстро до нормализации")
    void extremeExponentsAndLongNumbersAreRefusedFast() {
        BigDecimal[] inputs = {
            new BigDecimal("1E+20000000"),
            new BigDecimal("1E-20000000"),
            new BigDecimal("-1E+20000000"),
            new BigDecimal("1" + "0".repeat(99)),
            new BigDecimal("1." + "0".repeat(19))
        };
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
            for (BigDecimal input : inputs) {
                CheckoutException e = assertThrows(CheckoutException.class, () -> OrderMaxTotal.parse(input));
                assertEquals(CheckoutException.Kind.INVALID, e.kind());
                assertEquals("VALIDATION", e.code());
                assertEquals("maxTotal", e.detail());
            }
        });
    }

    @Test
    @Tag("risk-money")
    @Tag("risk-input-cost")
    @DisplayName("AC-8: валидные границы maxTotal нормализуются в Money без потери точности")
    void validBoundaryAmountsAreParsedToMoney() {
        assertEquals(Money.parse("0.01"), OrderMaxTotal.parse(new BigDecimal("0.01")));
        assertEquals(Money.parse("541.00"), OrderMaxTotal.parse(new BigDecimal("541.00")));
        assertEquals(Money.parse("100.50"), OrderMaxTotal.parse(new BigDecimal("100.500")));
        assertEquals(Money.parse("1.00"), OrderMaxTotal.parse(new BigDecimal("1." + "0".repeat(18))));
        assertEquals(Money.parse("100000000.00"), OrderMaxTotal.parse(new BigDecimal("1E+8")));
        assertEquals(Money.parse("999999999.99"), OrderMaxTotal.parse(new BigDecimal("999999999.99")));
        assertThrows(NullPointerException.class, () -> OrderMaxTotal.parse(null));
    }
}
