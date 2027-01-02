CREATE TABLE hookfault_receiver.user_profiles (
    run_id UUID NOT NULL,
    user_id UUID NOT NULL,
    version INTEGER NOT NULL CHECK (version > 0),
    display_name VARCHAR(100) NOT NULL CHECK (length(btrim(display_name)) > 0),
    event_id UUID NOT NULL,
    PRIMARY KEY (run_id, user_id),
    FOREIGN KEY (run_id, event_id) REFERENCES hookfault_receiver.processed_events (run_id, event_id)
);

CREATE TABLE hookfault_receiver.broken_user_profiles (
    run_id UUID NOT NULL,
    user_id UUID NOT NULL,
    version INTEGER NOT NULL CHECK (version > 0),
    display_name VARCHAR(100) NOT NULL CHECK (length(btrim(display_name)) > 0),
    event_id UUID NOT NULL,
    processing_id UUID NOT NULL,
    PRIMARY KEY (run_id, user_id),
    FOREIGN KEY (run_id, event_id, processing_id)
        REFERENCES hookfault_receiver.broken_processed_events (run_id, event_id, processing_id)
);
