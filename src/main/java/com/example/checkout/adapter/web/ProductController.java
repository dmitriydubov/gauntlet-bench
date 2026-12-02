package com.example.checkout.adapter.web;

import com.example.checkout.adapter.web.ApiViews.ProductRequest;
import com.example.checkout.adapter.web.ApiViews.ProductView;
import com.example.checkout.application.CatalogService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/products")
class ProductController {

    private final CatalogService catalog;

    ProductController(CatalogService catalog) {
        this.catalog = catalog;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ProductView create(@RequestBody ProductRequest request) {
        boolean promotional = Boolean.TRUE.equals(request.promotional());
        return ProductView.of(catalog.create(request.sku(), request.name(), request.price(), promotional));
    }

    @GetMapping("/{sku}")
    ProductView get(@PathVariable String sku) {
        return ProductView.of(catalog.get(sku));
    }
}
