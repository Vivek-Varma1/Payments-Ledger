CREATE TABLE simulated_payouts (
                                   withdrawal_id UUID PRIMARY KEY,

                                   amount_paise BIGINT NOT NULL
                                       CHECK (amount_paise > 0),

                                   payout_reference VARCHAR(100) NOT NULL UNIQUE,

                                   outcome VARCHAR(16) NOT NULL
                                       CHECK (outcome IN ('PENDING', 'SUCCEEDED', 'FAILED')),

                                   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

                                   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

ALTER TABLE withdrawals
    ADD COLUMN next_attempt_at TIMESTAMPTZ
        NOT NULL DEFAULT CURRENT_TIMESTAMP;

DROP INDEX ix_withdrawals_pending;

CREATE INDEX ix_withdrawals_pending
    ON withdrawals (next_attempt_at, id)
    WHERE status = 'PENDING';