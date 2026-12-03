package com.vivekvarma1.paymentledger.auth.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(
        name = "app.auth.otp.enabled",
        havingValue = "true"
)
public class OtpMailSender {

    private final JavaMailSender mailSender;
    private final String from;

    public OtpMailSender(
            JavaMailSender mailSender,
            @Value("${app.auth.otp.from}") String from
    ) {

        if (from.isBlank()) {
            throw new IllegalArgumentException(
                    "OTP sender email must be configured"
            );
        }

        this.mailSender = mailSender;
        this.from = from;
    }

    public void sendOtp(String email, String otp) {

        SimpleMailMessage message = new SimpleMailMessage();

        message.setFrom(from);
        message.setTo(email);
        message.setSubject("Payments Ledger - Login OTP");

        message.setText("""
                Your Payments Ledger verification code is:

                %s

                This code expires in 5 minutes.

                Do not share this code with anyone.

                If you did not request this code, ignore this email.
                """.formatted(otp));

        mailSender.send(message);
    }
}