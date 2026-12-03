package com.vivekvarma1.paymentledger.ledger.entity;

import jakarta.persistence.*;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "ledger_transactions")
public class LedgerTransaction {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(name = "transaction_type", nullable = false, updatable = false, length = 16)
    private LedgerTransactionType type;

    // Flyway will add foreign keys from both account IDs to accounts.id.
    @Column(name = "source_account_id", nullable = false, updatable = false)
    private UUID sourceAccountId;

    @Column(name = "destination_account_id", nullable = false, updatable = false)
    private UUID destinationAccountId;

    // A positive amount. The two ledger entries will carry opposite signs.
    @Column(name = "amount_paise", nullable = false, updatable = false)
    private long amountPaise;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected LedgerTransaction() {
        // Required by JPA.
    }

    public LedgerTransaction(
            LedgerTransactionType type,
            UUID sourceAccountId,
            UUID destinationAccountId,
            long amountPaise
    ) {
        if (type == null) {
            throw new IllegalArgumentException("Transaction type is required");
        }
        if (sourceAccountId == null || destinationAccountId == null) {
            throw new IllegalArgumentException("Both account IDs are required");
        }
        if (sourceAccountId.equals(destinationAccountId)) {
            throw new IllegalArgumentException("Source and destination must differ");
        }
        if (amountPaise <= 0) {
            throw new IllegalArgumentException("Amount must be positive");
        }

        this.type = type;
        this.sourceAccountId = sourceAccountId;
        this.destinationAccountId = destinationAccountId;
        this.amountPaise = amountPaise;
        this.createdAt = Instant.now();
    }

    public UUID getId() { return id; }
    public LedgerTransactionType getType() { return type; }
    public UUID getSourceAccountId() { return sourceAccountId; }
    public UUID getDestinationAccountId() { return destinationAccountId; }
    public long getAmountPaise() { return amountPaise; }
    public Instant getCreatedAt() { return createdAt; }
}