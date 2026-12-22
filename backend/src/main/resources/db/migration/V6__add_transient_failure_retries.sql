ALTER TABLE webhook_test_runs
    ADD COLUMN max_attempts INTEGER NOT NULL DEFAULT 1;

UPDATE webhook_test_runs SET max_attempts = planned_deliveries;

ALTER TABLE webhook_test_runs
    DROP CONSTRAINT webhook_runs_scenario,
    DROP CONSTRAINT webhook_runs_planned_deliveries,
    ADD CONSTRAINT webhook_runs_scenario CHECK (
        scenario IN ('HAPPY_PATH', 'DUPLICATE_DELIVERY', 'INVALID_SIGNATURE', 'TRANSIENT_FAILURE')
    ),
    ADD CONSTRAINT webhook_runs_planned_deliveries CHECK (
        (scenario IN ('HAPPY_PATH', 'INVALID_SIGNATURE', 'TRANSIENT_FAILURE') AND planned_deliveries = 1)
        OR (scenario = 'DUPLICATE_DELIVERY' AND planned_deliveries = 3)
    ),
    ADD CONSTRAINT webhook_runs_max_attempts CHECK (
        (scenario = 'TRANSIENT_FAILURE' AND max_attempts = 3)
        OR (scenario IN ('HAPPY_PATH', 'DUPLICATE_DELIVERY', 'INVALID_SIGNATURE') AND max_attempts = planned_deliveries)
    );
