package io.github.shigella520.mindtrain.core.training;

import static io.github.shigella520.mindtrain.core.support.Text.blankDefault;
import static io.github.shigella520.mindtrain.core.support.Text.blankNull;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.shigella520.mindtrain.core.api.ApiException;
import io.github.shigella520.mindtrain.core.config.ApplicationSettingsService;
import io.github.shigella520.mindtrain.core.config.ApplicationSettingsService.TrainingSettings;
import io.github.shigella520.mindtrain.core.identity.UserContext;
import io.github.shigella520.mindtrain.core.question.QuestionService;
import io.github.shigella520.mindtrain.core.question.QuestionService.QuestionRecord;
import io.github.shigella520.mindtrain.core.scheduling.SchedulerProvider;
import io.github.shigella520.mindtrain.core.support.JsonSupport;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Session and assignment orchestration.
 *
 * <p>Lock order across Core: {@code training_session_guard -> question -> training_session}. Only
 * {@link #nextAssignment} and {@link #finishSession} take the guard, always first.
 */
@Service
public class TrainingService {
    static final List<String> INTERACTION_EVENT_TYPES = List.of(
        "clarification_question", "hint_requested", "answer_challenge", "explanation_followup");

    private final JdbcClient jdbc;
    private final JsonSupport json;
    private final QuestionService questions;
    private final SchedulerProvider scheduler;
    private final ApplicationSettingsService applicationSettings;
    private final AnswerGrader grader;
    private final LearningProgressService progress;
    private final CandidateLifecycleService candidates;
    private final TrainingReportService reports;
    private final SessionGuard sessionGuard;

    public TrainingService(JdbcClient jdbc, JsonSupport json, QuestionService questions, SchedulerProvider scheduler,
                           ApplicationSettingsService applicationSettings, AnswerGrader grader,
                           LearningProgressService progress, CandidateLifecycleService candidates,
                           TrainingReportService reports, SessionGuard sessionGuard) {
        this.jdbc = jdbc;
        this.json = json;
        this.questions = questions;
        this.scheduler = scheduler;
        this.applicationSettings = applicationSettings;
        this.grader = grader;
        this.progress = progress;
        this.candidates = candidates;
        this.reports = reports;
        this.sessionGuard = sessionGuard;
    }

    @Transactional
    public SessionResponse createSession(CreateSessionRequest request) {
        String userId = UserContext.requireUserId();
        String id = "session-" + UUID.randomUUID();
        TrainingSettings settings = applicationSettings.get();
        int target = settings.questionCount();
        DomainSelection domain = resolveDomain(userId, request.domainId());
        String provider = blankDefault(request.schedulerProvider(), scheduler.id());
        if (!scheduler.id().equals(provider)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "scheduler_not_supported",
                "MVP 目前仅支持加权调度（provider ID: " + scheduler.id() + "）");
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.sql("""
                INSERT INTO training_session(id, user_id, domain_id, scheduler_provider, status, target_count,
                  completed_main, follow_up_count, introduced_new_count, started_at)
                VALUES (:id, :userId, :domain, :provider, 'active', :target, 0, 0, 0, :startedAt)
                """)
            .param("id", id).param("userId", userId).param("domain", domain.id()).param("provider", provider)
            .param("target", target).param("startedAt", now).update();
        return new SessionResponse(id, domain.id(), domain.name(), "active", target, 0, 0, provider, now, null);
    }

    @Transactional
    public NextAssignmentResponse nextAssignment(String sessionId) {
        String userId = UserContext.requireUserId();
        session(sessionId, userId); // ownership check before creating any guard row
        // Serialize per session so concurrent calls (different Idempotency-Keys) cannot both see
        // "nothing pending" and issue duplicate assignments or double-count introduced_new_count.
        sessionGuard.acquire(sessionId);
        SessionRow session = session(sessionId, userId);
        if (!"active".equals(session.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "session_not_active", "Session is not active");
        }
        Optional<AssignmentRow> pending = jdbc.sql("""
                SELECT a.id, a.question_id, a.question_version, a.attempt_type, a.parent_attempt_id,
                       a.source_kind, a.selection_reason, a.created_at, q.domain_id
                FROM assignment a JOIN question q ON q.id=a.question_id
                WHERE a.session_id = :sessionId AND a.status = 'pending'
                  AND q.status IN ('active', 'candidate')
                ORDER BY a.created_at LIMIT 1
                """)
            .param("sessionId", sessionId).query(this::mapAssignment).optional();
        if (pending.isPresent()) {
            if (!session.domainId().equals(pending.get().domainId())) {
                throw new ApiException(HttpStatus.CONFLICT, "session_domain_invalid",
                    "Pending assignment belongs to a different training domain");
            }
            return assignmentResponse(pending.get());
        }
        if (session.completedMain() >= session.targetCount()) {
            return new NextAssignmentResponse("session_complete", null, null, null, null, null);
        }

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        SchedulerProvider.Backlog backlog = scheduler.backlog(userId, session.domainId(), now);
        int scheduledReviews = jdbc.sql("""
                SELECT COUNT(*) FROM assignment WHERE session_id = :sessionId AND source_kind = 'review' AND status<>'cancelled'
                """).param("sessionId", sessionId).query(Integer.class).single();
        TrainingSettings settings = applicationSettings.get();
        Optional<SchedulerProvider.Selection> due = scheduledReviews < settings.reviewBudget() || backlog.newItemsPaused()
            ? scheduler.selectDue(userId, session.domainId(), now) : Optional.empty();
        if (due.isPresent()) return createAssignment(session, due.get().questionId(), "review", "DUE_REVIEW");

        int newAllowance = Math.min(settings.newBudget(), backlog.newItemAllowance());
        boolean shortageFill = !backlog.newItemsPaused() && session.completedMain() < session.targetCount();
        if (session.introducedNewCount() < newAllowance || shortageFill) {
            Optional<SchedulerProvider.Selection> unseen = scheduler.selectNew(userId, session.domainId(), sessionId, now);
            if (unseen.isPresent()) {
                boolean candidate = "candidate".equals(unseen.get().status());
                return createAssignment(session, unseen.get().questionId(), candidate ? "candidate" : "new",
                    candidate ? "AI_CANDIDATE"
                        : session.introducedNewCount() < newAllowance ? "PLANNED_NEW" : "SHORTAGE_FILL");
            }

            String topicId = selectGenerationTopic(userId, session.domainId());
            QuestionService.TopicContext generationContext = questions.topicContext(topicId, session.domainId());
            QuestionService.GenerationProfile generationProfile =
                questions.generationProfile(userId, sessionId, generationContext);
            return new NextAssignmentResponse("generation_required", null, null,
                generationContext, generationProfile, Map.of(
                    "requiredStatus", "candidate",
                    "sessionId", sessionId,
                    "quotaMode", session.introducedNewCount() < newAllowance ? "planned_new" : "shortage_fill",
                    "neutralAnswerPrompt", AnswerGrader.NEUTRAL_ANSWER_PROMPT));
        }
        return new NextAssignmentResponse("no_available_items", null, null, null, null, Map.of(
            "reason", backlog.newItemsPaused() ? "new_items_paused_by_backlog" : "new_item_budget_exhausted",
            "dueCount", backlog.dueCount(), "newItemAllowance", backlog.newItemAllowance()));
    }

    @Transactional
    public AttemptResponse submitAttempt(String assignmentId, SubmitAttemptRequest request) {
        String userId = UserContext.requireUserId();
        String questionId = jdbc.sql("""
                SELECT a.question_id FROM assignment a JOIN training_session s ON s.id=a.session_id
                WHERE a.id=:id AND s.user_id=:userId
                """).param("id", assignmentId).param("userId", userId).query(String.class).optional()
            .orElseThrow(TrainingService::assignmentNotFound);
        String questionStatus = questions.lock(questionId);
        if ("deleted".equals(questionStatus)) {
            throw new ApiException(HttpStatus.CONFLICT, "question_deleted", "Question was deleted; request another assignment");
        }
        AssignmentWithOwner assignment = jdbc.sql("""
                SELECT a.id, a.session_id, a.question_id, a.question_version, a.attempt_type, a.parent_attempt_id,
                       a.source_kind, a.status, s.user_id, s.domain_id AS session_domain_id,
                       q.domain_id AS question_domain_id
                FROM assignment a JOIN training_session s ON s.id = a.session_id
                JOIN question q ON q.id=a.question_id
                WHERE a.id = :id
                """)
            .param("id", assignmentId)
            .query((rs, rowNum) -> new AssignmentWithOwner(rs.getString("id"), rs.getString("session_id"),
                rs.getString("question_id"), rs.getInt("question_version"), rs.getString("attempt_type"),
                rs.getString("parent_attempt_id"), rs.getString("source_kind"), rs.getString("status"), rs.getString("user_id"),
                rs.getString("session_domain_id"), rs.getString("question_domain_id")))
            .optional().orElseThrow(TrainingService::assignmentNotFound);
        if (!userId.equals(assignment.userId())) throw assignmentNotFound();
        if (!assignment.sessionDomainId().equals(assignment.questionDomainId())) {
            throw new ApiException(HttpStatus.CONFLICT, "session_domain_invalid",
                "Assignment question belongs to a different training domain");
        }
        // Lock order is question -> session, matching finishSession and question deletion.
        String sessionStatus = jdbc.sql("SELECT status FROM training_session WHERE id = :id FOR UPDATE")
            .param("id", assignment.sessionId()).query(String.class).single();
        if (!"active".equals(sessionStatus)) {
            throw new ApiException(HttpStatus.CONFLICT, "session_not_active", "Session is not active; start a new session");
        }
        if ("cancelled".equals(assignment.status())) throw new ApiException(HttpStatus.CONFLICT, "assignment_cancelled", "Assignment was cancelled; request another assignment");
        if (!"pending".equals(assignment.status())) throw new ApiException(HttpStatus.CONFLICT, "assignment_already_answered", "Assignment is already answered");

        QuestionRecord question = questions.get(assignment.questionId(), assignment.questionVersion());
        AnswerGrader.Grade grade = grader.grade(request.answer(), question.content());
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        String attemptId = "attempt-" + UUID.randomUUID();

        jdbc.sql("""
                INSERT INTO attempt(id, assignment_id, session_id, user_id, question_id, question_version,
                  raw_answer, selected_option_ids_json, correct_option_ids_json, correct, score, answered_at)
                VALUES (:id, :assignmentId, :sessionId, :userId, :questionId, :version,
                  :raw, :selected, :correctOptions, :correct, :score, :answeredAt)
                """)
            .param("id", attemptId).param("assignmentId", assignmentId).param("sessionId", assignment.sessionId())
            .param("userId", userId).param("questionId", assignment.questionId()).param("version", assignment.questionVersion())
            .param("raw", request.answer()).param("selected", json.write(grade.selectedOptionIds()))
            .param("correctOptions", json.write(grade.correctOptionIds()))
            .param("correct", grade.correct()).param("score", grade.score()).param("answeredAt", now).update();
        jdbc.sql("UPDATE assignment SET status = 'answered', answered_at = :answeredAt WHERE id = :id")
            .param("answeredAt", now).param("id", assignmentId).update();
        questions.activateCandidate(assignment.questionId(), assignment.sessionId());
        String countColumn = "follow_up".equals(assignment.attemptType()) ? "follow_up_count" : "completed_main";
        jdbc.sql("UPDATE training_session SET " + countColumn + " = " + countColumn + " + 1 WHERE id = :id")
            .param("id", assignment.sessionId()).update();
        if (!grade.correct()) {
            jdbc.sql("""
                    INSERT INTO mistake(id, attempt_id, user_id, question_id, resolved, recorded_at)
                    VALUES (:id, :attemptId, :userId, :questionId, false, :recordedAt)
                    """)
                .param("id", "mistake-" + UUID.randomUUID()).param("attemptId", attemptId).param("userId", userId)
                .param("questionId", assignment.questionId()).param("recordedAt", now).update();
        }
        progress.record(userId, question, grade.score(), grade.correct(), now);
        return new AttemptResponse(attemptId, assignmentId, grade.selectedOptionIds(), grade.correctOptionIds(),
            grade.correct(), grade.score(), question.content().path("explanation"), question.content().path("sources"), now);
    }

    @Transactional
    public RejectedCandidateResponse rejectCandidate(String assignmentId) {
        return candidates.reject(assignmentId, UserContext.requireUserId());
    }

    @Transactional
    public InteractionResponse recordInteraction(String sessionId, InteractionRequest request) {
        String userId = UserContext.requireUserId();
        session(sessionId, userId);
        if (request.content() == null || request.content().isBlank()) throw new IllegalArgumentException("content is required");
        String eventType = blankDefault(request.eventType(), "clarification_question");
        if (!INTERACTION_EVENT_TYPES.contains(eventType)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "interaction_event_type_invalid",
                "eventType must be one of " + String.join(", ", INTERACTION_EVENT_TYPES));
        }
        String assignmentId = blankNull(request.assignmentId());
        if (assignmentId != null) {
            String assignmentSession = jdbc.sql("""
                    SELECT a.session_id FROM assignment a JOIN training_session s ON s.id = a.session_id
                    WHERE a.id = :id AND s.user_id = :userId
                    """).param("id", assignmentId).param("userId", userId).query(String.class).optional()
                .orElseThrow(TrainingService::assignmentNotFound);
            if (!sessionId.equals(assignmentSession)) {
                throw new ApiException(HttpStatus.CONFLICT, "assignment_session_mismatch",
                    "Assignment does not belong to this session");
            }
        }
        String id = "interaction-" + UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.sql("""
                INSERT INTO interaction_event(id, session_id, assignment_id, user_id, event_type, content,
                  model, prompt_version, created_at)
                VALUES (:id, :sessionId, :assignmentId, :userId, :eventType, :content, :model, :promptVersion, :createdAt)
                """)
            .param("id", id).param("sessionId", sessionId).param("assignmentId", assignmentId)
            .param("userId", userId).param("eventType", eventType)
            .param("content", request.content()).param("model", request.model()).param("promptVersion", request.promptVersion())
            .param("createdAt", now).update();
        return new InteractionResponse(id, sessionId, assignmentId, now, false);
    }

    @Transactional
    public SessionResponse finishSession(String sessionId) {
        String userId = UserContext.requireUserId();
        SessionRow session = session(sessionId, userId);
        if (!"active".equals(session.status())) return toResponse(session);
        // Guard first, so no assignment can be issued while the session is being finished.
        sessionGuard.acquire(sessionId);
        candidates.cleanupSession(sessionId, userId);
        // Candidate cleanup takes question locks first; then lock the session (question -> session order)
        // so a concurrent answer either commits before the summary or sees the session as completed.
        jdbc.sql("SELECT id FROM training_session WHERE id = :id FOR UPDATE").param("id", sessionId).query(String.class).single();
        session = session(sessionId, userId);
        if (!"active".equals(session.status())) return toResponse(session);
        jdbc.sql("""
                UPDATE assignment SET status = 'cancelled', cancellation_reason = 'session_finished'
                WHERE session_id = :sessionId AND status = 'pending'
                """).param("sessionId", sessionId).update();
        JsonNode summary = reports.sessionSummary(sessionId, userId);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.sql("UPDATE training_session SET status = 'completed', ended_at = :endedAt, summary_json = :summary WHERE id = :id")
            .param("endedAt", now).param("summary", json.write(summary)).param("id", sessionId).update();
        return new SessionResponse(session.id(), session.domainId(), session.domainName(), "completed",
            session.targetCount(), session.completedMain(), session.followUpCount(), session.schedulerProvider(),
            session.startedAt(), now);
    }

    public SchedulerProvider.Backlog backlog(String domainId) {
        String userId = UserContext.requireUserId();
        if (domainId != null && !domainId.isBlank()) requireDomain(userId, domainId);
        return scheduler.backlog(userId, blankNull(domainId), OffsetDateTime.now(ZoneOffset.UTC));
    }

    static ApiException assignmentNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "assignment_not_found", "Assignment was not found");
    }

    private NextAssignmentResponse createAssignment(SessionRow session, String questionId, String sourceKind,
                                                    String selectionReason) {
        if ("deleted".equals(questions.lock(questionId))) {
            throw new ApiException(HttpStatus.CONFLICT, "question_deleted", "Question was deleted; request another assignment");
        }
        // Re-read after locking: a concurrent revision may have advanced the current version.
        int currentVersion = jdbc.sql("SELECT current_version FROM question WHERE id=:id")
            .param("id", questionId).query(Integer.class).single();
        String id = "assignment-" + UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.sql("""
                INSERT INTO assignment(id, session_id, question_id, question_version, attempt_type,
                  source_kind, selection_reason, status, created_at)
                VALUES (:id, :sessionId, :questionId, :version, 'main', :sourceKind, :selectionReason, 'pending', :createdAt)
                """)
            .param("id", id).param("sessionId", session.id()).param("questionId", questionId)
            .param("version", currentVersion).param("sourceKind", sourceKind)
            .param("selectionReason", selectionReason).param("createdAt", now).update();
        if (!"review".equals(sourceKind)) {
            jdbc.sql("UPDATE training_session SET introduced_new_count = introduced_new_count + 1 WHERE id = :id")
                .param("id", session.id()).update();
        }
        return assignmentResponse(new AssignmentRow(id, questionId, currentVersion, "main", null,
            sourceKind, selectionReason, now, session.domainId()));
    }

    private NextAssignmentResponse assignmentResponse(AssignmentRow assignment) {
        if ("deleted".equals(questions.lock(assignment.questionId()))) {
            throw new ApiException(HttpStatus.CONFLICT, "question_deleted", "Question was deleted; request another assignment");
        }
        var current = jdbc.sql("SELECT status, question_version FROM assignment WHERE id=:id")
            .param("id", assignment.id()).query((rs, n) -> Map.entry(rs.getString("status"), rs.getInt("question_version"))).single();
        if (!"pending".equals(current.getKey())) throw new ApiException(HttpStatus.CONFLICT,
            "assignment_cancelled", "Assignment is no longer pending; request another assignment");
        QuestionRecord question = questions.get(assignment.questionId(), current.getValue());
        AssignmentPresentation presentation = new AssignmentPresentation(assignment.id(), assignment.attemptType(),
            assignment.parentAttemptId(), assignment.sourceKind(), assignment.selectionReason(), questions.sanitized(question),
            AnswerGrader.NEUTRAL_ANSWER_PROMPT);
        return new NextAssignmentResponse("assignment", presentation, null, null, null, null);
    }

    private String selectGenerationTopic(String userId, String domainId) {
        return jdbc.sql("""
                SELECT t.id FROM topic t JOIN knowledge_domain d ON d.id=t.domain_id
                LEFT JOIN topic_mastery tm ON tm.topic_id = t.id AND tm.user_id = :userId
                WHERE d.user_id=:userId AND t.domain_id=:domainId AND t.kind = 'leaf'
                ORDER BY COALESCE(tm.mastery_score, 50) ASC,
                         CASE WHEN tm.topic_id IS NULL THEN 0 ELSE 1 END,
                         t.importance DESC, t.id LIMIT 1
                """)
            .param("userId", userId).param("domainId", domainId).query(String.class).optional()
            .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "training_domain_empty",
                "The selected training domain has no leaf knowledge points"));
    }

    private DomainSelection resolveDomain(String userId, String requestedDomainId) {
        if (requestedDomainId != null && !requestedDomainId.isBlank()) {
            DomainSelection selected = requireDomain(userId, requestedDomainId.trim());
            requireDomainTopics(userId, selected.id());
            return selected;
        }
        List<DomainSelection> domains = jdbc.sql("""
                SELECT id,name FROM knowledge_domain WHERE user_id=:userId ORDER BY sort_order,name,id
                """).param("userId", userId)
            .query((rs, rowNum) -> new DomainSelection(rs.getString("id"), rs.getString("name"))).list();
        if (domains.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "no_training_domains",
                "Create and confirm a training domain before starting training");
        }
        if (domains.size() > 1) {
            throw new ApiException(HttpStatus.CONFLICT, "training_domain_selection_required",
                "Multiple training domains are available; select one explicitly");
        }
        DomainSelection selected = domains.get(0);
        requireDomainTopics(userId, selected.id());
        return selected;
    }

    private DomainSelection requireDomain(String userId, String domainId) {
        return jdbc.sql("SELECT id,name FROM knowledge_domain WHERE user_id=:userId AND id=:domainId")
            .param("userId", userId).param("domainId", domainId)
            .query((rs, rowNum) -> new DomainSelection(rs.getString("id"), rs.getString("name")))
            .optional().orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
                "training_domain_not_found", "Training domain was not found"));
    }

    private void requireDomainTopics(String userId, String domainId) {
        int leafTopics = jdbc.sql("""
                SELECT COUNT(*) FROM topic t JOIN knowledge_domain d ON d.id=t.domain_id
                WHERE d.user_id=:userId AND t.domain_id=:domainId AND t.kind='leaf'
                """).param("userId", userId).param("domainId", domainId).query(Integer.class).single();
        if (leafTopics == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "training_domain_empty",
                "The selected training domain has no leaf knowledge points");
        }
    }

    private SessionRow session(String id, String userId) {
        SessionRow result = jdbc.sql("""
                SELECT s.id, s.domain_id, d.name AS domain_name, s.status, s.target_count,
                       s.completed_main, s.follow_up_count, s.introduced_new_count,
                       s.scheduler_provider, s.started_at, s.ended_at
                FROM training_session s LEFT JOIN knowledge_domain d
                  ON d.user_id=s.user_id AND d.id=s.domain_id
                WHERE s.id = :id AND s.user_id = :userId
                """).param("id", id).param("userId", userId)
            .query((rs, rowNum) -> new SessionRow(rs.getString("id"), rs.getString("domain_id"),
                rs.getString("domain_name"), rs.getString("status"), rs.getInt("target_count"),
                rs.getInt("completed_main"), rs.getInt("follow_up_count"), rs.getInt("introduced_new_count"),
                rs.getString("scheduler_provider"), rs.getObject("started_at", OffsetDateTime.class),
                rs.getObject("ended_at", OffsetDateTime.class)))
            .optional().orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "session_not_found", "Session was not found"));
        if (result.domainName() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "session_domain_invalid",
                "The training session references a missing training domain; start a new session");
        }
        return result;
    }

    private AssignmentRow mapAssignment(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new AssignmentRow(rs.getString("id"), rs.getString("question_id"), rs.getInt("question_version"),
            rs.getString("attempt_type"), rs.getString("parent_attempt_id"), rs.getString("source_kind"),
            rs.getString("selection_reason"), rs.getObject("created_at", OffsetDateTime.class),
            rs.getString("domain_id"));
    }

    private SessionResponse toResponse(SessionRow session) {
        return new SessionResponse(session.id(), session.domainId(), session.domainName(), session.status(),
            session.targetCount(), session.completedMain(), session.followUpCount(), session.schedulerProvider(),
            session.startedAt(), session.endedAt());
    }

    public record CreateSessionRequest(String domainId, String schedulerProvider) {}
    public record SubmitAttemptRequest(String answer) {}
    public record InteractionRequest(String assignmentId, String eventType, String content, String model, String promptVersion) {}
    public record SessionResponse(String id, String domainId, String domainName, String status, int targetCount,
                                  int completedMainQuestions, int followUpCount, String schedulerProvider,
                                  OffsetDateTime startedAt, OffsetDateTime endedAt) {}
    public record AssignmentPresentation(String assignmentId, String attemptType, String parentAttemptId,
                                         String sourceKind, String selectionReason, JsonNode question,
                                         String answerPrompt) {}
    public record NextAssignmentResponse(String status, AssignmentPresentation assignment, String message,
                                         QuestionService.TopicContext generationContext,
                                         QuestionService.GenerationProfile generationProfile,
                                         Map<String, Object> details) {}
    public record AttemptResponse(String attemptId, String assignmentId, List<String> selectedOptionIds,
                                  List<String> correctOptionIds, boolean correct, int score, JsonNode explanation,
                                  JsonNode sources, OffsetDateTime answeredAt) {}
    public record InteractionResponse(String id, String sessionId, String assignmentId, OffsetDateTime createdAt,
                                      boolean consumedQuestion) {}
    public record RejectedCandidateResponse(String assignmentId, String questionId, String sessionId,
                                            boolean rejected, boolean physicallyDeleted,
                                            boolean newItemAllowanceRestored) {}
    private record SessionRow(String id, String domainId, String domainName, String status, int targetCount,
                              int completedMain, int followUpCount, int introducedNewCount,
                              String schedulerProvider, OffsetDateTime startedAt, OffsetDateTime endedAt) {}
    private record AssignmentRow(String id, String questionId, int version, String attemptType,
                                 String parentAttemptId, String sourceKind, String selectionReason,
                                 OffsetDateTime createdAt, String domainId) {}
    private record AssignmentWithOwner(String id, String sessionId, String questionId, int questionVersion,
                                       String attemptType, String parentAttemptId, String sourceKind, String status,
                                       String userId, String sessionDomainId, String questionDomainId) {}
    private record DomainSelection(String id, String name) {}
}
