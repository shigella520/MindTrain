package io.github.shigella520.mindtrain.core.scheduling;

import java.time.OffsetDateTime;
import java.util.Optional;

public interface SchedulerProvider {
    String WEIGHTED_ID = "weighted";
    String WEIGHTED_DISPLAY_NAME = "加权调度";

    String id();
    String displayName();
    Backlog backlog(String userId, String domainId, OffsetDateTime now);

    /** Picks the highest-priority due review in the domain, if any. */
    Optional<Selection> selectDue(String userId, String domainId, OffsetDateTime now);

    /**
     * Picks the highest-priority never-reviewed item in the domain: an active question or an unanswered
     * generated candidate owned by {@code sessionId}.
     */
    Optional<Selection> selectNew(String userId, String domainId, String sessionId, OffsetDateTime now);

    record Backlog(int dueCount, OffsetDateTime oldestDueAt, int newItemAllowance, boolean newItemsPaused) {}

    /** {@code status} is the question status at selection time ({@code active} or {@code candidate}). */
    record Selection(String questionId, int version, String status) {}
}
