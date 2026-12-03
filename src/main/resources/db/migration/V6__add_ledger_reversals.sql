CREATE TABLE ledger_reversals (
                                  original_transaction_id UUID PRIMARY KEY,

                                  reversal_transaction_id UUID NOT NULL UNIQUE,

                                  created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

                                  CONSTRAINT fk_reversal_original
                                      FOREIGN KEY (original_transaction_id)
                                          REFERENCES ledger_transactions (id),

                                  CONSTRAINT fk_reversal_transaction
                                      FOREIGN KEY (reversal_transaction_id)
                                          REFERENCES ledger_transactions (id),

                                  CONSTRAINT ck_reversal_distinct_transactions
                                      CHECK (
                                          original_transaction_id <> reversal_transaction_id
                                          )
);