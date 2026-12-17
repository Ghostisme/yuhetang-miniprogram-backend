-- Only in the KU52 read model, NULL denotes the verified headquarters source.
-- It is not a reservation store. Existing store links, source keys and rows are retained.
ALTER TABLE ku52_member_card MODIFY COLUMN store_id VARCHAR(64) NULL;
ALTER TABLE ku52_consumption_record MODIFY COLUMN store_id VARCHAR(64) NULL;
