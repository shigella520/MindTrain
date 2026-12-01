package io.github.shigella520.mindtrain.core.api;

import io.github.shigella520.mindtrain.core.identity.UserContext;
import io.github.shigella520.mindtrain.core.support.JsonSupport;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Replays write responses per (user, Idempotency-Key, operation).
 *
 * <p>The key is reserved with {@code INSERT ... ON CONFLICT DO NOTHING} inside the same transaction as the action.
 * A concurrent duplicate therefore blocks on the primary key until the first request commits (then replays its
 * stored response) or rolls back (then executes itself). Any exception rolls the reservation back with the action.
 * The stored request fingerprint rejects reuse of a key for a different request with 422.
 */
@Service
public class IdempotencyService {
    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    private final JdbcClient jdbc;
    private final JsonSupport json;
    private final int retentionDays;

    public IdempotencyService(JdbcClient jdbc, JsonSupport json,
                              @Value("${mindtrain.idempotency.retention-days:30}") int retentionDays) {
        this.jdbc = jdbc;
        this.json = json;
        this.retentionDays = Math.max(1, retentionDays);
    }

    @Transactional
    public <T> T executeQuestion(String questionId, String operation, String key, Object request,
                                 Class<T> type, Supplier<T> action) {
        // Serialize lifecycle retries before checking the idempotency record, including concurrent retries.
        jdbc.sql("SELECT id FROM question WHERE id=:id AND user_id=:userId FOR UPDATE")
            .param("id", questionId).param("userId", UserContext.requireUserId()).query(String.class)
            .optional().orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
                "question_not_found", "Question was not found"));
        // The operation name has no question ID, so the fingerprint binds the key to this question.
        return run(operation, key, questionId, request, type, action, response -> null);
    }

    @Transactional
    public <T> T execute(String operation, String key, Object request, Class<T> type, Supplier<T> action) {
        return run(operation, key, null, request, type, action, response -> null);
    }

    /** Like {@link #execute} and records the assignment a response presents, for indexed invalidation. */
    @Transactional
    public <T> T execute(String operation, String key, Object request, Class<T> type, Supplier<T> action,
                         Function<T, String> assignmentId) {
        return run(operation, key, null, request, type, action, assignmentId);
    }

    /** Drops replay records that present an assignment which no longer exists. */
    public void forgetAssignment(String userId, String assignmentId) {
        jdbc.sql("DELETE FROM idempotency_record WHERE user_id = :userId AND assignment_id = :assignmentId")
            .param("userId", userId).param("assignmentId", assignmentId).update();
    }

    @Scheduled(initialDelayString = "${mindtrain.idempotency.purge-initial-delay-ms:600000}",
        fixedDelayString = "${mindtrain.idempotency.purge-interval-ms:21600000}")
    public void purgeExpiredScheduled() {
        try {
            int purged = purgeExpired(OffsetDateTime.now(ZoneOffset.UTC));
            if (purged > 0) log.info("Purged {} idempotency records older than {} days", purged, retentionDays);
        } catch (RuntimeException exception) {
            log.warn("Idempotency record purge failed; will retry on the next run", exception);
        }
    }

    @Transactional
    public int purgeExpired(OffsetDateTime now) {
        return jdbc.sql("DELETE FROM idempotency_record WHERE created_at < :cutoff AND response_json IS NOT NULL")
            .param("cutoff", now.minusDays(retentionDays)).update();
    }

    private <T> T run(String operation, String key, String scope, Object request, Class<T> type,
                      Supplier<T> action, Function<T, String> assignmentId) {
        if (key == null || key.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "idempotency_key_required", "Idempotency-Key header is required");
        }
        String userId = UserContext.requireUserId();
        String requestHash = requestHash(operation, scope, request);
        int reserved = jdbc.sql("""
                INSERT INTO idempotency_record(user_id, idempotency_key, operation, request_hash, response_json, created_at)
                VALUES (:userId, :key, :operation, :hash, NULL, :createdAt)
                ON CONFLICT DO NOTHING
                """)
            .param("userId", userId).param("key", key).param("operation", operation).param("hash", requestHash)
            .param("createdAt", OffsetDateTime.now(ZoneOffset.UTC)).update();
        if (reserved == 0) return replay(userId, key, operation, requestHash, type);

        T response = action.get();
        jdbc.sql("""
                UPDATE idempotency_record SET response_json = :response, assignment_id = :assignmentId
                WHERE user_id = :userId AND idempotency_key = :key AND operation = :operation
                """)
            .param("response", json.write(response)).param("assignmentId", assignmentId.apply(response))
            .param("userId", userId).param("key", key).param("operation", operation).update();
        return response;
    }

    private <T> T replay(String userId, String key, String operation, String requestHash, Class<T> type) {
        var existing = jdbc.sql("""
                SELECT request_hash, response_json FROM idempotency_record
                WHERE user_id = :userId AND idempotency_key = :key AND operation = :operation
                """)
            .param("userId", userId).param("key", key).param("operation", operation)
            .query((rs, rowNum) -> new StoredRecord(rs.getString("request_hash"), rs.getString("response_json")))
            .single();
        // Records written before request fingerprints existed carry no hash and are replayed as before.
        if (existing.requestHash() != null && !existing.requestHash().trim().equals(requestHash)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency_key_reused",
                "Idempotency-Key was already used for a different request");
        }
        if (existing.responseJson() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "idempotency_request_in_progress",
                "A request with this Idempotency-Key is still in progress; retry later");
        }
        return json.read(existing.responseJson(), type);
    }

    private String requestHash(String operation, String scope, Object request) {
        String body = request == null ? "null" : json.canonical(json.tree(request));
        return JsonSupport.sha256(operation + "\n" + (scope == null ? "" : scope) + "\n" + body);
    }

    private record StoredRecord(String requestHash, String responseJson) {}
}
