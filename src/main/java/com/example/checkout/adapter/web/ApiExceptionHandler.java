package com.example.checkout.adapter.web;

import com.example.checkout.adapter.web.ApiViews.ErrorView;
import com.example.checkout.application.CheckoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Turns a refused request into {@code {"error": ..., "detail": ...}} with the status of its kind.
 */
@RestControllerAdvice
class ApiExceptionHandler {

    @ExceptionHandler(CheckoutException.class)
    ResponseEntity<ErrorView> refused(CheckoutException e) {
        return ResponseEntity.status(status(e.kind())).body(new ErrorView(e.code(), e.detail()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ErrorView> unreadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest().body(new ErrorView("VALIDATION", "body"));
    }

    private static HttpStatus status(CheckoutException.Kind kind) {
        return switch (kind) {
            case INVALID -> HttpStatus.BAD_REQUEST;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case CONFLICT -> HttpStatus.CONFLICT;
            case UNPROCESSABLE -> HttpStatus.UNPROCESSABLE_CONTENT;
        };
    }
}
