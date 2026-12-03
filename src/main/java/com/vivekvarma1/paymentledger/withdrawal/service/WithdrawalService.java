package com.vivekvarma1.paymentledger.withdrawal.service;

import com.vivekvarma1.paymentledger.ledger.entity.LedgerTransaction;
import com.vivekvarma1.paymentledger.ledger.service.PostingService;
import com.vivekvarma1.paymentledger.withdrawal.entity.WithdrawalStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class WithdrawalService {

    private final JdbcTemplate jdbc;
    private final PostingService postingService;

    public WithdrawalService(
            JdbcTemplate jdbc,
            PostingService postingService
    ) {
        this.jdbc = jdbc;
        this.postingService = postingService;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UUID requestWithdrawal(
            UUID userId,
            UUID walletId,
            String idempotencyKey,
            long amountPaise
    ) {

        validateRequest(
                userId,
                walletId,
                idempotencyKey,
                amountPaise
        );

        // Reserve the idempotency key.
        int inserted = jdbc.update("""
                INSERT INTO withdrawal_idempotency (
                    user_id,
                    idempotency_key
                )
                VALUES (?, ?)
                ON CONFLICT (user_id, idempotency_key)
                DO NOTHING
                """,
                userId,
                idempotencyKey
        );

        // A previous request already owns this key.
        if (inserted == 0) {
            return findExistingWithdrawal(
                    userId,
                    walletId,
                    idempotencyKey,
                    amountPaise
            );
        }

        // Debit the wallet using the central posting service.
        LedgerTransaction transaction =
                postingService.postWithdrawal(
                        userId,
                        walletId,
                        amountPaise
                );

        UUID withdrawalId = UUID.randomUUID();

        // Persist withdrawal workflow state.
        jdbc.update("""
                INSERT INTO withdrawals (
                    id,
                    user_id,
                    wallet_id,
                    amount_paise,
                    status,
                    ledger_transaction_id
                )
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                withdrawalId,
                userId,
                walletId,
                amountPaise,
                WithdrawalStatus.PENDING.name(),
                transaction.getId()
        );

        // Link the idempotency key to the original result.
        jdbc.update("""
                UPDATE withdrawal_idempotency
                SET withdrawal_id = ?
                WHERE user_id = ?
                AND idempotency_key = ?
                """,
                withdrawalId,
                userId,
                idempotencyKey
        );

        // Create a durable event for the payout workflow.
        jdbc.update("""
                INSERT INTO outbox_events (
                    id,
                    aggregate_id,
                    event_type,
                    payload
                )
                VALUES (
                    ?,
                    ?,
                    'WITHDRAWAL_REQUESTED',
                    jsonb_build_object(
                        'withdrawalId', CAST(? AS uuid),
                        'walletId', CAST(? AS uuid),
                        'ledgerTransactionId', CAST(? AS uuid),
                        'amountPaise', CAST(? AS bigint),
                        'currency', 'INR'
                    )
                )
                """,
                UUID.randomUUID(),
                withdrawalId,
                withdrawalId,
                walletId,
                transaction.getId(),
                amountPaise
        );

        return withdrawalId;
    }

    private UUID findExistingWithdrawal(
            UUID userId,
            UUID walletId,
            String idempotencyKey,
            long amountPaise
    ) {

        ExistingWithdrawal existing = jdbc.query("""
                SELECT w.id,
                       w.wallet_id,
                       w.amount_paise
                FROM withdrawal_idempotency i
                JOIN withdrawals w
                    ON w.id = i.withdrawal_id
                WHERE i.user_id = ?
                AND i.idempotency_key = ?
                AND w.user_id = i.user_id
                """,
                (rs, rowNum) -> new ExistingWithdrawal(
                        rs.getObject("id", UUID.class),
                        rs.getObject("wallet_id", UUID.class),
                        rs.getLong("amount_paise")
                ),
                userId,
                idempotencyKey
        ).stream()
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Withdrawal result is unavailable"
                ));

        if (!existing.walletId().equals(walletId)
                || existing.amountPaise() != amountPaise) {

            throw new IllegalArgumentException(
                    "Idempotency key was used for a different withdrawal"
            );
        }

        return existing.id();
    }

    private void validateRequest(
            UUID userId,
            UUID walletId,
            String idempotencyKey,
            long amountPaise
    ) {

        if (userId == null || walletId == null) {
            throw new IllegalArgumentException(
                    "User ID and wallet ID are required"
            );
        }

        if (idempotencyKey == null
                || idempotencyKey.isBlank()
                || idempotencyKey.length() > 128) {

            throw new IllegalArgumentException(
                    "Idempotency key must contain 1 to 128 characters"
            );
        }

        if (amountPaise <= 0) {
            throw new IllegalArgumentException(
                    "Withdrawal amount must be positive"
            );
        }
    }

    private record ExistingWithdrawal(
            UUID id,
            UUID walletId,
            long amountPaise
    ) {
    }
}