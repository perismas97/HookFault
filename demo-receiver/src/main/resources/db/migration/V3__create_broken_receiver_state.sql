CREATE TABLE hookfault_receiver.broken_processed_events (
    run_id UUID NOT NULL,
    event_id UUID NOT NULL,
    processing_id UUID NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (run_id, event_id, processing_id)
);

CREATE TABLE hookfault_receiver.broken_welcome_notifications (
    run_id UUID NOT NULL,
    event_id UUID NOT NULL,
    processing_id UUID NOT NULL,
    user_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (run_id, event_id, processing_id),
    FOREIGN KEY (run_id, event_id, processing_id)
        REFERENCES hookfault_receiver.broken_processed_events (run_id, event_id, processing_id)
);

CREATE TABLE hookfault_receiver.broken_receiver_faults (
    run_id UUID NOT NULL,
    profile VARCHAR(32) NOT NULL,
    applied_count INTEGER NOT NULL,
    PRIMARY KEY (run_id, profile),
    CONSTRAINT broken_receiver_faults_bounded_count CHECK (
        (profile = 'TEMPORARY_FAILURE' AND applied_count BETWEEN 1 AND 2)
        OR (profile = 'SLOW_RESPONSE' AND applied_count = 1)
    )
);
