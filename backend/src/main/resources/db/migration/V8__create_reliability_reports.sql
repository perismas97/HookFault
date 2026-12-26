CREATE TABLE webhook_reliability_reports (
    id UUID PRIMARY KEY,
    run_id UUID NOT NULL REFERENCES webhook_test_runs (id),
    generated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    rule_version INTEGER NOT NULL DEFAULT 1 CHECK (rule_version = 1),
    verdict VARCHAR(10) NOT NULL CHECK (verdict IN ('PASS', 'FAIL', 'UNVERIFIED')),
    content JSONB NOT NULL CHECK (jsonb_typeof(content) = 'object' AND octet_length(content::text) <= 65536)
);

CREATE INDEX webhook_reliability_reports_run_history_idx
    ON webhook_reliability_reports (run_id, generated_at DESC, id DESC);
