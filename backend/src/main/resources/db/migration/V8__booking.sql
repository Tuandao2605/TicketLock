CREATE TABLE bookings (
    id UUID PRIMARY KEY,
    reservation_id UUID NOT NULL UNIQUE REFERENCES reservations(id),
    owner_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX ix_bookings_owner_created ON bookings(owner_id, created_at, id);
CREATE TABLE booking_requests (
    owner_id UUID NOT NULL,
    key_hash BYTEA NOT NULL CHECK (octet_length(key_hash) = 32),
    fingerprint BYTEA NOT NULL CHECK (octet_length(fingerprint) = 32),
    booking_id UUID REFERENCES bookings(id),
    error_status INT,
    error_code VARCHAR(50),
    error_message VARCHAR(200),
    error_trace_id VARCHAR(64),
    completed_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY(owner_id, key_hash),
    CHECK ((booking_id IS NOT NULL AND error_status IS NULL AND error_code IS NULL AND error_message IS NULL AND error_trace_id IS NULL)
        OR (booking_id IS NULL AND error_status IS NOT NULL AND error_code IS NOT NULL AND error_message IS NOT NULL AND error_trace_id IS NOT NULL))
);
