ALTER TABLE outbox_events
    ADD COLUMN available_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ADD COLUMN claim_token UUID;

CREATE INDEX ix_outbox_events_pending
    ON outbox_events (available_at, id)
    WHERE published_at IS NULL;