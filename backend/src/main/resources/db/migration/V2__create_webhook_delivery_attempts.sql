CREATE TABLE webhook_delivery_attempts (
    id UUID PRIMARY KEY,
    endpoint_id UUID NOT NULL REFERENCES webhook_endpoints (id),
    run_id UUID NOT NULL,
    event_id UUID NOT NULL,
    attempt_number INTEGER NOT NULL,
    started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMPTZ,
    duration_ms BIGINT,
    outcome VARCHAR(20) NOT NULL DEFAULT 'IN_PROGRESS',
    http_status SMALLINT,
    failure_reason VARCHAR(24),
    CONSTRAINT webhook_attempts_identity UNIQUE (run_id, event_id, endpoint_id, attempt_number),
    CONSTRAINT webhook_attempts_positive_number CHECK (attempt_number > 0),
    CONSTRAINT webhook_attempts_http_status CHECK (http_status BETWEEN 100 AND 999),
    CONSTRAINT webhook_attempts_outcome CHECK (outcome IN ('IN_PROGRESS', 'HTTP_RESPONSE', 'FAILED')),
    CONSTRAINT webhook_attempts_failure_reason CHECK (
        failure_reason IN ('TIMEOUT', 'RESPONSE_TOO_LARGE', 'NETWORK_ERROR', 'INTERRUPTED', 'INTERNAL_ERROR')
    ),
    CONSTRAINT webhook_attempts_completion CHECK (
        (outcome = 'IN_PROGRESS' AND completed_at IS NULL AND duration_ms IS NULL
            AND http_status IS NULL AND failure_reason IS NULL)
        OR
        (outcome = 'HTTP_RESPONSE' AND completed_at IS NOT NULL AND duration_ms IS NOT NULL
            AND duration_ms >= 0 AND http_status IS NOT NULL AND failure_reason IS NULL)
        OR
        (outcome = 'FAILED' AND completed_at IS NOT NULL AND duration_ms IS NOT NULL
            AND duration_ms >= 0 AND failure_reason IS NOT NULL)
    )
);
