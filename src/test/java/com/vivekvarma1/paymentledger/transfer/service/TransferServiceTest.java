package com.vivekvarma1.paymentledger.transfer.service;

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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(properties = "spring.docker.compose.enabled=false")
class TransferServiceTest {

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
    private TransferService transferService;

    @Autowired
    private LedgerTransactionRepository transactionRepository;

    @Autowired
    private LedgerEntryRepository entryRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Test
    void concurrentRetriesPostOnceAndChangedAmountIsRejected() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        UUID recipientId = UUID.randomUUID();
        String key = "transfer-" + UUID.randomUUID();

        transactionTemplate.executeWithoutResult(status -> {
            insertWallet(userId, senderId);
            insertWallet(UUID.randomUUID(), recipientId);

            LedgerTransaction deposit = transactionRepository.saveAndFlush(
                    new LedgerTransaction(
                            LedgerTransactionType.DEPOSIT,
                            FUNDING_ACCOUNT_ID,
                            senderId,
                            20_000
                    )
            );

            entryRepository.saveAll(List.of(
                    new LedgerEntry(deposit.getId(), FUNDING_ACCOUNT_ID, -20_000),
                    new LedgerEntry(deposit.getId(), senderId, 20_000)
            ));
        });

        long headersBefore = transactionRepository.count();
        long entriesBefore = entryRepository.count();

        CyclicBarrier startTogether = new CyclicBarrier(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);

        try {
            var first = workers.submit(() -> {
                startTogether.await(10, TimeUnit.SECONDS);
                return transferService.transfer(userId, key, senderId, recipientId, 8_000);
            });

            var second = workers.submit(() -> {
                startTogether.await(10, TimeUnit.SECONDS);
                return transferService.transfer(userId, key, senderId, recipientId, 8_000);
            });

            UUID firstId = first.get(20, TimeUnit.SECONDS).getId();
            UUID secondId = second.get(20, TimeUnit.SECONDS).getId();
            assertThat(secondId).isEqualTo(firstId);
        } finally {
            workers.shutdownNow();
        }

        assertThatThrownBy(() ->
                transferService.transfer(userId, key, senderId, recipientId, 9_000))
                .isInstanceOf(TransferService.IdempotencyConflictException.class);

        assertThat(transactionRepository.count()).isEqualTo(headersBefore + 1);
        assertThat(entryRepository.count()).isEqualTo(entriesBefore + 2);
        assertThat(entryRepository.getBalancePaise(senderId))
                .isEqualByComparingTo(BigDecimal.valueOf(12_000));
        assertThat(entryRepository.getBalancePaise(recipientId))
                .isEqualByComparingTo(BigDecimal.valueOf(8_000));
    }

    private void insertWallet(UUID userId, UUID walletId) {
        jdbcTemplate.update("""
                INSERT INTO app_users (id, email, created_at)
                VALUES (?, ?, CURRENT_TIMESTAMP)
                """, userId, userId + "@example.test");

        jdbcTemplate.update("""
                INSERT INTO accounts
                    (id, account_type, user_id, currency, status, created_at)
                VALUES (?, 'WALLET', ?, 'INR', 'ACTIVE', CURRENT_TIMESTAMP)
                """, walletId, userId);
    }
}