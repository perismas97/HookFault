ALTER TABLE webhook_test_runs
    ADD COLUMN planned_deliveries INTEGER NOT NULL DEFAULT 1,
    DROP CONSTRAINT webhook_runs_scenario,
    ADD CONSTRAINT webhook_runs_scenario CHECK (scenario IN ('HAPPY_PATH', 'DUPLICATE_DELIVERY')),
    ADD CONSTRAINT webhook_runs_planned_deliveries CHECK (
        (scenario = 'HAPPY_PATH' AND planned_deliveries = 1)
        OR (scenario = 'DUPLICATE_DELIVERY' AND planned_deliveries = 3)
    );
