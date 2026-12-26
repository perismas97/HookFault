ALTER TABLE webhook_test_runs
    ADD COLUMN execution_timeout_ms BIGINT CHECK (execution_timeout_ms BETWEEN 100 AND 60000);

ALTER TABLE webhook_test_runs DROP CONSTRAINT webhook_runs_status;
ALTER TABLE webhook_test_runs ADD CONSTRAINT webhook_runs_status
    CHECK (status IN ('IN_PROGRESS', 'HTTP_ACCEPTED', 'FAILED', 'TIMED_OUT', 'INTERRUPTED'));

ALTER TABLE webhook_test_runs DROP CONSTRAINT webhook_runs_completion;
ALTER TABLE webhook_test_runs ADD CONSTRAINT webhook_runs_completion CHECK (
    (status = 'IN_PROGRESS' AND completed_at IS NULL)
    OR (status IN ('HTTP_ACCEPTED', 'FAILED', 'TIMED_OUT', 'INTERRUPTED') AND completed_at IS NOT NULL)
);

ALTER TABLE webhook_reliability_reports DROP CONSTRAINT webhook_reliability_reports_rule_version_check;
ALTER TABLE webhook_reliability_reports ADD CONSTRAINT webhook_reliability_reports_rule_version_check
    CHECK (rule_version IN (1, 2));
ALTER TABLE webhook_reliability_reports ALTER COLUMN rule_version SET DEFAULT 2;
