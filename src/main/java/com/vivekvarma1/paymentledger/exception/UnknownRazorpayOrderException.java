package com.vivekvarma1.paymentledger.exception;

public final class UnknownRazorpayOrderException extends RuntimeException {

    public UnknownRazorpayOrderException() {
        super("Razorpay order is not attached to a deposit");
    }
}