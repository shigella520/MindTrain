package io.github.shigella520.mindtrain.core.training;

import io.github.shigella520.mindtrain.core.api.ApiException;
import io.github.shigella520.mindtrain.core.api.IdempotencyService;
import io.github.shigella520.mindtrain.core.config.ApplicationSettingsService;
import io.github.shigella520.mindtrain.core.question.QuestionService;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Physical removal of unanswered generated candidates: explicit rejection, session finish and TTL expiry.
 * Every removal locks the question row first (question -> session lock order).
 */
@Service
public class CandidateLifecycleService {
    private static final Logger log = LoggerFactory.getLogger(CandidateLifecycleService.class);
    private static final String CANDIDATE_SELECT = """
            SELECT a.id AS assignment_id, a.session_id, a.question_id, a.attempt_type, a.source_kind,
                   a.status AS assignment_status, s.user_id, q.status AS question_status,
                   q.session_eligible_id, a.created_at
            FROM assignment a
            JOIN training_session s ON s.id = a.session_id
            JOIN question q ON q.id = a.question_id
            """;

    private final JdbcClient jdbc;
    private final QuestionService questions;
    private final IdempotencyService idempotency;
    private final ApplicationSettingsService applicationSettings;
    private final TransactionTemplate perItemTransaction;

    public CandidateLifecycleService(JdbcClient jdbc, QuestionService questions, IdempotencyService idempotency,
                                     ApplicationSettingsService applicationSettings,
                                     PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.questions = questions;
        this.idempotency = idempotency;
        this.applicationSettings = applicationSettings;
        this.perItemTransaction = new TransactionTemplate(transactionManager);
        this.perItemTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    Optional<CandidateAssignment> find(String assignmentId) {
        return jdbc.sql(CANDIDATE_SELECT + " WHERE a.id = :assignmentId")
            .param("assignmentId", assignmentId).query(this::map).optional();
    }

    /** Rejects a pending generated candidate on behalf of its owner. Caller must run in a transaction. */
    TrainingService.RejectedCandidateResponse reject(String assignmentId, String userId) {
        String questionId = jdbc.sql("""
                SELECT a.question_id FROM assignment a JOIN training_session s ON s.id = a.session_id
                WHERE a.id = :id AND s.user_id = :userId
                """).param("id", assignmentId).param("userId", userId).query(String.class).optional()
            .orElseThrow(TrainingService::assignmentNotFound);
        // Lock the question first, like submitAttempt, so a concurrent answer or cleanup is serialized.
        if (questions.lockIfPresent(questionId, userId).isEmpty()) throw TrainingService.assignmentNotFound();
        CandidateAssignment candidate = find(assignmentId)
            .filter(found -> userId.equals(found.userId()))
            .orElseThrow(TrainingService::assignmentNotFound);
        validateRejectable(candidate);
        if (!deletePending(candidate)) {
            throw new ApiException(HttpStatus.CONFLICT, "candidate_not_pending",
                "The generated question is no longer pending; nothing was deleted");
        }
        return new TrainingService.RejectedCandidateResponse(candidate.assignmentId(), candidate.questionId(),
            candidate.sessionId(), true, true, restoresAllowance(candidate));
    }

    /** Removes every unanswered candidate of a finishing session. Caller must run in a transaction. */
    void cleanupSession(String sessionId, String userId) {
        List<CandidateAssignment> pending = jdbc.sql(CANDIDATE_SELECT + """
                 WHERE a.session_id = :sessionId AND s.user_id = :userId
                  AND a.status = 'pending' AND q.status = 'candidate'
                """)
            .param("sessionId", sessionId).param("userId", userId).query(this::map).list();
        for (CandidateAssignment candidate : pending) {
            questions.lock(candidate.questionId(), userId);
            find(candidate.assignmentId()).filter(this::stillPendingCandidate).ifPresent(this::deletePending);
        }
        orphanCandidateIds(sessionId).forEach(questionId -> deleteOrphan(questionId, userId));
    }

    /**
     * Hourly TTL cleanup. Each candidate is removed in its own transaction so a single bad row is logged and
     * skipped instead of rolling back (and permanently blocking) the whole sweep.
     */
    @Scheduled(fixedDelay = 3600000)
    public CleanupReport cleanupExpiredPendingCandidates() {
        OffsetDateTime cutoff = OffsetDateTime.now(ZoneOffset.UTC)
            .minusHours(applicationSettings.get().pendingCandidateTtlHours());
        List<CandidateAssignment> expired = jdbc.sql(CANDIDATE_SELECT + """
                 WHERE a.status = 'pending' AND q.status = 'candidate' AND a.created_at < :cutoff
                """).param("cutoff", cutoff).query(this::map).list();
        int removed = 0;
        int failed = 0;
        for (CandidateAssignment candidate : expired) {
            try {
                Boolean deleted = perItemTransaction.execute(status -> {
                    if (questions.lockIfPresent(candidate.questionId(), candidate.userId()).isEmpty()) return false;
                    return find(candidate.assignmentId())
                        .filter(this::stillPendingCandidate)
                        .filter(current -> current.createdAt().isBefore(cutoff))
                        .map(this::deletePending).orElse(false);
                });
                if (Boolean.TRUE.equals(deleted)) removed++;
            } catch (RuntimeException exception) {
                failed++;
                log.warn("Skipping expired candidate assignment {} (question {}): {}", candidate.assignmentId(),
                    candidate.questionId(), exception.getMessage(), exception);
            }
        }
        List<Map<String, Object>> orphans = jdbc.sql("""
                SELECT q.id AS question_id, q.user_id
                FROM question q
                WHERE q.status = 'candidate' AND q.created_at < :cutoff AND q.session_eligible_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM assignment a WHERE a.question_id = q.id)
                """).param("cutoff", cutoff).query().listOfRows();
        for (Map<String, Object> orphan : orphans) {
            String questionId = (String) orphan.get("question_id");
            try {
                Boolean deleted = perItemTransaction.execute(status ->
                    deleteOrphan(questionId, (String) orphan.get("user_id")));
                if (Boolean.TRUE.equals(deleted)) removed++;
            } catch (RuntimeException exception) {
                failed++;
                log.warn("Skipping expired orphan candidate {}: {}", questionId, exception.getMessage(), exception);
            }
        }
        return new CleanupReport(removed, failed);
    }

    private void validateRejectable(CandidateAssignment candidate) {
        if (!"pending".equals(candidate.assignmentStatus())) {
            throw new ApiException(HttpStatus.CONFLICT, "candidate_already_answered",
                "Only an unanswered generated question can be rejected");
        }
        if (!isOwnedCandidate(candidate)) {
            throw new ApiException(HttpStatus.CONFLICT, "question_not_rejectable",
                "Only a generated question owned by the current session can be rejected");
        }
        int attempts = jdbc.sql("SELECT COUNT(*) FROM attempt WHERE assignment_id = :assignmentId")
            .param("assignmentId", candidate.assignmentId()).query(Integer.class).single();
        if (attempts > 0) {
            throw new ApiException(HttpStatus.CONFLICT, "candidate_already_answered",
                "Answered questions must be retained with their learning history");
        }
    }

    private boolean stillPendingCandidate(CandidateAssignment candidate) {
        return "pending".equals(candidate.assignmentStatus()) && "candidate".equals(candidate.questionStatus());
    }

    private boolean isOwnedCandidate(CandidateAssignment candidate) {
        return "candidate".equals(candidate.questionStatus())
            && candidate.sessionId().equals(candidate.sessionEligibleId())
            && Set.of("candidate", "follow_up_candidate").contains(candidate.sourceKind());
    }

    private boolean restoresAllowance(CandidateAssignment candidate) {
        return "main".equals(candidate.attemptType()) && "candidate".equals(candidate.sourceKind());
    }

    /**
     * Deletes the pending assignment and its candidate question. The caller must hold the question lock.
     * Returns false when the assignment was no longer pending (nothing is changed in that case).
     */
    private boolean deletePending(CandidateAssignment candidate) {
        int otherAssignments = jdbc.sql("""
                SELECT COUNT(*) FROM assignment WHERE question_id = :questionId AND id <> :assignmentId
                """).param("questionId", candidate.questionId()).param("assignmentId", candidate.assignmentId())
            .query(Integer.class).single();
        if (otherAssignments > 0) {
            throw new ApiException(HttpStatus.CONFLICT, "question_not_rejectable",
                "Generated candidate is referenced by another assignment");
        }
        int deletedAssignments = jdbc.sql("DELETE FROM assignment WHERE id = :assignmentId AND status = 'pending'")
            .param("assignmentId", candidate.assignmentId()).update();
        if (deletedAssignments == 0) return false;
        jdbc.sql("DELETE FROM interaction_event WHERE assignment_id = :assignmentId")
            .param("assignmentId", candidate.assignmentId()).update();
        jdbc.sql("DELETE FROM question_version WHERE question_id = :questionId")
            .param("questionId", candidate.questionId()).update();
        jdbc.sql("DELETE FROM question WHERE id = :questionId AND status = 'candidate'")
            .param("questionId", candidate.questionId()).update();
        if (restoresAllowance(candidate)) {
            jdbc.sql("""
                    UPDATE training_session
                    SET introduced_new_count = GREATEST(introduced_new_count - 1, 0)
                    WHERE id = :sessionId
                    """).param("sessionId", candidate.sessionId()).update();
        }
        idempotency.forgetAssignment(candidate.userId(), candidate.assignmentId());
        return true;
    }

    private List<String> orphanCandidateIds(String sessionId) {
        return jdbc.sql("""
                SELECT q.id FROM question q
                WHERE q.status = 'candidate' AND q.session_eligible_id = :sessionId
                  AND NOT EXISTS (SELECT 1 FROM assignment a WHERE a.question_id = q.id)
                """).param("sessionId", sessionId).query(String.class).list();
    }

    /** Deletes a never-assigned candidate after locking it; returns false if it changed meanwhile. */
    private boolean deleteOrphan(String questionId, String userId) {
        Optional<String> status = questions.lockIfPresent(questionId, userId);
        if (status.isEmpty() || !"candidate".equals(status.get())) return false;
        int assignments = jdbc.sql("SELECT COUNT(*) FROM assignment WHERE question_id = :questionId")
            .param("questionId", questionId).query(Integer.class).single();
        if (assignments > 0) return false;
        jdbc.sql("DELETE FROM question_version WHERE question_id = :questionId")
            .param("questionId", questionId).update();
        return jdbc.sql("DELETE FROM question WHERE id = :questionId AND status = 'candidate'")
            .param("questionId", questionId).update() > 0;
    }

    private CandidateAssignment map(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new CandidateAssignment(rs.getString("assignment_id"), rs.getString("session_id"),
            rs.getString("question_id"), rs.getString("attempt_type"), rs.getString("source_kind"),
            rs.getString("assignment_status"), rs.getString("user_id"), rs.getString("question_status"),
            rs.getString("session_eligible_id"), rs.getObject("created_at", OffsetDateTime.class));
    }

    record CandidateAssignment(String assignmentId, String sessionId, String questionId,
                               String attemptType, String sourceKind, String assignmentStatus,
                               String userId, String questionStatus, String sessionEligibleId,
                               OffsetDateTime createdAt) {}

    public record CleanupReport(int removed, int failed) {}
}
