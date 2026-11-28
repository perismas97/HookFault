CREATE TABLE webhook_test_runs (
    id UUID PRIMARY KEY,
    endpoint_id UUID NOT NULL REFERENCES webhook_endpoints (id),
    scenario VARCHAR(24) NOT NULL DEFAULT 'HAPPY_PATH',
    status VARCHAR(20) NOT NULL DEFAULT 'IN_PROGRESS',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMPTZ,
    event_id UUID NOT NULL UNIQUE,
    event_body BYTEA NOT NULL,
    CONSTRAINT webhook_runs_scenario CHECK (scenario = 'HAPPY_PATH'),
    CONSTRAINT webhook_runs_status CHECK (status IN ('IN_PROGRESS', 'HTTP_ACCEPTED', 'FAILED')),
    CONSTRAINT webhook_runs_completion CHECK (
        (status = 'IN_PROGRESS' AND completed_at IS NULL)
        OR (status IN ('HTTP_ACCEPTED', 'FAILED') AND completed_at IS NOT NULL)
    ),
    CONSTRAINT webhook_runs_event_size CHECK (octet_length(event_body) BETWEEN 1 AND 16384)
);
