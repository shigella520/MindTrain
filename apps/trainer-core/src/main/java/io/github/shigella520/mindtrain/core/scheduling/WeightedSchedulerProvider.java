package io.github.shigella520.mindtrain.core.scheduling;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.shigella520.mindtrain.core.config.ApplicationSettingsService;
import io.github.shigella520.mindtrain.core.support.JsonSupport;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class WeightedSchedulerProvider implements SchedulerProvider {
    private final JdbcClient jdbc;
    private final ApplicationSettingsService applicationSettings;
    private final JsonSupport json;

    public WeightedSchedulerProvider(JdbcClient jdbc, ApplicationSettingsService applicationSettings, JsonSupport json) {
        this.jdbc = jdbc;
        this.applicationSettings = applicationSettings;
        this.json = json;
    }

    @Override
    public String id() {
        return WEIGHTED_ID;
    }

    @Override
    public String displayName() {
        return WEIGHTED_DISPLAY_NAME;
    }

    @Override
    public Backlog backlog(String userId, String domainId, OffsetDateTime now) {
        String domainFilter = domainId == null ? "" : " AND q.domain_id = :domainId";
        var query = jdbc.sql("""
                SELECT COUNT(*) AS due_count, MIN(next_review_at) AS oldest_due
                FROM review_state rs JOIN question q ON q.id = rs.question_id
                WHERE rs.user_id = :userId AND rs.next_review_at <= :now AND q.status = 'active'
                  AND q.user_id = :userId
                """ + domainFilter)
            .param("userId", userId).param("now", now);
        if (domainId != null) query.param("domainId", domainId);
        Map<String, Object> row = query.query().singleRow();
        int dueCount = ((Number) row.get("due_count")).intValue();
        Object oldestValue = row.get("oldest_due");
        OffsetDateTime oldest = oldestValue instanceof OffsetDateTime value ? value
            : oldestValue instanceof Timestamp timestamp ? timestamp.toInstant().atOffset(java.time.ZoneOffset.UTC) : null;
        var settings = applicationSettings.get();
        boolean paused = dueCount > settings.backlogPauseThreshold()
            || (oldest != null && oldest.isBefore(now.minusDays(settings.overduePauseDays())));
        return new Backlog(dueCount, oldest, paused ? 0 : settings.newBudget(), paused);
    }

    @Override
    public Optional<Selection> selectDue(String userId, String domainId, OffsetDateTime now) {
        List<Candidate> choices = jdbc.sql("""
                SELECT q.id, q.current_version, q.status, qv.content_json,
                       rs.correct_count, rs.wrong_count, rs.next_review_at
                FROM review_state rs
                JOIN question q ON q.id = rs.question_id
                JOIN question_version qv ON qv.question_id = q.id AND qv.version = q.current_version
                WHERE rs.user_id = :userId AND rs.next_review_at <= :now AND q.status = 'active'
                  AND q.user_id = :userId AND q.domain_id = :domainId
                ORDER BY q.id
                """).param("userId", userId).param("domainId", domainId).param("now", now)
            .query((rs, rowNum) -> new Candidate(rs.getString("id"), rs.getInt("current_version"),
                rs.getString("status"), json.read(rs.getString("content_json")), rs.getInt("correct_count"),
                rs.getInt("wrong_count"), rs.getObject("next_review_at", OffsetDateTime.class))).list();
        return best(userId, choices, now, true);
    }

    @Override
    public Optional<Selection> selectNew(String userId, String domainId, String sessionId, OffsetDateTime now) {
        List<Candidate> choices = jdbc.sql("""
                SELECT q.id, q.current_version, q.status, qv.content_json
                FROM question q
                JOIN question_version qv ON qv.question_id = q.id AND qv.version = q.current_version
                LEFT JOIN review_state rs ON rs.question_id = q.id AND rs.user_id = :userId
                WHERE rs.question_id IS NULL
                  AND q.user_id = :userId AND q.domain_id = :domainId
                  AND (q.status = 'active' OR (q.status = 'candidate' AND q.session_eligible_id = :sessionId))
                ORDER BY q.id
                """).param("userId", userId).param("domainId", domainId).param("sessionId", sessionId)
            .query((rs, rowNum) -> new Candidate(rs.getString("id"), rs.getInt("current_version"),
                rs.getString("status"), json.read(rs.getString("content_json")), 0, 0, null)).list();
        return best(userId, choices, now, false);
    }

    private Optional<Selection> best(String userId, List<Candidate> choices, OffsetDateTime now, boolean due) {
        if (choices.isEmpty()) return Optional.empty();
        Map<String, Integer> mastery = masteryScores(userId);
        return choices.stream()
            .max(Comparator.comparingDouble(choice -> weightedScore(choice, mastery, now, due)))
            .map(choice -> new Selection(choice.id(), choice.version(), choice.status()));
    }

    /** One query for all topic mastery rows instead of one per topic per candidate. */
    private Map<String, Integer> masteryScores(String userId) {
        Map<String, Integer> result = new HashMap<>();
        jdbc.sql("SELECT topic_id, mastery_score FROM topic_mastery WHERE user_id = :userId")
            .param("userId", userId)
            .query((rs, rowNum) -> Map.entry(rs.getString("topic_id"), rs.getInt("mastery_score")))
            .list().forEach(entry -> result.put(entry.getKey(), entry.getValue()));
        return result;
    }

    static double weightedScore(Candidate choice, Map<String, Integer> mastery, OffsetDateTime now, boolean due) {
        double masteryTotal = 0.0;
        int knownTopics = 0;
        for (String topicId : JsonSupport.strings(choice.content().path("topicIds"))) {
            Integer score = mastery.get(topicId);
            if (score != null) {
                masteryTotal += score;
                knownTopics++;
            }
        }
        double weakness = knownTopics == 0 ? 0.5 : 1.0 - (masteryTotal / knownTopics / 100.0);
        double uncovered = knownTopics == 0 ? 1.0 : 0.0;
        int total = choice.correctCount() + choice.wrongCount();
        double errorFrequency = total == 0 ? 0.0 : (double) choice.wrongCount() / total;
        double importance = choice.content().path("importance").asDouble(3.0) / 5.0;
        double dueFactor = 0.0;
        if (due) {
            long overdueHours = Math.max(0, Duration.between(choice.nextReviewAt(), now).toHours());
            dueFactor = 1.0 + Math.min(1.0, overdueHours / 72.0);
        }
        double stableJitter = Math.floorMod(choice.id().hashCode(), 1000) / 1000.0 * 0.05;
        return 0.30 * dueFactor + 0.25 * weakness + 0.20 * errorFrequency
            + 0.15 * uncovered + 0.10 * importance + stableJitter;
    }

    record Candidate(String id, int version, String status, JsonNode content, int correctCount,
                     int wrongCount, OffsetDateTime nextReviewAt) {}
}
