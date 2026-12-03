package com.vivekvarma1.paymentledger;

import com.vivekvarma1.paymentledger.ledger.repository.LedgerEntryRepository;
import com.vivekvarma1.paymentledger.user.service.UserWalletService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "spring.docker.compose.enabled=false")
@Import(TestcontainersConfiguration.class)
class UserWalletServiceTest {

    @Autowired
    private UserWalletService userWalletService;

    @Autowired
    private LedgerEntryRepository entryRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void concurrentSignupsReturnTheSameUserAndZeroBalanceWallet() throws Exception {
        String email = UUID.randomUUID() + "@example.test";
        CyclicBarrier startTogether = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);

        try {
            var first = workers.submit(() -> {
                startTogether.await(10, TimeUnit.SECONDS);
                return userWalletService.findOrCreateForVerifiedEmail(email);
            });
            var second = workers.submit(() -> {
                startTogether.await(10, TimeUnit.SECONDS);
                return userWalletService.findOrCreateForVerifiedEmail(email);
            });

            var created = first.get(20, TimeUnit.SECONDS);
            assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(created);

            Long walletCount = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*)
                    FROM accounts
                    WHERE user_id = ? AND account_type = 'WALLET'
                    """, Long.class, created.userId());

            assertThat(walletCount).isEqualTo(1L);
            assertThat(entryRepository.getBalancePaise(created.walletId()))
                    .isEqualByComparingTo(BigDecimal.ZERO);
        } finally {
            workers.shutdownNow();
        }
    }
}