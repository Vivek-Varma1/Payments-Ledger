package com.vivekvarma1.paymentledger.ledger.service;

import com.vivekvarma1.paymentledger.ledger.entity.LedgerEntry;
import com.vivekvarma1.paymentledger.ledger.entity.LedgerTransaction;
import com.vivekvarma1.paymentledger.ledger.entity.LedgerTransactionType;
import com.vivekvarma1.paymentledger.ledger.repository.LedgerEntryRepository;
import com.vivekvarma1.paymentledger.ledger.repository.LedgerTransactionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(properties = "spring.docker.compose.enabled=false")
class PostingServiceTest {

    private static final long INITIAL_BALANCE_PAISE = 10_000;
    private static final long TRANSFER_AMOUNT_PAISE = 8_000;

    // This UUID matches the EXTERNAL_BANK row seeded by Flyway.
    private static final UUID FUNDING_ACCOUNT_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired
    private PostingService postingService;

    @Autowired
    private LedgerTransactionRepository transactionRepository;

    @Autowired
    private LedgerEntryRepository entryRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Test
    void concurrentTransfersCannotOverspendTheSameWallet() throws Exception {
        UUID senderId = UUID.randomUUID();
        UUID firstRecipientId = UUID.randomUUID();
        UUID secondRecipientId = UUID.randomUUID();

        // Commit the setup before the worker threads start their transactions.
        transactionTemplate.executeWithoutResult(status -> {
            insertWallet(senderId);
            insertWallet(firstRecipientId);
            insertWallet(secondRecipientId);
            fundWallet(senderId);
        });

        long transactionCountBefore = transactionRepository.count();
        long entryCountBefore = entryRepository.count();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);

        boolean firstSucceeded;
        boolean secondSucceeded;

        try {
            Future<LedgerTransaction> first = submitTransfer(
                    workers, ready, start, senderId, firstRecipientId);
            Future<LedgerTransaction> second = submitTransfer(
                    workers, ready, start, senderId, secondRecipientId);

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            firstSucceeded = succeeded(first);
            secondSucceeded = succeeded(second);
        } finally {
            workers.shutdownNow();
        }

        assertThat(List.of(firstSucceeded, secondSucceeded))
                .containsExactlyInAnyOrder(true, false);

        assertBalance(senderId, 2_000);
        assertBalance(firstRecipientId, firstSucceeded ? 8_000 : 0);
        assertBalance(secondRecipientId, secondSucceeded ? 8_000 : 0);

        assertThat(transactionRepository.count()).isEqualTo(transactionCountBefore + 1);
        assertThat(entryRepository.count()).isEqualTo(entryCountBefore + 2);
    }

    private Future<LedgerTransaction> submitTransfer(
            ExecutorService workers,
            CountDownLatch ready,
            CountDownLatch start,
            UUID senderId,
            UUID recipientId
    ) {
        return workers.submit(() -> {
            ready.countDown();
            if (!start.await(15, TimeUnit.SECONDS)) {
                throw new AssertionError("Transfer workers were never released");
            }
            return postingService.postTransfer(senderId, recipientId, TRANSFER_AMOUNT_PAISE);
        });
    }

    private boolean succeeded(Future<LedgerTransaction> transfer) throws Exception {
        try {
            transfer.get(20, TimeUnit.SECONDS);
            return true;
        } catch (ExecutionException exception) {
            assertThat(exception.getCause())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Insufficient funds");
            return false;
        }
    }

    private void insertWallet(UUID accountId) {
        UUID userId = UUID.randomUUID();

        jdbcTemplate.update("""
                INSERT INTO app_users (id, email, created_at)
                VALUES (?, ?, CURRENT_TIMESTAMP)
                """, userId, userId + "@example.test");

        jdbcTemplate.update("""
                INSERT INTO accounts
                    (id, account_type, user_id, currency, status, created_at)
                VALUES (?, 'WALLET', ?, 'INR', 'ACTIVE', CURRENT_TIMESTAMP)
                """, accountId, userId);
    }

    private void fundWallet(UUID walletId) {
        LedgerTransaction deposit = transactionRepository.saveAndFlush(
                new LedgerTransaction(
                        LedgerTransactionType.DEPOSIT,
                        FUNDING_ACCOUNT_ID,
                        walletId,
                        INITIAL_BALANCE_PAISE
                )
        );

        entryRepository.saveAll(List.of(
                new LedgerEntry(deposit.getId(), FUNDING_ACCOUNT_ID, -INITIAL_BALANCE_PAISE),
                new LedgerEntry(deposit.getId(), walletId, INITIAL_BALANCE_PAISE)
        ));
    }

    private void assertBalance(UUID accountId, long expectedPaise) {
        assertThat(entryRepository.getBalancePaise(accountId))
                .isEqualByComparingTo(BigDecimal.valueOf(expectedPaise));
    }
}