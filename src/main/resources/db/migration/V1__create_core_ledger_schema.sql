CREATE TABLE app_users (
    id UUID PRIMARY KEY,
    email VARCHAR(254) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uk_app_users_email UNIQUE (email)
);

CREATE TABLE accounts (
    id UUID PRIMARY KEY,
    account_type VARCHAR(10) NOT NULL,
    user_id UUID,
    currency VARCHAR(3) NOT NULL,
    status VARCHAR(10) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_account_user FOREIGN KEY (user_id) REFERENCES app_users (id),
    CONSTRAINT uk_account_user_currency UNIQUE (user_id, currency),
    CONSTRAINT ck_account_owner CHECK (
        (account_type = 'WALLET' AND user_id IS NOT NULL)
        OR (account_type = 'FUNDING' AND user_id IS NULL)
    ),
    CONSTRAINT ck_account_currency CHECK (currency = 'INR'),
    CONSTRAINT ck_account_status CHECK (status IN ('ACTIVE', 'FROZEN', 'CLOSED'))
);

-- The owner check also restricts account_type to WALLET and FUNDING.
CREATE UNIQUE INDEX uk_account_funding_currency
    ON accounts (currency)
    WHERE account_type = 'FUNDING';

CREATE TABLE ledger_transactions (
    id UUID PRIMARY KEY,
    transaction_type VARCHAR(16) NOT NULL,
    source_account_id UUID NOT NULL,
    destination_account_id UUID NOT NULL,
    amount_paise BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_ledger_transaction_source_account
        FOREIGN KEY (source_account_id) REFERENCES accounts (id),
    CONSTRAINT fk_ledger_transaction_destination_account
        FOREIGN KEY (destination_account_id) REFERENCES accounts (id),
    CONSTRAINT ck_ledger_transaction_type
        CHECK (transaction_type IN ('DEPOSIT', 'TRANSFER', 'WITHDRAWAL', 'REVERSAL')),
    CONSTRAINT ck_ledger_transaction_distinct_accounts
        CHECK (source_account_id <> destination_account_id),
    CONSTRAINT ck_ledger_transaction_positive_amount CHECK (amount_paise > 0)
);

CREATE TABLE ledger_entries (
    id UUID PRIMARY KEY,
    ledger_transaction_id UUID NOT NULL,
    account_id UUID NOT NULL,
    signed_amount_paise BIGINT NOT NULL,
    CONSTRAINT fk_ledger_entry_transaction
        FOREIGN KEY (ledger_transaction_id) REFERENCES ledger_transactions (id),
    CONSTRAINT fk_ledger_entry_account
        FOREIGN KEY (account_id) REFERENCES accounts (id),
    CONSTRAINT ck_ledger_entry_nonzero_amount CHECK (signed_amount_paise <> 0),
    CONSTRAINT uk_ledger_entry_transaction_account UNIQUE (ledger_transaction_id, account_id)
);

CREATE INDEX ix_ledger_entry_account ON ledger_entries (account_id);

-- EXTERNAL_BANK is the sole INR funding account. Its balance starts at zero.
INSERT INTO accounts (id, account_type, user_id, currency, status, created_at)
VALUES ('00000000-0000-0000-0000-000000000001', 'FUNDING', NULL, 'INR', 'ACTIVE', CURRENT_TIMESTAMP);
