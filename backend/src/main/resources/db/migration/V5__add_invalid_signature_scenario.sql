ALTER TABLE webhook_test_runs
    DROP CONSTRAINT webhook_runs_scenario,
    DROP CONSTRAINT webhook_runs_planned_deliveries,
    ADD CONSTRAINT webhook_runs_scenario CHECK (scenario IN ('HAPPY_PATH', 'DUPLICATE_DELIVERY', 'INVALID_SIGNATURE')),
    ADD CONSTRAINT webhook_runs_planned_deliveries CHECK (
        (scenario IN ('HAPPY_PATH', 'INVALID_SIGNATURE') AND planned_deliveries = 1)
        OR (scenario = 'DUPLICATE_DELIVERY' AND planned_deliveries = 3)
    );
