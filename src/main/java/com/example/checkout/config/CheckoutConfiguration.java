package com.example.checkout.config;

import com.example.checkout.adapter.memory.InMemoryCartRepository;
import com.example.checkout.adapter.memory.InMemoryOrderRepository;
import com.example.checkout.adapter.memory.InMemoryProductCatalog;
import com.example.checkout.application.CartRepository;
import com.example.checkout.application.CartService;
import com.example.checkout.application.CatalogService;
import com.example.checkout.application.IdGenerator;
import com.example.checkout.application.OrderRepository;
import com.example.checkout.application.OrderService;
import com.example.checkout.application.ProductCatalog;
import java.time.Clock;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the application: the services are plain classes, the adapters are chosen here. Time comes only from the
 * {@link Clock} bean, so that a test can set it.
 */
@Configuration
class CheckoutConfiguration {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    IdGenerator idGenerator() {
        return () -> UUID.randomUUID().toString();
    }

    @Bean
    ProductCatalog productCatalog() {
        return new InMemoryProductCatalog();
    }

    @Bean
    CartRepository cartRepository() {
        return new InMemoryCartRepository();
    }

    @Bean
    OrderRepository orderRepository() {
        return new InMemoryOrderRepository();
    }

    @Bean
    CatalogService catalogService(ProductCatalog catalog) {
        return new CatalogService(catalog);
    }

    @Bean
    CartService cartService(CartRepository carts, ProductCatalog catalog, IdGenerator ids) {
        return new CartService(carts, catalog, ids);
    }

    @Bean
    OrderService orderService(CartRepository carts, OrderRepository orders, IdGenerator ids, Clock clock) {
        return new OrderService(carts, orders, ids, clock);
    }
}
