package com.vivekvarma1.paymentledger.deposit.service;

import com.vivekvarma1.paymentledger.account.entity.Account;
import com.vivekvarma1.paymentledger.account.entity.AccountStatus;
import com.vivekvarma1.paymentledger.account.entity.AccountType;
import com.vivekvarma1.paymentledger.account.entity.Currency;
import com.vivekvarma1.paymentledger.account.repository.AccountRepository;
import com.vivekvarma1.paymentledger.exception.UnknownRazorpayOrderException;
import com.vivekvarma1.paymentledger.ledger.entity.LedgerTransaction;
import com.vivekvarma1.paymentledger.ledger.service.PostingService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class DepositService {

    private static final RowMapper<Deposit> DEPOSIT_ROW = (rs, rowNum) -> new Deposit(
            rs.getObject("id", UUID.class),
            rs.getObject("wallet_id", UUID.class),
            rs.getLong("amount_paise"),
            DepositStatus.valueOf(rs.getString("status")),
            rs.getString("razorpay_order_id"),
            rs.getString("razorpay_payment_id"),
            rs.getObject("ledger_transaction_id", UUID.class)
    );

    private final JdbcTemplate jdbc;
    private final AccountRepository accountRepository;
    private final PostingService postingService;

    public DepositService(
            JdbcTemplate jdbc,
            AccountRepository accountRepository,
            PostingService postingService
    ) {
        this.jdbc = jdbc;
        this.accountRepository = accountRepository;
        this.postingService = postingService;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Deposit reserve(UUID userId, UUID walletId, String key, long amountPaise) {
        if (userId == null || walletId == null) {
            throw new IllegalArgumentException("User ID and wallet ID are required");
        }
        requireText(key, 128, "Idempotency key");
        if (amountPaise < 100) {
            throw new IllegalArgumentException("Minimum deposit is 100 paise");
        }

        Account wallet = accountRepository.findById(walletId)
                .orElseThrow(() -> new IllegalArgumentException("Wallet is unavailable"));
        if (!userId.equals(wallet.getUserId())
                || wallet.getType() != AccountType.WALLET
                || wallet.getCurrency() != Currency.INR) {
            throw new IllegalArgumentException("Wallet is unavailable");
        }

        int inserted = jdbc.update("""
                INSERT INTO deposits (id, user_id, wallet_id, idempotency_key, amount_paise, status)
                VALUES (?, ?, ?, ?, ?, 'CREATING_ORDER')
                ON CONFLICT (user_id, idempotency_key) DO NOTHING
                """, UUID.randomUUID(), userId, walletId, key, amountPaise);

        if (inserted == 1 && wallet.getStatus() != AccountStatus.ACTIVE) {
            throw new IllegalStateException("Wallet must be active to start a deposit");
        }

        Deposit deposit = jdbc.queryForObject("""
                SELECT * FROM deposits
                WHERE user_id = ? AND idempotency_key = ?
                """, DEPOSIT_ROW, userId, key);

        if (!deposit.walletId().equals(walletId) || deposit.amountPaise() != amountPaise) {
            throw new IllegalArgumentException("Idempotency key was used for a different deposit");
        }

        return deposit;
    }
    public Deposit findForUser(UUID userId, UUID depositId) {
        if (userId == null || depositId == null) {
            throw new IllegalArgumentException("User ID and deposit ID are required");
        }

        return jdbc.query("""
            SELECT * FROM deposits
            WHERE id = ? AND user_id = ?
            """, DEPOSIT_ROW, depositId, userId)
                .stream()
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Deposit is unavailable"));
    }
    @Transactional
    public void attachOrder(UUID depositId, String orderId) {
        if (depositId == null) {
            throw new IllegalArgumentException("Deposit ID is required");
        }
        requireText(orderId, 100, "Razorpay order ID");

        int updated = jdbc.update("""
                UPDATE deposits
                SET razorpay_order_id = ?, status = 'PENDING'
                WHERE id = ? AND status = 'CREATING_ORDER'
                """, orderId, depositId);

        if (updated == 0) {
            Deposit existing = jdbc.query("""
                    SELECT * FROM deposits WHERE id = ?
                    """, DEPOSIT_ROW, depositId)
                    .stream()
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Deposit not found"));

            if (!orderId.equals(existing.razorpayOrderId())) {
                throw new IllegalStateException("Deposit is bound to a different Razorpay order");
            }
        }
    }

    // Only call this from the Razorpay integration after verifying capture.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UUID completeVerifiedCapture(
            String orderId, String paymentId, String currency, long capturedPaise
    ) {
        requireText(orderId, 100, "Razorpay order ID");
        requireText(paymentId, 100, "Razorpay payment ID");

//        Deposit deposit = jdbc.query("""
//                SELECT * FROM deposits
//                WHERE razorpay_order_id = ?
//                FOR UPDATE
//                """, DEPOSIT_ROW, orderId)
//                .stream()
//                .findFirst()
//                .orElseThrow(() -> new IllegalArgumentException("Unknown Razorpay order"));
        Deposit deposit = jdbc.query("""
        SELECT * FROM deposits
        WHERE razorpay_order_id = ?
        FOR UPDATE
        """, DEPOSIT_ROW, orderId)
                .stream()
                .findFirst()
                .orElseThrow(UnknownRazorpayOrderException::new);

        if (!"INR".equals(currency) || deposit.amountPaise() != capturedPaise) {
            throw new IllegalArgumentException("Captured amount or currency does not match deposit");
        }

        if (deposit.status() == DepositStatus.COMPLETED) {
            if (!paymentId.equals(deposit.razorpayPaymentId())) {
                throw new IllegalStateException("Deposit was completed by a different payment");
            }
            return deposit.ledgerTransactionId();
        }

        LedgerTransaction transaction = postingService.postDeposit(
                deposit.walletId(), deposit.amountPaise());

        jdbc.update("""
                UPDATE deposits
                SET status = 'COMPLETED',
                    razorpay_payment_id = ?,
                    ledger_transaction_id = ?,
                    completed_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """, paymentId, transaction.getId(), deposit.id());

        jdbc.update("""
                INSERT INTO outbox_events (id, aggregate_id, event_type, payload)
                VALUES (?, ?, 'DEPOSIT_COMPLETED',
                    jsonb_build_object(
                        'depositId', CAST(? AS uuid),
                        'walletId', CAST(? AS uuid),
                        'ledgerTransactionId', CAST(? AS uuid),
                        'amountPaise', CAST(? AS bigint),
                        'currency', 'INR'
                    ))
                """, UUID.randomUUID(), deposit.id(), deposit.id(), deposit.walletId(),
                transaction.getId(), deposit.amountPaise());

        return transaction.getId();
    }

    private void requireText(String value, int maxLength, String name) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException(name + " must contain 1 to " + maxLength + " characters");
        }
    }

    public enum DepositStatus {
        CREATING_ORDER,
        PENDING,
        COMPLETED
    }

    public record Deposit(
            UUID id,
            UUID walletId,
            long amountPaise,
            DepositStatus status,
            String razorpayOrderId,
            String razorpayPaymentId,
            UUID ledgerTransactionId
    ) {
    }
}