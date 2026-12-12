CREATE TABLE hookfault_receiver.receiver_faults (
    run_id UUID NOT NULL,
    profile VARCHAR(32) NOT NULL,
    applied_count INTEGER NOT NULL,
    PRIMARY KEY (run_id, profile),
    CONSTRAINT receiver_faults_bounded_count CHECK (
        (profile = 'TEMPORARY_FAILURE' AND applied_count BETWEEN 1 AND 2)
        OR (profile = 'SLOW_RESPONSE' AND applied_count = 1)
    )
);
