package com.vivekvarma1.paymentledger.account.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(
    name = "accounts",
    uniqueConstraints = @UniqueConstraint(
        name = "uk_account_user_currency",
        columnNames = {"user_id", "currency"}
    )
)
public class Account {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(name = "account_type", nullable = false, length = 10, updatable = false)
    private AccountType type;

    // Funding accounts have no owner. The wallet factory requires one.
    @Column(name = "user_id", updatable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 3, updatable = false)
    private Currency currency;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private AccountStatus status;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected Account() {
        // Required by JPA.
    }

    private Account(AccountType type, UUID userId, Currency currency) {
        this.type = type;
        this.userId = userId;
        this.currency = Objects.requireNonNull(currency, "currency is required");
        this.status = AccountStatus.ACTIVE;
        this.createdAt = Instant.now();
    }

    public static Account wallet(UUID userId, Currency currency) {
        return new Account(
            AccountType.WALLET,
            Objects.requireNonNull(userId, "wallet owner is required"),
            currency
        );
    }

    public static Account funding(Currency currency) {
        return new Account(AccountType.FUNDING, null, currency);
    }

    public UUID getId() { return id; }
    public AccountType getType() { return type; }
    public UUID getUserId() { return userId; }
    public Currency getCurrency() { return currency; }
    public AccountStatus getStatus() { return status; }
    public Instant getCreatedAt() { return createdAt; }
}