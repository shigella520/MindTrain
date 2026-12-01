package io.github.shigella520.mindtrain.core.training;

import static io.github.shigella520.mindtrain.core.support.Text.firstRow;
import static io.github.shigella520.mindtrain.core.support.Text.number;

import io.github.shigella520.mindtrain.core.question.QuestionService.QuestionRecord;
import io.github.shigella520.mindtrain.core.support.JsonSupport;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Updates per-question review state and per-topic mastery after a graded attempt. */
@Service
class LearningProgressService {
    private static final List<Integer> REVIEW_INTERVAL_DAYS = List.of(3, 7, 14, 30);

    private final JdbcClient jdbc;

    LearningProgressService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void record(String userId, QuestionRecord question, int score, boolean correct, OffsetDateTime now) {
        updateReviewState(userId, question, correct, now);
        updateTopicMastery(userId, question, score, correct, now);
    }

    private void updateReviewState(String userId, QuestionRecord question, boolean correct, OffsetDateTime now) {
        Map<String, Object> current = firstRow(jdbc.sql("""
                SELECT correct_count, wrong_count, consecutive_correct FROM review_state
                WHERE user_id = :userId AND question_id = :questionId
                """).param("userId", userId).param("questionId", question.id()).query().listOfRows());
        int correctCount = number(current.get("correct_count")) + (correct ? 1 : 0);
        int wrongCount = number(current.get("wrong_count")) + (correct ? 0 : 1);
        int streak = correct ? number(current.get("consecutive_correct")) + 1 : 0;
        int interval = correct ? REVIEW_INTERVAL_DAYS.get(Math.min(Math.max(streak - 1, 0), 3)) : 1;
        int updated = jdbc.sql("""
                UPDATE review_state SET correct_count = :correctCount, wrong_count = :wrongCount,
                  consecutive_correct = :streak, interval_days = :interval,
                  last_answered_at = :lastAnsweredAt, next_review_at = :nextReviewAt
                WHERE user_id = :userId AND question_id = :questionId
                """)
            .param("userId", userId).param("questionId", question.id()).param("correctCount", correctCount)
            .param("wrongCount", wrongCount).param("streak", streak).param("interval", interval)
            .param("lastAnsweredAt", now).param("nextReviewAt", now.plusDays(interval)).update();
        if (updated == 0) {
            jdbc.sql("""
                    INSERT INTO review_state(user_id, question_id, correct_count, wrong_count, consecutive_correct,
                      interval_days, last_answered_at, next_review_at)
                    VALUES (:userId, :questionId, :correctCount, :wrongCount, :streak, :interval, :lastAnsweredAt, :nextReviewAt)
                    """)
                .param("userId", userId).param("questionId", question.id()).param("correctCount", correctCount)
                .param("wrongCount", wrongCount).param("streak", streak).param("interval", interval)
                .param("lastAnsweredAt", now).param("nextReviewAt", now.plusDays(interval)).update();
        }
    }

    private void updateTopicMastery(String userId, QuestionRecord question, int score, boolean correct, OffsetDateTime now) {
        for (String topicId : JsonSupport.strings(question.content().path("topicIds"))) {
            Map<String, Object> current = firstRow(jdbc.sql("""
                    SELECT mastery_score, correct_count, wrong_count FROM topic_mastery
                    WHERE user_id = :userId AND topic_id = :topicId
                    """).param("userId", userId).param("topicId", topicId).query().listOfRows());
            int oldScore = current.isEmpty() ? 50 : number(current.get("mastery_score"));
            int mastery = Math.round(oldScore * 0.7f + score * 0.3f);
            int correctCount = number(current.get("correct_count")) + (correct ? 1 : 0);
            int wrongCount = number(current.get("wrong_count")) + (correct ? 0 : 1);
            int updated = jdbc.sql("""
                    UPDATE topic_mastery SET mastery_score = :mastery, correct_count = :correctCount,
                      wrong_count = :wrongCount, last_answered_at = :lastAnsweredAt
                    WHERE user_id = :userId AND topic_id = :topicId
                    """)
                .param("userId", userId).param("topicId", topicId).param("mastery", mastery)
                .param("correctCount", correctCount).param("wrongCount", wrongCount).param("lastAnsweredAt", now).update();
            if (updated == 0) {
                jdbc.sql("""
                        INSERT INTO topic_mastery(user_id, topic_id, mastery_score, correct_count, wrong_count, last_answered_at)
                        VALUES (:userId, :topicId, :mastery, :correctCount, :wrongCount, :lastAnsweredAt)
                        """)
                    .param("userId", userId).param("topicId", topicId).param("mastery", mastery)
                    .param("correctCount", correctCount).param("wrongCount", wrongCount).param("lastAnsweredAt", now).update();
            }
        }
    }
}
