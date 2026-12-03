package com.vivekvarma1.paymentledger;

import org.springframework.boot.SpringApplication;

public class TestPaymentledgerApplication {

	public static void main(String[] args) {
		SpringApplication.from(PaymentledgerApplication::main).with(TestcontainersConfiguration.class).run(args);
	}

}
