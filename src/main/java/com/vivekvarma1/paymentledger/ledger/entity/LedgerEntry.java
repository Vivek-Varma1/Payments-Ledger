package com.vivekvarma1.paymentledger.ledger.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.util.UUID;

@Entity
@Table(
    name = "ledger_entries",
    uniqueConstraints = @UniqueConstraint(
        name = "uk_ledger_entry_transaction_account",
        columnNames = {"ledger_transaction_id", "account_id"}
    )
)
public class LedgerEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "ledger_transaction_id", nullable = false, updatable = false)
    private UUID ledgerTransactionId;

    @Column(name = "account_id", nullable = false, updatable = false)
    private UUID accountId;

    // Negative decreases the account balance. Positive increases it.
    @Column(name = "signed_amount_paise", nullable = false, updatable = false)
    private long signedAmountPaise;

    protected LedgerEntry() {
        // Required by JPA.
    }

    public LedgerEntry(
            UUID ledgerTransactionId,
            UUID accountId,
            long signedAmountPaise
    ) {
        if (ledgerTransactionId == null) {
            throw new IllegalArgumentException("Ledger transaction ID is required");
        }
        if (accountId == null) {
            throw new IllegalArgumentException("Account ID is required");
        }
        if (signedAmountPaise == 0) {
            throw new IllegalArgumentException("Ledger entry amount must be nonzero");
        }

        this.ledgerTransactionId = ledgerTransactionId;
        this.accountId = accountId;
        this.signedAmountPaise = signedAmountPaise;
    }

    public UUID getId() {
        return id;
    }

    public UUID getLedgerTransactionId() {
        return ledgerTransactionId;
    }

    public UUID getAccountId() {
        return accountId;
    }

    public long getSignedAmountPaise() {
        return signedAmountPaise;
    }
}