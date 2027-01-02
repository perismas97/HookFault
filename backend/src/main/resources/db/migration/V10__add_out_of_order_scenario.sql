CREATE TABLE webhook_test_run_events (
    run_id UUID NOT NULL REFERENCES webhook_test_runs (id) ON DELETE CASCADE,
    delivery_position INTEGER NOT NULL CHECK (delivery_position BETWEEN 1 AND 2),
    event_id UUID NOT NULL UNIQUE,
    event_body BYTEA NOT NULL CHECK (octet_length(event_body) BETWEEN 1 AND 16384),
    PRIMARY KEY (run_id, delivery_position),
    UNIQUE (run_id, event_id)
);

INSERT INTO webhook_test_run_events (run_id, delivery_position, event_id, event_body)
SELECT id, 1, event_id, event_body FROM webhook_test_runs;

ALTER TABLE webhook_test_runs
    DROP CONSTRAINT webhook_runs_scenario,
    DROP CONSTRAINT webhook_runs_planned_deliveries,
    DROP CONSTRAINT webhook_runs_max_attempts,
    ADD CONSTRAINT webhook_runs_scenario CHECK (
        scenario IN ('HAPPY_PATH', 'DUPLICATE_DELIVERY', 'INVALID_SIGNATURE', 'TRANSIENT_FAILURE', 'OUT_OF_ORDER')
    ),
    ADD CONSTRAINT webhook_runs_planned_deliveries CHECK (
        (scenario IN ('HAPPY_PATH', 'INVALID_SIGNATURE', 'TRANSIENT_FAILURE') AND planned_deliveries = 1)
        OR (scenario = 'DUPLICATE_DELIVERY' AND planned_deliveries = 3)
        OR (scenario = 'OUT_OF_ORDER' AND planned_deliveries = 2)
    ),
    ADD CONSTRAINT webhook_runs_max_attempts CHECK (
        (scenario = 'TRANSIENT_FAILURE' AND max_attempts = 3)
        OR (scenario IN ('HAPPY_PATH', 'DUPLICATE_DELIVERY', 'INVALID_SIGNATURE', 'OUT_OF_ORDER') AND max_attempts = planned_deliveries)
    );

ALTER TABLE webhook_reliability_reports DROP CONSTRAINT webhook_reliability_reports_rule_version_check;
ALTER TABLE webhook_reliability_reports ADD CONSTRAINT webhook_reliability_reports_rule_version_check
    CHECK (rule_version IN (1, 2, 3));
ALTER TABLE webhook_reliability_reports ALTER COLUMN rule_version SET DEFAULT 3;
