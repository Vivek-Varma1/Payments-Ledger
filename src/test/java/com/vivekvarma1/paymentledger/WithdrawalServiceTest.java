package com.vivekvarma1.paymentledger;

import com.vivekvarma1.paymentledger.ledger.repository.LedgerEntryRepository;
import com.vivekvarma1.paymentledger.ledger.service.PostingService;
import com.vivekvarma1.paymentledger.withdrawal.service.WithdrawalService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.docker.compose.enabled=false",
        "app.razorpay.enabled=false",
        "app.razorpay.webhook.enabled=false",
        "app.outbox.enabled=false",
        "app.outbox.consumer-enabled=false"
})
@Import(TestcontainersConfiguration.class)
class WithdrawalServiceTest {

    @Autowired
    private WithdrawalService withdrawalService;

    @Autowired
    private PostingService postingService;

    @Autowired
    private LedgerEntryRepository entryRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void concurrentDuplicateRequestsMustDebitOnlyOnce()
            throws Exception {

        Fixture fixture = createFundedWallet(10_000);

        Callable<UUID> request = () ->
                withdrawalService.requestWithdrawal(
                        fixture.userId(),
                        fixture.walletId(),
                        "withdrawal-key-1",
                        3_000
                );

        List<UUID> results = runConcurrently(
                request,
                request
        );

        // Both requests must return the same withdrawal ID.
        assertThat(results.get(0))
                .isEqualTo(results.get(1));

        UUID withdrawalId = results.getFirst();

        // Rs.100 - Rs.30 = Rs.70.
        assertBalance(fixture.walletId(), 7_000);

        assertWithdrawalCount(fixture.walletId(), 1);
        assertOutboxCount(fixture.walletId(), 1);

        assertThat(jdbc.queryForObject("""
                SELECT status
                FROM withdrawals
                WHERE id = ?
                """,
                String.class,
                withdrawalId
        )).isEqualTo("PENDING");

        // Exactly two entries belong to the withdrawal.
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM ledger_entries
                WHERE ledger_transaction_id = (
                    SELECT ledger_transaction_id
                    FROM withdrawals
                    WHERE id = ?
                )
                """,
                Long.class,
                withdrawalId
        )).isEqualTo(2L);

        // Same key with a different amount must fail.
        assertThatThrownBy(() ->
                withdrawalService.requestWithdrawal(
                        fixture.userId(),
                        fixture.walletId(),
                        "withdrawal-key-1",
                        4_000
                )
        )
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("different withdrawal");

        assertBalance(fixture.walletId(), 7_000);
        assertWithdrawalCount(fixture.walletId(), 1);
        assertLedgerBalanced();
    }

    @Test
    void concurrentWithdrawalsMustNotOverspendWallet()
            throws Exception {

        Fixture fixture = createFundedWallet(10_000);

        List<Optional<UUID>> results = runConcurrently(
                () -> attemptWithdrawal(fixture, "withdrawal-A"),
                () -> attemptWithdrawal(fixture, "withdrawal-B")
        );

        long successfulWithdrawals = results.stream()
                .filter(Optional::isPresent)
                .count();

        assertThat(successfulWithdrawals).isEqualTo(1L);

        // Only one Rs.80 withdrawal should succeed.
        assertBalance(fixture.walletId(), 2_000);

        assertWithdrawalCount(fixture.walletId(), 1);
        assertOutboxCount(fixture.walletId(), 1);

        // The failed withdrawal must roll back its key reservation.
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM withdrawal_idempotency
                WHERE user_id = ?
                """,
                Long.class,
                fixture.userId()
        )).isEqualTo(1L);

        assertLedgerBalanced();
    }

    private Optional<UUID> attemptWithdrawal(
            Fixture fixture,
            String key
    ) {
        try {
            return Optional.of(
                    withdrawalService.requestWithdrawal(
                            fixture.userId(),
                            fixture.walletId(),
                            key,
                            8_000
                    )
            );
        } catch (IllegalStateException exception) {

            assertThat(exception.getMessage())
                    .contains("Insufficient funds");

            return Optional.empty();
        }
    }

    private Fixture createFundedWallet(long amountPaise) {

        return transactionTemplate.execute(status -> {

            UUID userId = UUID.randomUUID();
            UUID walletId = UUID.randomUUID();

            jdbc.update("""
                    INSERT INTO app_users (
                        id,
                        email,
                        created_at
                    )
                    VALUES (?, ?, CURRENT_TIMESTAMP)
                    """,
                    userId,
                    userId + "@example.test"
            );

            jdbc.update("""
                    INSERT INTO accounts (
                        id,
                        user_id,
                        account_type,
                        currency,
                        status,
                        created_at
                    )
                    VALUES (
                        ?, ?, 'WALLET', 'INR',
                        'ACTIVE', CURRENT_TIMESTAMP
                    )
                    """,
                    walletId,
                    userId
            );

            postingService.postDeposit(
                    walletId,
                    amountPaise
            );

            return new Fixture(
                    userId,
                    walletId
            );
        });
    }

    private <T> List<T> runConcurrently(
            Callable<T> first,
            Callable<T> second
    ) throws Exception {

        var executor = Executors.newFixedThreadPool(2);

        CountDownLatch start = new CountDownLatch(1);

        try {
            var firstFuture = executor.submit(() -> {
                start.await();
                return first.call();
            });

            var secondFuture = executor.submit(() -> {
                start.await();
                return second.call();
            });

            start.countDown();

            return List.of(
                    firstFuture.get(15, TimeUnit.SECONDS),
                    secondFuture.get(15, TimeUnit.SECONDS)
            );

        } finally {
            executor.shutdownNow();
        }
    }

    private void assertBalance(
            UUID walletId,
            long expectedPaise
    ) {
        assertThat(entryRepository.getBalancePaise(walletId))
                .isEqualByComparingTo(
                        BigDecimal.valueOf(expectedPaise)
                );
    }

    private void assertWithdrawalCount(
            UUID walletId,
            long expected
    ) {
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM withdrawals
                WHERE wallet_id = ?
                """,
                Long.class,
                walletId
        )).isEqualTo(expected);
    }

    private void assertOutboxCount(
            UUID walletId,
            long expected
    ) {
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM outbox_events o
                JOIN withdrawals w
                    ON w.id = o.aggregate_id
                WHERE w.wallet_id = ?
                AND o.event_type = 'WITHDRAWAL_REQUESTED'
                """,
                Long.class,
                walletId
        )).isEqualTo(expected);
    }

    private void assertLedgerBalanced() {
        assertThat(jdbc.queryForObject("""
                SELECT COALESCE(SUM(signed_amount_paise), 0)
                FROM ledger_entries
                """,
                BigDecimal.class
        )).isEqualByComparingTo(BigDecimal.ZERO);
    }

    private record Fixture(
            UUID userId,
            UUID walletId
    ) {
    }
}