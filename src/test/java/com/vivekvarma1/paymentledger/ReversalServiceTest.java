package com.vivekvarma1.paymentledger;

import com.vivekvarma1.paymentledger.ledger.repository.LedgerEntryRepository;
import com.vivekvarma1.paymentledger.ledger.service.ReversalService;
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
import java.util.concurrent.Future;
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
class ReversalServiceTest {

    private static final UUID EXTERNAL_BANK =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Autowired
    private ReversalService reversalService;

    @Autowired
    private LedgerEntryRepository entryRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Test
    void concurrentReversalsMustCompensateOnlyOnce() throws Exception {

        // Alice and Bob both start with Rs.100.
        Fixture fixture = createFixture(10_000, 10_000, false);

        assertBalance(fixture.alice(), 2_000);
        assertBalance(fixture.bob(), 18_000);

        var executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);

        UUID reversalId;

        try {
            Future<UUID> first = executor.submit(() -> {
                start.await();
                return reversalService.reverseTransfer(
                        fixture.originalTransactionId()
                );
            });

            Future<UUID> second = executor.submit(() -> {
                start.await();
                return reversalService.reverseTransfer(
                        fixture.originalTransactionId()
                );
            });

            // Allow both requests to start.
            start.countDown();

            reversalId = first.get(15, TimeUnit.SECONDS);
            UUID secondReversalId =
                    second.get(15, TimeUnit.SECONDS);

            assertThat(secondReversalId).isEqualTo(reversalId);

        } finally {
            executor.shutdownNow();
        }

        // Both wallets must return to their original balances.
        assertBalance(fixture.alice(), 10_000);
        assertBalance(fixture.bob(), 10_000);

        // Original transaction must still exist.
        assertThat(jdbc.queryForObject("""
                SELECT transaction_type
                FROM ledger_transactions
                WHERE id = ?
                """, String.class,
                fixture.originalTransactionId()
        )).isEqualTo("TRANSFER");

        // Original ledger entries must remain unchanged.
        assertEntry(
                fixture.originalTransactionId(),
                fixture.alice(),
                -8_000
        );

        assertEntry(
                fixture.originalTransactionId(),
                fixture.bob(),
                8_000
        );

        // Reversal has equal and opposite entries.
        assertEntry(reversalId, fixture.alice(), 8_000);
        assertEntry(reversalId, fixture.bob(), -8_000);

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM ledger_entries
                WHERE ledger_transaction_id = ?
                """, Long.class, reversalId
        )).isEqualTo(2L);

        // Exactly one reversal relationship.
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM ledger_reversals
                WHERE original_transaction_id = ?
                """, Long.class,
                fixture.originalTransactionId()
        )).isEqualTo(1L);

        // Exactly one outbox event.
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM outbox_events
                WHERE aggregate_id = ?
                AND event_type = 'TRANSFER_REVERSED'
                """, Long.class, reversalId
        )).isEqualTo(1L);

        assertLedgerBalanced();
    }

    @Test
    void reversalMustFailWhenRecipientHasSpentTheMoney() {

        Fixture fixture = createFixture(10_000, 0, true);

        // Bob received Rs.80 and then transferred it back.
        assertBalance(fixture.alice(), 10_000);
        assertBalance(fixture.bob(), 0);

        Long reversalsBefore = countReversals();

        Long eventsBefore = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM outbox_events
                WHERE event_type = 'TRANSFER_REVERSED'
                """, Long.class);

        assertThatThrownBy(() ->
                reversalService.reverseTransfer(
                        fixture.originalTransactionId()
                )
        )
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Insufficient funds");

        // Failed reversal must not change either balance.
        assertBalance(fixture.alice(), 10_000);
        assertBalance(fixture.bob(), 0);

        assertThat(countReversals()).isEqualTo(reversalsBefore);

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM ledger_reversals
                WHERE original_transaction_id = ?
                """, Long.class,
                fixture.originalTransactionId()
        )).isZero();

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM outbox_events
                WHERE event_type = 'TRANSFER_REVERSED'
                """, Long.class
        )).isEqualTo(eventsBefore);

        assertLedgerBalanced();
    }

    private Fixture createFixture(
            long aliceBalance,
            long bobBalance,
            boolean bobSpendsMoney
    ) {
        return transactionTemplate.execute(status -> {

            UUID alice = createWallet();
            UUID bob = createWallet();

            if (aliceBalance > 0) {
                seedPosting(
                        "DEPOSIT",
                        EXTERNAL_BANK,
                        alice,
                        aliceBalance
                );
            }

            if (bobBalance > 0) {
                seedPosting(
                        "DEPOSIT",
                        EXTERNAL_BANK,
                        bob,
                        bobBalance
                );
            }

            UUID originalTransactionId = seedPosting(
                    "TRANSFER",
                    alice,
                    bob,
                    8_000
            );

            if (bobSpendsMoney) {
                seedPosting(
                        "TRANSFER",
                        bob,
                        alice,
                        8_000
                );
            }

            return new Fixture(
                    alice,
                    bob,
                    originalTransactionId
            );
        });
    }

    private UUID createWallet() {

        UUID userId = UUID.randomUUID();
        UUID walletId = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO app_users (id, email, created_at)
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

        return walletId;
    }

    // Test fixture only. Never use this to post production money.
    private UUID seedPosting(
            String type,
            UUID source,
            UUID destination,
            long amountPaise
    ) {

        UUID transactionId = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO ledger_transactions (
                    id,
                    transaction_type,
                    source_account_id,
                    destination_account_id,
                    amount_paise,
                    created_at
                )
                VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                """,
                transactionId,
                type,
                source,
                destination,
                amountPaise
        );

        jdbc.update("""
                INSERT INTO ledger_entries (
                    id,
                    ledger_transaction_id,
                    account_id,
                    signed_amount_paise
                )
                VALUES (?, ?, ?, ?), (?, ?, ?, ?)
                """,
                UUID.randomUUID(),
                transactionId,
                source,
                -amountPaise,
                UUID.randomUUID(),
                transactionId,
                destination,
                amountPaise
        );

        return transactionId;
    }

    private void assertBalance(UUID walletId, long expectedPaise) {
        assertThat(entryRepository.getBalancePaise(walletId))
                .isEqualByComparingTo(
                        BigDecimal.valueOf(expectedPaise)
                );
    }

    private void assertEntry(
            UUID transactionId,
            UUID accountId,
            long expectedPaise
    ) {
        assertThat(jdbc.queryForObject("""
                SELECT signed_amount_paise
                FROM ledger_entries
                WHERE ledger_transaction_id = ?
                AND account_id = ?
                """,
                Long.class,
                transactionId,
                accountId
        )).isEqualTo(expectedPaise);
    }

    private Long countReversals() {
        return jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM ledger_reversals
                """, Long.class);
    }

    private void assertLedgerBalanced() {
        assertThat(jdbc.queryForObject("""
                SELECT COALESCE(SUM(signed_amount_paise), 0)
                FROM ledger_entries
                """, BigDecimal.class
        )).isEqualByComparingTo(BigDecimal.ZERO);
    }

    private record Fixture(
            UUID alice,
            UUID bob,
            UUID originalTransactionId
    ) {
    }
}