-- A customer is identified by customer_profile.id, independently of a contact number.
ALTER TABLE customer_profile MODIFY COLUMN phone VARCHAR(20) NULL;
CREATE INDEX ix_customer_profile_external_id ON customer_profile(external_id);

CREATE TABLE customer_contact (
    customer_profile_id VARCHAR(64) PRIMARY KEY,
    phone_status VARCHAR(16) NOT NULL,
    contact_note VARCHAR(300) NOT NULL,
    updated_at VARCHAR(40) NOT NULL,
    FOREIGN KEY (customer_profile_id) REFERENCES customer_profile(id) ON DELETE CASCADE,
    CHECK (phone_status IN ('PROVIDED','NO_PHONE','UNKNOWN'))
);

-- Source identifiers remain usable when the phone is absent or later changes.
-- Ambiguous historical identifiers are left intact for explicit review.
CREATE TABLE customer_import_key (
    external_id VARCHAR(80) PRIMARY KEY,
    customer_profile_id VARCHAR(64) NOT NULL,
    request_hash VARCHAR(64) NOT NULL DEFAULT '',
    FOREIGN KEY (customer_profile_id) REFERENCES customer_profile(id) ON DELETE CASCADE
);
INSERT INTO customer_import_key(external_id,customer_profile_id)
SELECT external_id,MIN(id) FROM customer_profile
WHERE external_id IS NOT NULL AND TRIM(external_id)<>''
GROUP BY external_id HAVING COUNT(*)=1;
