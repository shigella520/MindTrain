package io.github.shigella520.mindtrain.core.training;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Per-session mutex for assignment issuing and session finish.
 *
 * <p>Lock order invariant: {@code training_session_guard -> question -> training_session}. The guard is only
 * taken at the start of a transaction, before any question lock, and no path that holds a question lock ever
 * takes it, so it cannot form a cycle with the existing question -> session order. A separate table (instead of
 * locking {@code training_session}) keeps session -> question ordering out of the system.
 */
@Component
class SessionGuard {
    private final JdbcClient jdbc;

    SessionGuard(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Blocks until this transaction exclusively owns the session's guard row; released on commit/rollback. */
    void acquire(String sessionId) {
        // Concurrent first-time inserts wait on the primary key and then do nothing.
        jdbc.sql("INSERT INTO training_session_guard(session_id) VALUES (:id) ON CONFLICT DO NOTHING")
            .param("id", sessionId).update();
        jdbc.sql("SELECT session_id FROM training_session_guard WHERE session_id = :id FOR UPDATE")
            .param("id", sessionId).query(String.class).single();
    }
}
