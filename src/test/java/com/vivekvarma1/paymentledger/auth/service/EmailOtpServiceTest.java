package com.vivekvarma1.paymentledger.auth.service;

import com.vivekvarma1.paymentledger.exception.OtpRateLimitException;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@Testcontainers
class EmailOtpServiceTest {

    @Container
    static final GenericContainer<?> redisContainer =
            new GenericContainer<>(
                    DockerImageName.parse("redis:7.4-alpine")
            ).withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redis;

    private EmailOtpService otpService;
    private OtpMailSender mailSender;

    private AtomicReference<String> deliveredOtp;

    @BeforeAll
    static void initializeRedis() {

        connectionFactory = new LettuceConnectionFactory(
                redisContainer.getHost(),
                redisContainer.getMappedPort(6379)
        );

        connectionFactory.afterPropertiesSet();

        redis = new StringRedisTemplate(connectionFactory);
    }

    @AfterAll
    static void closeRedisConnection() {

        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @BeforeEach
    void setUp() {

        deliveredOtp = new AtomicReference<>();

        mailSender = mock(OtpMailSender.class);

        doAnswer(invocation -> {

            deliveredOtp.set(
                    invocation.getArgument(1, String.class)
            );

            return null;

        }).when(mailSender).sendOtp(
                anyString(),
                anyString()
        );

        // Deterministic secret for tests only.
        String testSecret =
                Base64.getEncoder().encodeToString(
                        new byte[32]
                );

        otpService = new EmailOtpService(
                redis,
                mailSender,
                testSecret
        );
    }

    @Test
    void concurrentVerificationMustConsumeOtpOnlyOnce()
            throws Exception {

        String email = randomEmail();

        otpService.requestOtp(email);

        String otp = deliveredOtp.get();

        assertThat(otp).matches("[0-9]{6}");

        String challengeKey =
                otpService.redisKeyPrefix(email)
                        + ":challenge";

        // OTP should have a five-minute TTL.
        assertThat(redis.getExpire(challengeKey))
                .isBetween(1L, 300L);

        // Redis must not store the plaintext OTP.
        assertThat(
                redis.opsForHash().get(
                        challengeKey,
                        "digest"
                )
        ).isNotEqualTo(otp);

        var executor = Executors.newFixedThreadPool(2);

        CountDownLatch start = new CountDownLatch(1);

        try {
            var first = executor.submit(() -> {

                start.await();

                return otpService.verifyOtp(
                        email,
                        otp
                );
            });

            var second = executor.submit(() -> {

                start.await();

                return otpService.verifyOtp(
                        email,
                        otp
                );
            });

            start.countDown();

            boolean firstResult =
                    first.get(10, TimeUnit.SECONDS);

            boolean secondResult =
                    second.get(10, TimeUnit.SECONDS);

            // Exactly one request must succeed.
            assertThat(firstResult)
                    .isNotEqualTo(secondResult);

        } finally {
            executor.shutdownNow();
        }

        // Further replay must fail.
        assertThat(
                otpService.verifyOtp(email, otp)
        ).isFalse();

        assertThat(redis.hasKey(challengeKey))
                .isFalse();
    }

    @Test
    void fifthIncorrectAttemptMustInvalidateOtp() {

        String email = randomEmail();

        otpService.requestOtp(email);

        String actualOtp = deliveredOtp.get();

        String wrongOtp = actualOtp.equals("000000")
                ? "111111"
                : "000000";

        for (int attempt = 0; attempt < 5; attempt++) {

            assertThat(
                    otpService.verifyOtp(email, wrongOtp)
            ).isFalse();
        }

        // Even the original correct OTP must now fail.
        assertThat(
                otpService.verifyOtp(email, actualOtp)
        ).isFalse();

        String challengeKey =
                otpService.redisKeyPrefix(email)
                        + ":challenge";

        assertThat(redis.hasKey(challengeKey))
                .isFalse();
    }

    @Test
    void mustEnforceResendCooldownAndHourlyRequestLimit() {

        String email = randomEmail();

        otpService.requestOtp(email);

        // Immediate resend must fail.
        assertThatThrownBy(() ->
                otpService.requestOtp(email)
        )
                .isInstanceOf(OtpRateLimitException.class)
                .hasMessageContaining("wait");

        String cooldownKey =
                otpService.redisKeyPrefix(email)
                        + ":cooldown";

        assertThat(redis.getExpire(cooldownKey))
                .isBetween(1L, 60L);

        // Remove cooldown directly in the test to avoid
        // waiting 60 seconds between every request.
        for (int i = 0; i < 4; i++) {

            redis.delete(cooldownKey);

            otpService.requestOtp(email);
        }

        redis.delete(cooldownKey);

        // Sixth request exceeds the hourly limit.
        assertThatThrownBy(() ->
                otpService.requestOtp(email)
        )
                .isInstanceOf(OtpRateLimitException.class)
                .hasMessageContaining("Too many");

        verify(mailSender, times(5))
                .sendOtp(anyString(), anyString());
    }

    private String randomEmail() {

        return UUID.randomUUID() + "@example.test";
    }
}