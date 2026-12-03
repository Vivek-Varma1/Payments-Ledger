package com.vivekvarma1.paymentledger.ledger.service;

import com.vivekvarma1.paymentledger.ledger.entity.LedgerTransaction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
public class ReversalService {

    private final JdbcTemplate jdbc;
    private final PostingService postingService;

    public ReversalService(
            JdbcTemplate jdbc,
            PostingService postingService
    ) {
        this.jdbc = jdbc;
        this.postingService = postingService;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UUID reverseTransfer(UUID originalTransactionId) {

        if (originalTransactionId == null) {
            throw new IllegalArgumentException(
                    "Original transaction ID is required"
            );
        }

        // Serialize reversal requests for the same original transaction.
        OriginalTransaction original = jdbc.query("""
                SELECT transaction_type,
                       source_account_id,
                       destination_account_id,
                       amount_paise
                FROM ledger_transactions
                WHERE id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new OriginalTransaction(
                        rs.getString("transaction_type"),
                        rs.getObject("source_account_id", UUID.class),
                        rs.getObject("destination_account_id", UUID.class),
                        rs.getLong("amount_paise")
                ),
                originalTransactionId
        ).stream()
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Original transaction not found"
                ));

        if (!"TRANSFER".equals(original.type())) {
            throw new IllegalArgumentException(
                    "Only wallet transfers can be reversed"
            );
        }

        // Idempotency: return the reversal if it already exists.
        List<UUID> existingReversals = jdbc.query("""
                SELECT reversal_transaction_id
                FROM ledger_reversals
                WHERE original_transaction_id = ?
                """,
                (rs, rowNum) ->
                        rs.getObject("reversal_transaction_id", UUID.class),
                originalTransactionId
        );

        if (!existingReversals.isEmpty()) {
            return existingReversals.getFirst();
        }

        // Reverse the direction of the original transfer.
        LedgerTransaction reversal =
                postingService.postTransferReversal(
                        original.destinationAccountId(),
                        original.sourceAccountId(),
                        original.amountPaise()
                );

        UUID reversalId = reversal.getId();

        // Link the original transaction with its compensation.
        jdbc.update("""
                INSERT INTO ledger_reversals (
                    original_transaction_id,
                    reversal_transaction_id
                )
                VALUES (?, ?)
                """,
                originalTransactionId,
                reversalId
        );

        // Save the event in the same database transaction.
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
                    'TRANSFER_REVERSED',
                    jsonb_build_object(
                        'originalTransactionId', CAST(? AS uuid),
                        'reversalTransactionId', CAST(? AS uuid),
                        'sourceAccountId', CAST(? AS uuid),
                        'destinationAccountId', CAST(? AS uuid),
                        'amountPaise', CAST(? AS bigint),
                        'currency', 'INR'
                    )
                )
                """,
                UUID.randomUUID(),
                reversalId,
                originalTransactionId,
                reversalId,
                original.destinationAccountId(),
                original.sourceAccountId(),
                original.amountPaise()
        );

        return reversalId;
    }

    private record OriginalTransaction(
            String type,
            UUID sourceAccountId,
            UUID destinationAccountId,
            long amountPaise
    ) {
    }
}