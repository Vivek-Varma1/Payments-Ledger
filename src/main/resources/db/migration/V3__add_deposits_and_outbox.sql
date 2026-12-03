CREATE TABLE deposits (
                          id UUID PRIMARY KEY,
                          user_id UUID NOT NULL REFERENCES app_users (id),
                          wallet_id UUID NOT NULL REFERENCES accounts (id),
                          idempotency_key VARCHAR(128) NOT NULL,
                          amount_paise BIGINT NOT NULL CHECK (amount_paise >= 100),
                          status VARCHAR(16) NOT NULL,
                          razorpay_order_id VARCHAR(100) UNIQUE,
                          razorpay_payment_id VARCHAR(100) UNIQUE,
                          ledger_transaction_id UUID UNIQUE REFERENCES ledger_transactions (id),
                          created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                          completed_at TIMESTAMPTZ,

                          CONSTRAINT uk_deposit_user_key UNIQUE (user_id, idempotency_key),

                          CONSTRAINT ck_deposit_state CHECK (
                              (status = 'CREATING_ORDER'
                                  AND razorpay_order_id IS NULL
                                  AND razorpay_payment_id IS NULL
                                  AND ledger_transaction_id IS NULL
                                  AND completed_at IS NULL)
                                  OR
                              (status = 'PENDING'
                                  AND razorpay_order_id IS NOT NULL
                                  AND razorpay_payment_id IS NULL
                                  AND ledger_transaction_id IS NULL
                                  AND completed_at IS NULL)
                                  OR
                              (status = 'COMPLETED'
                                  AND razorpay_order_id IS NOT NULL
                                  AND razorpay_payment_id IS NOT NULL
                                  AND ledger_transaction_id IS NOT NULL
                                  AND completed_at IS NOT NULL)
                              )
);

CREATE TABLE outbox_events (
                               id UUID PRIMARY KEY,
                               aggregate_id UUID NOT NULL,
                               event_type VARCHAR(64) NOT NULL,
                               payload JSONB NOT NULL,
                               created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                               published_at TIMESTAMPTZ,

                               CONSTRAINT uk_outbox_aggregate_event UNIQUE (aggregate_id, event_type)
);