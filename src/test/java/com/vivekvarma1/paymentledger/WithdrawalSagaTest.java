package com.vivekvarma1.paymentledger;

import com.vivekvarma1.paymentledger.ledger.repository.LedgerEntryRepository;
import com.vivekvarma1.paymentledger.ledger.service.PostingService;
import com.vivekvarma1.paymentledger.withdrawal.payout.PayoutOutcome;
import com.vivekvarma1.paymentledger.withdrawal.payout.SimulatedPayoutProvider;
import com.vivekvarma1.paymentledger.withdrawal.service.WithdrawalSaga;
import com.vivekvarma1.paymentledger.withdrawal.service.WithdrawalSagaState;
import com.vivekvarma1.paymentledger.withdrawal.service.WithdrawalService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.docker.compose.enabled=false",
        "app.razorpay.enabled=false",
        "app.razorpay.webhook.enabled=false",
        "app.outbox.enabled=false",
        "app.outbox.consumer-enabled=false",
        "app.withdrawal.saga.enabled=false"
})
@Import(TestcontainersConfiguration.class)
class WithdrawalSagaTest {

    @Autowired
    private WithdrawalService withdrawalService;

    @Autowired
    private WithdrawalSaga saga;

    @Autowired
    private WithdrawalSagaState sagaState;

    @Autowired
    private SimulatedPayoutProvider payoutProvider;

    @Autowired
    private PostingService postingService;

    @Autowired
    private LedgerEntryRepository entryRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void mustRecoverWhenPayoutSucceededBeforeApplicationCrash() {

        Fixture fixture = createWithdrawal();

        assertBalance(fixture.walletId(), 7_000);
        assertStatus(fixture.withdrawalId(), "PENDING");

        // Provider commits independently.
        // Simulate a crash before local finalization.
        payoutProvider.submitOrGet(
                fixture.withdrawalId(),
                3_000,
                PayoutOutcome.SUCCEEDED
        );

        assertStatus(fixture.withdrawalId(), "PENDING");

        // Retry after recovery.
        // Existing successful provider outcome must be preserved.
        saga.process(
                fixture.withdrawalId(),
                PayoutOutcome.FAILED
        );

        assertStatus(fixture.withdrawalId(), "COMPLETED");
        assertBalance(fixture.walletId(), 7_000);

        // Another retry must not debit again.
        saga.process(
                fixture.withdrawalId(),
                PayoutOutcome.SUCCEEDED
        );

        assertPayoutCount(fixture.withdrawalId(), 1);

        assertEventCount(
                fixture.withdrawalId(),
                "WITHDRAWAL_COMPLETED",
                1
        );

        assertEventCount(
                fixture.withdrawalId(),
                "WITHDRAWAL_COMPENSATED",
                0
        );

        assertLedgerBalanced();
    }

    @Test
    void concurrentFailedPayoutsMustCompensateOnlyOnce()
            throws Exception {

        Fixture fixture = createWithdrawal();

        assertBalance(fixture.walletId(), 7_000);

        var executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);

        try {
            var first = executor.submit(() -> {
                start.await();

                saga.process(
                        fixture.withdrawalId(),
                        PayoutOutcome.FAILED
                );

                return null;
            });

            var second = executor.submit(() -> {
                start.await();

                saga.process(
                        fixture.withdrawalId(),
                        PayoutOutcome.FAILED
                );

                return null;
            });

            start.countDown();

            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);

        } finally {
            executor.shutdownNow();
        }

        assertStatus(
                fixture.withdrawalId(),
                "COMPENSATED"
        );

        // Original Rs.100 balance must be restored.
        assertBalance(fixture.walletId(), 10_000);

        assertPayoutCount(fixture.withdrawalId(), 1);

        UUID compensationId = jdbc.queryForObject("""
                SELECT compensation_transaction_id
                FROM withdrawals
                WHERE id = ?
                """,
                UUID.class,
                fixture.withdrawalId()
        );

        assertThat(compensationId).isNotNull();

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM ledger_reversals
                WHERE original_transaction_id = (
                    SELECT ledger_transaction_id
                    FROM withdrawals
                    WHERE id = ?
                )
                AND reversal_transaction_id = ?
                """,
                Long.class,
                fixture.withdrawalId(),
                compensationId
        )).isEqualTo(1L);

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM ledger_entries
                WHERE ledger_transaction_id = ?
                """,
                Long.class,
                compensationId
        )).isEqualTo(2L);

        assertEventCount(
                fixture.withdrawalId(),
                "WITHDRAWAL_COMPENSATED",
                1
        );

        assertEventCount(
                fixture.withdrawalId(),
                "WITHDRAWAL_COMPLETED",
                0
        );

        assertLedgerBalanced();
    }

    @Test
    void unresolvedPayoutMustNotRefundUntilConfirmed() {

        Fixture fixture = createWithdrawal();

        // Claim the pending withdrawal.
        assertThat(sagaState.claimNext())
                .contains(fixture.withdrawalId());

        // The retry lease prevents immediate reclamation.
        assertThat(sagaState.claimNext()).isEmpty();

        saga.process(
                fixture.withdrawalId(),
                PayoutOutcome.PENDING
        );

        assertStatus(fixture.withdrawalId(), "PENDING");
        assertBalance(fixture.walletId(), 7_000);

        assertEventCount(
                fixture.withdrawalId(),
                "WITHDRAWAL_COMPENSATED",
                0
        );

        // Simulated provider subsequently confirms failure.
        saga.process(
                fixture.withdrawalId(),
                PayoutOutcome.FAILED
        );

        assertStatus(
                fixture.withdrawalId(),
                "COMPENSATED"
        );

        assertBalance(fixture.walletId(), 10_000);
        assertPayoutCount(fixture.withdrawalId(), 1);

        assertEventCount(
                fixture.withdrawalId(),
                "WITHDRAWAL_COMPENSATED",
                1
        );

        assertLedgerBalanced();
    }

    private Fixture createWithdrawal() {

        UUID userId = UUID.randomUUID();
        UUID walletId = UUID.randomUUID();

        transactionTemplate.executeWithoutResult(status -> {

            jdbc.update("""
                    INSERT INTO app_users (
                        id, email, created_at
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
                    10_000
            );
        });

        UUID withdrawalId =
                withdrawalService.requestWithdrawal(
                        userId,
                        walletId,
                        UUID.randomUUID().toString(),
                        3_000
                );

        return new Fixture(
                walletId,
                withdrawalId
        );
    }

    private void assertStatus(
            UUID withdrawalId,
            String expected
    ) {
        assertThat(jdbc.queryForObject("""
                SELECT status
                FROM withdrawals
                WHERE id = ?
                """,
                String.class,
                withdrawalId
        )).isEqualTo(expected);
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

    private void assertPayoutCount(
            UUID withdrawalId,
            long expected
    ) {
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM simulated_payouts
                WHERE withdrawal_id = ?
                """,
                Long.class,
                withdrawalId
        )).isEqualTo(expected);
    }

    private void assertEventCount(
            UUID withdrawalId,
            String eventType,
            long expected
    ) {
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM outbox_events
                WHERE aggregate_id = ?
                AND event_type = ?
                """,
                Long.class,
                withdrawalId,
                eventType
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
            UUID walletId,
            UUID withdrawalId
    ) {
    }
}