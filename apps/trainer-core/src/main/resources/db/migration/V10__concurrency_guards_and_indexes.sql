-- Per-session serialization guard for next-assignment and session finish.
-- It is always locked before any question row and never by a path that already holds a question lock,
-- so the existing question -> session lock order stays deadlock-free. No foreign key on purpose:
-- an FK check would take a key-share lock on training_session ahead of question locks.
CREATE TABLE training_session_guard (
    session_id VARCHAR(120) PRIMARY KEY
);

-- Idempotency: request fingerprint, in-progress reservations and indexed assignment lookup.
-- Existing rows keep a NULL request_hash (replayed without body verification) and a NULL assignment_id
-- until V11 backfills the latter.
ALTER TABLE idempotency_record ADD COLUMN request_hash CHAR(64);
ALTER TABLE idempotency_record ADD COLUMN assignment_id VARCHAR(120);
ALTER TABLE idempotency_record ALTER COLUMN response_json DROP NOT NULL;

CREATE INDEX idx_idempotency_record_created ON idempotency_record(created_at);
CREATE INDEX idx_idempotency_record_assignment ON idempotency_record(assignment_id);

-- Hot lookups that previously scanned whole tables.
CREATE INDEX idx_assignment_question ON assignment(question_id);
CREATE INDEX idx_question_session_eligible ON question(session_eligible_id);
CREATE INDEX idx_attempt_session ON attempt(session_id);
CREATE INDEX idx_attempt_user_question_answered ON attempt(user_id, question_id, answered_at);
