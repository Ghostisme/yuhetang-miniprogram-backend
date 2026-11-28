-- Preserve source contact evidence; do not rewrite or merge existing customers.
ALTER TABLE customer_account ADD COLUMN authorized_phone VARCHAR(20) NOT NULL DEFAULT '';
ALTER TABLE customer_account ADD COLUMN membership_link_rule VARCHAR(32) NOT NULL DEFAULT '';
CREATE INDEX ix_customer_account_authorized_phone ON customer_account(authorized_phone);
ALTER TABLE customer_phone_receipt MODIFY COLUMN customer_profile_id VARCHAR(64) NULL;

-- A dedicated guard avoids collisions with the existing booking lock stripes.
CREATE TABLE customer_matching_guard (id INTEGER PRIMARY KEY);
INSERT INTO customer_matching_guard(id) VALUES(1);

CREATE TABLE customer_match_phone (
    customer_profile_id VARCHAR(64) PRIMARY KEY,
    original_phone VARCHAR(100) NOT NULL,
    normalized_phone VARCHAR(20) NOT NULL,
    needs_review BOOLEAN NOT NULL,
    updated_at VARCHAR(40) NOT NULL,
    FOREIGN KEY (customer_profile_id) REFERENCES customer_profile(id) ON DELETE CASCADE
);
CREATE INDEX ix_customer_match_phone ON customer_match_phone(normalized_phone);

CREATE TABLE customer_verified_phone (
    phone VARCHAR(20) PRIMARY KEY,
    customer_profile_id VARCHAR(64) NOT NULL,
    verified_by VARCHAR(64) NOT NULL,
    verification_note VARCHAR(500) NOT NULL,
    verified_at VARCHAR(40) NOT NULL,
    FOREIGN KEY (customer_profile_id) REFERENCES customer_profile(id) ON DELETE CASCADE
);
CREATE INDEX ix_customer_verified_phone_profile ON customer_verified_phone(customer_profile_id);
