package com.vivekvarma1.paymentledger;

import com.vivekvarma1.paymentledger.deposit.service.DepositService;
import com.vivekvarma1.paymentledger.ledger.repository.LedgerEntryRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.docker.compose.enabled=false",
        "app.razorpay.enabled=false"
})
@Import(TestcontainersConfiguration.class)
class DepositServiceTest {

    @Autowired
    private DepositService depositService;

    @Autowired
    private LedgerEntryRepository entryRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void repeatedCaptureCreditsWalletAndCreatesOutboxEventOnce() {
        UUID userId = UUID.randomUUID();
        UUID walletId = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO app_users (id, email, created_at)
                VALUES (?, ?, CURRENT_TIMESTAMP)
                """, userId, userId + "@example.test");

        jdbc.update("""
                INSERT INTO accounts (id, account_type, user_id, currency, status, created_at)
                VALUES (?, 'WALLET', ?, 'INR', 'ACTIVE', CURRENT_TIMESTAMP)
                """, walletId, userId);

        var deposit = depositService.reserve(userId, walletId, "add-money-1", 50_000);
        String orderId = "order_" + deposit.id();
        String paymentId = "pay_" + deposit.id();
        depositService.attachOrder(deposit.id(), orderId);

        UUID firstId = depositService.completeVerifiedCapture(orderId, paymentId, "INR", 50_000);
        UUID replayId = depositService.completeVerifiedCapture(orderId, paymentId, "INR", 50_000);

        assertThat(replayId).isEqualTo(firstId);
        assertThat(entryRepository.getBalancePaise(walletId))
                .isEqualByComparingTo(BigDecimal.valueOf(50_000));
        assertThat(depositService.findForUser(userId, deposit.id()).status())
                .isEqualTo(DepositService.DepositStatus.COMPLETED);

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM ledger_entries WHERE ledger_transaction_id = ?
                """, Long.class, firstId)).isEqualTo(2L);

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM outbox_events
                WHERE aggregate_id = ? AND event_type = 'DEPOSIT_COMPLETED'
                """, Long.class, deposit.id())).isEqualTo(1L);
    }
}