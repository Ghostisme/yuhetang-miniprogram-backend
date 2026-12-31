-- Keep existing per-slot overrides intact while allowing bounded time windows.
ALTER TABLE slot_override ADD COLUMN end_time VARCHAR(5) NULL;
