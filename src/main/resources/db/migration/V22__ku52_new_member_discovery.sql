-- Source identity receipts, not a wallet, recharge ledger, or customer merge table.
CREATE TABLE ku52_member_discovery (
    source_key VARCHAR(80) PRIMARY KEY,
    source_shop VARCHAR(32) NOT NULL,
    source_member VARCHAR(32) NOT NULL,
    store_id VARCHAR(64) NOT NULL,
    customer_profile_id VARCHAR(64),
    source_created_at VARCHAR(40) NOT NULL,
    first_card_at VARCHAR(40) NOT NULL,
    state VARCHAR(24) NOT NULL,
    review_reason VARCHAR(100) NOT NULL,
    source_json LONGTEXT NOT NULL,
    first_seen VARCHAR(40) NOT NULL,
    last_seen VARCHAR(40) NOT NULL,
    FOREIGN KEY (store_id) REFERENCES store(id),
    FOREIGN KEY (customer_profile_id) REFERENCES customer_profile(id) ON DELETE SET NULL
);
CREATE INDEX ix_ku52_discovery_review ON ku52_member_discovery(state,review_reason);
