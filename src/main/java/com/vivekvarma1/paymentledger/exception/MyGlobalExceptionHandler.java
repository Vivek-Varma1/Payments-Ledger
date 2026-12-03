package com.vivekvarma1.paymentledger.exception;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class MyGlobalExceptionHandler {
    @ExceptionHandler(UnknownRazorpayOrderException.class)
    public ResponseEntity<Void> handleUnknownRazorpayOrder(
            UnknownRazorpayOrderException exception
    ) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    }

}