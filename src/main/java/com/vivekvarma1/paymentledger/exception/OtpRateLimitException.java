package com.vivekvarma1.paymentledger.exception;

public class OtpRateLimitException extends RuntimeException {

    public OtpRateLimitException(String message) {
        super(message);
    }
}