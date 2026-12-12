-- Keep card validation independent of the optional consumption-history snapshot.
-- An additive table keeps old worker/API versions compatible during rollout.
CREATE TABLE ku52_sync_diagnostics (
    customer_profile_id VARCHAR(64) PRIMARY KEY,
    history_last_success VARCHAR(40) NOT NULL DEFAULT '',
    history_error VARCHAR(40) NOT NULL DEFAULT '',
    FOREIGN KEY (customer_profile_id) REFERENCES ku52_sync_job(customer_profile_id) ON DELETE CASCADE
);

-- Before this migration a successful snapshot necessarily included history.
INSERT INTO ku52_sync_diagnostics(customer_profile_id,history_last_success,history_error)
SELECT customer_profile_id,last_success,'' FROM ku52_sync_job WHERE last_success<>'';
