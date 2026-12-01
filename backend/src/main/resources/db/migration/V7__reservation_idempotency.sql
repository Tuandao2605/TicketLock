CREATE TABLE reservation_requests (
    owner_id       UUID          NOT NULL,
    key_hash       BYTEA         NOT NULL CHECK (octet_length(key_hash) = 32),
    fingerprint    BYTEA         NOT NULL CHECK (octet_length(fingerprint) = 32),
    reservation_id UUID          FOREIGN KEY REFERENCES reservations (id),
    error_status   INT          ,
    error_code     VARCHAR (50) ,
    error_message  VARCHAR (200),
    error_trace_id VARCHAR (64) ,
    completed_at   TIMESTAMPTZ   NOT NULL,
    PRIMARY KEY (owner_id, key_hash),
    CHECK ((reservation_id IS NOT NULL
            AND error_status IS NULL
            AND error_code IS NULL
            AND error_message IS NULL
            AND error_trace_id IS NULL)
           OR (reservation_id IS NULL
               AND error_status IS NOT NULL
               AND error_code IS NOT NULL
               AND error_message IS NOT NULL
               AND error_trace_id IS NOT NULL))
);