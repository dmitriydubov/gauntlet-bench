package com.example.checkout.adapter.web;

import com.example.checkout.application.CheckoutException;
import com.example.checkout.domain.Money;
import java.math.BigDecimal;
import java.util.Objects;

/**
 * Validates and converts the optional {@code maxTotal} order limit at the web boundary.
 */
final class OrderMaxTotal {

    private static final String FIELD = "maxTotal";
    private static final int MONEY_SCALE = 2;
    private static final int MAX_INPUT_SCALE = 18;
    private static final int MAX_INTEGER_DIGITS = 9;

    private OrderMaxTotal() {
    }

    static Money parse(BigDecimal value) {
        BigDecimal amount = Objects.requireNonNull(value, FIELD);
        if (isOutOfRange(amount)) {
            throw CheckoutException.invalid(FIELD);
        }
        BigDecimal normalized = amount.stripTrailingZeros();
        if (normalized.scale() > MONEY_SCALE) {
            throw CheckoutException.invalid(FIELD);
        }
        return Money.of(normalized);
    }

    private static boolean isOutOfRange(BigDecimal value) {
        return value.signum() <= 0
                || value.scale() > MAX_INPUT_SCALE
                || (long) value.precision() - value.scale() > MAX_INTEGER_DIGITS;
    }
}
