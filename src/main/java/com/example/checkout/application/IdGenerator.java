package com.example.checkout.application;

/**
 * Makes the identifiers of carts and orders.
 */
@FunctionalInterface
public interface IdGenerator {

    String next();
}
