package com.vivekvarma1.paymentledger.auth.service;

import com.vivekvarma1.paymentledger.exception.OtpRateLimitException;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
@ConditionalOnProperty(
        name = "app.auth.otp.enabled",
        havingValue = "true"
)
public class EmailOtpService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private static final int OTP_TTL_SECONDS = 300;
    private static final int RESEND_COOLDOWN_SECONDS = 60;
    private static final int RATE_LIMIT_SECONDS = 3600;
    private static final int MAX_REQUESTS = 5;
    private static final int MAX_ATTEMPTS = 5;

    private static final DefaultRedisScript<Long> ISSUE_OTP =
            new DefaultRedisScript<>("""
                    if redis.call('EXISTS', KEYS[2]) == 1 then
                        return 0
                    end

                    local count = tonumber(
                        redis.call('GET', KEYS[3]) or '0'
                    )

                    if count >= tonumber(ARGV[6]) then
                        return -1
                    end

                    if count == 0 then
                        redis.call(
                            'SET', KEYS[3], '1',
                            'EX', ARGV[5]
                        )
                    else
                        redis.call('INCR', KEYS[3])
                    end

                    redis.call(
                        'SET', KEYS[2], '1',
                        'EX', ARGV[4]
                    )

                    redis.call(
                        'HSET', KEYS[1],
                        'challengeId', ARGV[1],
                        'digest', ARGV[2],
                        'attempts', '0'
                    )

                    redis.call('EXPIRE', KEYS[1], ARGV[3])

                    return 1
                    """, Long.class);

    private static final DefaultRedisScript<Long> VERIFY_OTP =
            new DefaultRedisScript<>("""
                    if redis.call('EXISTS', KEYS[1]) == 0 then
                        return 0
                    end

                    local stored =
                        redis.call('HGET', KEYS[1], 'digest')

                    if stored == ARGV[1] then
                        redis.call('DEL', KEYS[1])
                        return 1
                    end

                    local attempts = redis.call(
                        'HINCRBY', KEYS[1], 'attempts', 1
                    )

                    if attempts >= tonumber(ARGV[2]) then
                        redis.call('DEL', KEYS[1])
                    end

                    return 0
                    """, Long.class);

    private static final DefaultRedisScript<Long> REVOKE_OTP =
            new DefaultRedisScript<>("""
                    local challengeId = redis.call(
                        'HGET', KEYS[1], 'challengeId'
                    )

                    if challengeId == ARGV[1] then
                        redis.call('DEL', KEYS[1])
                        return 1
                    end

                    return 0
                    """, Long.class);

    private final StringRedisTemplate redis;
    private final OtpMailSender mailSender;
    private final SecretKeySpec secretKey;

    public EmailOtpService(
            StringRedisTemplate redis,
            OtpMailSender mailSender,
            @Value("${app.auth.otp.secret}") String secret
    ) {

        byte[] decodedSecret = Base64.getDecoder().decode(secret);

        if (decodedSecret.length < 32) {
            throw new IllegalArgumentException(
                    "OTP secret must contain at least 32 bytes"
            );
        }

        this.redis = redis;
        this.mailSender = mailSender;
        this.secretKey = new SecretKeySpec(
                decodedSecret,
                "HmacSHA256"
        );
    }

    public void requestOtp(String rawEmail) {

        String email = normalizeEmail(rawEmail);

        String otp = String.format(
                Locale.ROOT,
                "%06d",
                RANDOM.nextInt(1_000_000)
        );

        String challengeId = UUID.randomUUID().toString();

        String digest = otpDigest(email, otp);

        String prefix = redisKeyPrefix(email);

        String challengeKey = prefix + ":challenge";
        String cooldownKey = prefix + ":cooldown";
        String rateLimitKey = prefix + ":requests";

        Long result = redis.execute(
                ISSUE_OTP,
                List.of(
                        challengeKey,
                        cooldownKey,
                        rateLimitKey
                ),
                challengeId,
                digest,
                String.valueOf(OTP_TTL_SECONDS),
                String.valueOf(RESEND_COOLDOWN_SECONDS),
                String.valueOf(RATE_LIMIT_SECONDS),
                String.valueOf(MAX_REQUESTS)
        );

        if (result == null) {
            throw new IllegalStateException(
                    "Unable to issue OTP"
            );
        }

        if (result == 0) {
            throw new OtpRateLimitException(
                    "Please wait before requesting another OTP"
            );
        }

        if (result == -1) {
            throw new OtpRateLimitException(
                    "Too many OTP requests. Please try later"
            );
        }

        try {
            mailSender.sendOtp(email, otp);

        } catch (RuntimeException exception) {

            // Revoke only this challenge if delivery fails.
            // Do not reset the resend or request-rate limits.
            try {
                redis.execute(
                        REVOKE_OTP,
                        List.of(challengeKey),
                        challengeId
                );
            } catch (RuntimeException revokeException) {
                exception.addSuppressed(revokeException);
            }

            throw exception;
        }
    }

    public boolean verifyOtp(
            String rawEmail,
            String otp
    ) {

        String email = normalizeEmail(rawEmail);

        if (otp == null || !otp.matches("[0-9]{6}")) {
            return false;
        }

        String challengeKey =
                redisKeyPrefix(email) + ":challenge";

        Long result = redis.execute(
                VERIFY_OTP,
                List.of(challengeKey),
                otpDigest(email, otp),
                String.valueOf(MAX_ATTEMPTS)
        );

        return Long.valueOf(1).equals(result);
    }

    public String normalizeEmail(String rawEmail) {

        if (rawEmail == null || rawEmail.length() > 254) {
            throw new IllegalArgumentException(
                    "Invalid email address"
            );
        }

        String email = rawEmail
                .strip()
                .toLowerCase(Locale.ROOT);

        if (email.isBlank()
                || email.chars().anyMatch(
                        character -> character <= 32
                                || character >= 127
                )) {

            throw new IllegalArgumentException(
                    "Invalid email address"
            );
        }

        try {
            InternetAddress address =
                    new InternetAddress(email, true);

            address.validate();

            if (!email.equals(address.getAddress())
                    || address.getPersonal() != null) {

                throw new IllegalArgumentException(
                        "Invalid email address"
                );
            }

        } catch (AddressException exception) {
            throw new IllegalArgumentException(
                    "Invalid email address"
            );
        }

        return email;
    }

    String redisKeyPrefix(String normalizedEmail) {

        String identity = hmac("identity:" + normalizedEmail);

        return "paymentledger:otp:{" + identity + "}";
    }

    private String otpDigest(
            String email,
            String otp
    ) {
        return hmac("otp:" + email + ":" + otp);
    }

    private String hmac(String value) {

        try {
            Mac mac = Mac.getInstance("HmacSHA256");

            mac.init(secretKey);

            byte[] digest = mac.doFinal(
                    value.getBytes(StandardCharsets.UTF_8)
            );

            return HexFormat.of().formatHex(digest);

        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException(
                    "OTP cryptographic operation failed",
                    exception
            );
        }
    }
}