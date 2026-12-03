package com.vivekvarma1.paymentledger.withdrawal.service;

import com.vivekvarma1.paymentledger.ledger.entity.LedgerTransaction;
import com.vivekvarma1.paymentledger.ledger.service.PostingService;
import com.vivekvarma1.paymentledger.withdrawal.entity.WithdrawalStatus;
import com.vivekvarma1.paymentledger.withdrawal.payout.PayoutOutcome;
import com.vivekvarma1.paymentledger.withdrawal.payout.SimulatedPayoutProvider.PayoutResult;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

@Service
public class WithdrawalSagaState {

    private final JdbcTemplate jdbc;
    private final PostingService postingService;

    public WithdrawalSagaState(
            JdbcTemplate jdbc,
            PostingService postingService
    ) {
        this.jdbc = jdbc;
        this.postingService = postingService;
    }

    // Claim one due withdrawal for processing.
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<UUID> claimNext() {

        return jdbc.query("""
                WITH candidate AS (
                    SELECT id
                    FROM withdrawals
                    WHERE status = 'PENDING'
                    AND next_attempt_at <= CURRENT_TIMESTAMP
                    ORDER BY next_attempt_at, id
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE withdrawals w
                SET next_attempt_at =
                    CURRENT_TIMESTAMP + INTERVAL '30 seconds'
                FROM candidate c
                WHERE w.id = c.id
                RETURNING w.id
                """,
                (rs, rowNum) ->
                        rs.getObject("id", UUID.class)
        ).stream().findFirst();
    }

    public Optional<PendingWithdrawal> loadPending(
            UUID withdrawalId
    ) {
        return jdbc.query("""
                SELECT id, amount_paise
                FROM withdrawals
                WHERE id = ?
                AND status = 'PENDING'
                """,
                (rs, rowNum) -> new PendingWithdrawal(
                        rs.getObject("id", UUID.class),
                        rs.getLong("amount_paise")
                ),
                withdrawalId
        ).stream().findFirst();
    }

    // Only a confirmed terminal provider result can finalize a withdrawal.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void finish(PayoutResult result) {

        if (result.outcome() == PayoutOutcome.PENDING) {
            return;
        }

        WithdrawalRow withdrawal = jdbc.query("""
                SELECT id,
                       wallet_id,
                       amount_paise,
                       status,
                       ledger_transaction_id,
                       payout_reference
                FROM withdrawals
                WHERE id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new WithdrawalRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("wallet_id", UUID.class),
                        rs.getLong("amount_paise"),
                        WithdrawalStatus.valueOf(
                                rs.getString("status")
                        ),
                        rs.getObject(
                                "ledger_transaction_id",
                                UUID.class
                        ),
                        rs.getString("payout_reference")
                ),
                result.withdrawalId()
        ).stream()
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Withdrawal not found"
                ));

        if (withdrawal.amountPaise() != result.amountPaise()) {
            throw new IllegalStateException(
                    "Payout amount mismatch"
            );
        }

        WithdrawalStatus expectedStatus =
                result.outcome() == PayoutOutcome.SUCCEEDED
                        ? WithdrawalStatus.COMPLETED
                        : WithdrawalStatus.COMPENSATED;

        // Repeated finalization must not move money again.
        if (withdrawal.status() != WithdrawalStatus.PENDING) {

            if (withdrawal.status() != expectedStatus
                    || !result.reference().equals(
                            withdrawal.payoutReference()
                    )) {

                throw new IllegalStateException(
                        "Conflicting terminal payout result"
                );
            }

            return;
        }

        if (result.outcome() == PayoutOutcome.SUCCEEDED) {

            jdbc.update("""
                    UPDATE withdrawals
                    SET status = 'COMPLETED',
                        payout_reference = ?,
                        finished_at = CURRENT_TIMESTAMP
                    WHERE id = ?
                    """,
                    result.reference(),
                    withdrawal.id()
            );

            writeEvent(
                    withdrawal,
                    "WITHDRAWAL_COMPLETED",
                    result.reference(),
                    null
            );

            return;
        }

        // Confirmed FAILED payout: restore the original debit.
        LedgerTransaction compensation =
                postingService.postWithdrawalCompensation(
                        withdrawal.walletId(),
                        withdrawal.amountPaise()
                );

        // Link original withdrawal to its reversing transaction.
        jdbc.update("""
                INSERT INTO ledger_reversals (
                    original_transaction_id,
                    reversal_transaction_id
                )
                VALUES (?, ?)
                """,
                withdrawal.ledgerTransactionId(),
                compensation.getId()
        );

        jdbc.update("""
                UPDATE withdrawals
                SET status = 'COMPENSATED',
                    payout_reference = ?,
                    compensation_transaction_id = ?,
                    finished_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """,
                result.reference(),
                compensation.getId(),
                withdrawal.id()
        );

        writeEvent(
                withdrawal,
                "WITHDRAWAL_COMPENSATED",
                result.reference(),
                compensation.getId()
        );
    }

    private void writeEvent(
            WithdrawalRow withdrawal,
            String eventType,
            String payoutReference,
            UUID compensationId
    ) {

        jdbc.update("""
                INSERT INTO outbox_events (
                    id,
                    aggregate_id,
                    event_type,
                    payload
                )
                VALUES (
                    ?, ?, ?,
                    jsonb_build_object(
                        'withdrawalId', CAST(? AS uuid),
                        'walletId', CAST(? AS uuid),
                        'amountPaise', CAST(? AS bigint),
                        'payoutReference', CAST(? AS text),
                        'compensationTransactionId',
                            CAST(? AS uuid),
                        'currency', 'INR'
                    )
                )
                """,
                UUID.randomUUID(),
                withdrawal.id(),
                eventType,
                withdrawal.id(),
                withdrawal.walletId(),
                withdrawal.amountPaise(),
                payoutReference,
                compensationId
        );
    }

    public record PendingWithdrawal(
            UUID id,
            long amountPaise
    ) {
    }

    private record WithdrawalRow(
            UUID id,
            UUID walletId,
            long amountPaise,
            WithdrawalStatus status,
            UUID ledgerTransactionId,
            String payoutReference
    ) {
    }
}