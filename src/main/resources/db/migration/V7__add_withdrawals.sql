CREATE TABLE withdrawals (
                             id UUID PRIMARY KEY,

                             user_id UUID NOT NULL REFERENCES app_users (id),
                             wallet_id UUID NOT NULL REFERENCES accounts (id),

                             amount_paise BIGINT NOT NULL,

                             status VARCHAR(16) NOT NULL DEFAULT 'PENDING',

                             ledger_transaction_id UUID NOT NULL UNIQUE
                                 REFERENCES ledger_transactions (id),

                             compensation_transaction_id UUID UNIQUE
                                 REFERENCES ledger_transactions (id),

                             payout_reference VARCHAR(100) UNIQUE,

                             created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                             finished_at TIMESTAMPTZ,

                             CONSTRAINT ck_withdrawal_positive_amount
                                 CHECK (amount_paise > 0),

                             CONSTRAINT ck_withdrawal_status
                                 CHECK (
                                     status IN ('PENDING', 'COMPLETED', 'COMPENSATED')
                                     ),

                             CONSTRAINT ck_withdrawal_distinct_transactions
                                 CHECK (
                                     compensation_transaction_id IS NULL
                                         OR compensation_transaction_id <> ledger_transaction_id
                                     ),

                             CONSTRAINT ck_withdrawal_state
                                 CHECK (
                                     (
                                         status = 'PENDING'
                                             AND compensation_transaction_id IS NULL
                                             AND finished_at IS NULL
                                         )
                                         OR
                                     (
                                         status = 'COMPLETED'
                                             AND payout_reference IS NOT NULL
                                             AND compensation_transaction_id IS NULL
                                             AND finished_at IS NOT NULL
                                         )
                                         OR
                                     (
                                         status = 'COMPENSATED'
                                             AND payout_reference IS NOT NULL
                                             AND compensation_transaction_id IS NOT NULL
                                             AND finished_at IS NOT NULL
                                         )
                                     )
);

CREATE TABLE withdrawal_idempotency (
                                        user_id UUID NOT NULL REFERENCES app_users (id),

                                        idempotency_key VARCHAR(128) NOT NULL,

                                        withdrawal_id UUID UNIQUE
                                            REFERENCES withdrawals (id),

                                        PRIMARY KEY (user_id, idempotency_key)
);

CREATE INDEX ix_withdrawals_user_created_at
    ON withdrawals (user_id, created_at DESC, id DESC);

CREATE INDEX ix_withdrawals_pending
    ON withdrawals (created_at, id)
    WHERE status = 'PENDING';