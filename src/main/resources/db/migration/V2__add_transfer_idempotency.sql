CREATE TABLE transfer_idempotency (
                                      user_id UUID NOT NULL REFERENCES app_users (id),
                                      idempotency_key VARCHAR(128) NOT NULL,
                                      ledger_transaction_id UUID UNIQUE REFERENCES ledger_transactions (id),

                                      CONSTRAINT pk_transfer_idempotency
                                          PRIMARY KEY (user_id, idempotency_key)
);