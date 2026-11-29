ALTER TABLE reservations ADD COLUMN status VARCHAR(20) NOT NULL DEFAULT 'HELD'
    CHECK (status IN ('HELD', 'RELEASED', 'EXPIRED', 'CONFIRMED'));
ALTER TABLE reservations ADD COLUMN version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0);
CREATE INDEX ix_reservations_expiry ON reservations (expires_at, id) WHERE status = 'HELD';
