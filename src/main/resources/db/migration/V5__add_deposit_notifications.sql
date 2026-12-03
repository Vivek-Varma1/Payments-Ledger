CREATE TABLE deposit_notifications (
                                       event_id UUID PRIMARY KEY,
                                       deposit_id UUID NOT NULL UNIQUE REFERENCES deposits (id),
                                       amount_paise BIGINT NOT NULL CHECK (amount_paise > 0),
                                       created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);