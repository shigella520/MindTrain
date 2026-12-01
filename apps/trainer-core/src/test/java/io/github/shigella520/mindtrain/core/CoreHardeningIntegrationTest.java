package io.github.shigella520.mindtrain.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.shigella520.mindtrain.core.api.IdempotencyService;
import io.github.shigella520.mindtrain.core.training.CandidateLifecycleService;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class CoreHardeningIntegrationTest {
    private static final int THREADS = 6;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcClient jdbc;
    @Autowired IdempotencyService idempotency;
    @Autowired CandidateLifecycleService candidateLifecycle;

    @Test
    void concurrentNextCallsWithDifferentKeysIssueASingleAssignment() throws Exception {
        Fixture fixture = fixture();
        // A fresh session with nothing pending: every caller would otherwise create its own assignment.
        String session = createSession(fixture.domain());
        List<Result> results = concurrently(() ->
            call("/sessions/" + session + "/assignments/next", "{}", UUID.randomUUID().toString()));

        Set<String> assignmentIds = new HashSet<>();
        for (Result result : results) {
            assertThat(result.status()).isEqualTo(200);
            assignmentIds.add(result.body().path("assignment").path("assignmentId").asText());
        }
        assertThat(assignmentIds).hasSize(1).doesNotContain("");
        assertThat(count("SELECT COUNT(*) FROM assignment WHERE session_id=:id", session)).isEqualTo(1);
        assertThat(count("SELECT introduced_new_count FROM training_session WHERE id=:id", session)).isEqualTo(1);
    }

    @Test
    void concurrentIdenticalRequestsExecuteOnceAndReplay() throws Exception {
        Fixture fixture = fixture();
        String key = "same-key-" + UUID.randomUUID();
        String body = mapper.createObjectNode().put("domainId", fixture.domain()).toString();
        List<Result> results = concurrently(() -> call("/sessions", body, key));

        Set<String> sessionIds = new HashSet<>();
        for (Result result : results) {
            assertThat(result.status()).isEqualTo(200);
            sessionIds.add(result.body().path("id").asText());
        }
        assertThat(sessionIds).hasSize(1);
        // The fixture created one session already; the concurrent burst must add exactly one more.
        assertThat(count("SELECT COUNT(*) FROM training_session WHERE domain_id=:id", fixture.domain())).isEqualTo(2);
    }

    @Test
    void reusingAKeyForADifferentRequestIsRejected() throws Exception {
        Fixture fixture = fixture();
        String key = "answer-" + UUID.randomUUID();
        assertThat(call("/assignments/" + fixture.assignment() + "/attempts", "{\"answer\":\"A\"}", key).status())
            .isEqualTo(200);
        Result reused = call("/assignments/" + fixture.assignment() + "/attempts", "{\"answer\":\"B\"}", key);
        assertThat(reused.status()).isEqualTo(422);
        assertThat(reused.body().path("code").asText()).isEqualTo("idempotency_key_reused");
        // Field order does not matter: the fingerprint uses canonical JSON.
        assertThat(call("/assignments/" + fixture.assignment() + "/attempts", "{ \"answer\" : \"A\" }", key).status())
            .isEqualTo(200);
    }

    @Test
    void failedRequestReleasesItsReservation() throws Exception {
        Fixture fixture = fixture();
        String key = "retry-" + UUID.randomUUID();
        assertThat(call("/assignments/" + fixture.assignment() + "/attempts", "{\"answer\":\"???\"}", key).status())
            .isEqualTo(400);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM idempotency_record WHERE idempotency_key=:key").param("key", key)
            .query(Integer.class).single()).isZero();
        assertThat(call("/assignments/" + fixture.assignment() + "/attempts", "{\"answer\":\"A\"}", key).status())
            .isEqualTo(200);
    }

    @Test
    void nextAssignmentRecordsAreIndexedByAssignmentAndExpiredRecordsArePurged() throws Exception {
        Fixture fixture = fixture();
        String stored = jdbc.sql("SELECT assignment_id FROM idempotency_record WHERE operation=:operation")
            .param("operation", "next-assignment:" + fixture.session()).query(String.class).single();
        assertThat(stored).isEqualTo(fixture.assignment());

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        insertRecord("purge-old-" + UUID.randomUUID(), now.minusDays(31));
        String recent = "purge-recent-" + UUID.randomUUID();
        insertRecord(recent, now.minusDays(29));
        assertThat(idempotency.purgeExpired(now)).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM idempotency_record WHERE idempotency_key LIKE 'purge-old-%'")
            .query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM idempotency_record WHERE idempotency_key=:key").param("key", recent)
            .query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void expiredCandidateCleanupSkipsAFailingRowAndRemovesTheRest() throws Exception {
        Fixture fixture = fixture();
        OffsetDateTime expired = OffsetDateTime.now(ZoneOffset.UTC).minusHours(48);
        Candidate good = insertCandidate(fixture, expired);
        Candidate bad = insertCandidate(fixture, expired);
        // A second reference makes the bad candidate undeletable (would previously roll back the whole sweep).
        String otherSession = createSession(fixture.domain());
        jdbc.sql("""
                INSERT INTO assignment(id, session_id, question_id, question_version, attempt_type, source_kind,
                  selection_reason, status, created_at, cancellation_reason)
                VALUES (:id, :session, :question, 1, 'main', 'candidate', 'AI_CANDIDATE', 'cancelled', :at, 'test')
                """).param("id", "assignment-extra-" + UUID.randomUUID()).param("session", otherSession)
            .param("question", bad.questionId()).param("at", expired).update();

        CandidateLifecycleService.CleanupReport report = candidateLifecycle.cleanupExpiredPendingCandidates();

        assertThat(report.failed()).isGreaterThanOrEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM question WHERE id=:id", good.questionId())).isZero();
        assertThat(count("SELECT COUNT(*) FROM assignment WHERE id=:id", good.assignmentId())).isZero();
        assertThat(count("SELECT COUNT(*) FROM question WHERE id=:id", bad.questionId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM assignment WHERE id=:id", bad.assignmentId())).isEqualTo(1);
    }

    @Test
    void concurrentRejectsDeleteOnceAndNeverFailWithServerErrors() throws Exception {
        Fixture fixture = fixture();
        Candidate candidate = insertCandidate(fixture, OffsetDateTime.now(ZoneOffset.UTC));
        jdbc.sql("UPDATE training_session SET introduced_new_count = introduced_new_count + 1 WHERE id=:id")
            .param("id", fixture.session()).update();
        List<Result> results = concurrently(() ->
            call("/assignments/" + candidate.assignmentId() + "/reject", "{}", UUID.randomUUID().toString()));

        long succeeded = results.stream().filter(result -> result.status() == 200).count();
        assertThat(succeeded).isEqualTo(1);
        for (Result result : results) {
            if (result.status() == 200) {
                assertThat(result.body().path("physicallyDeleted").asBoolean()).isTrue();
            } else {
                assertThat(result.status()).isIn(404, 409);
                assertThat(result.body().path("code").asText()).isIn("assignment_not_found", "candidate_not_pending");
            }
        }
        assertThat(count("SELECT COUNT(*) FROM question WHERE id=:id", candidate.questionId())).isZero();
        assertThat(count("SELECT introduced_new_count FROM training_session WHERE id=:id", fixture.session())).isEqualTo(1);
    }

    @Test
    void interactionsMustReferenceAnAssignmentOfTheSameSession() throws Exception {
        Fixture fixture = fixture();
        String otherSession = createSession(fixture.domain());
        String body = "{\"assignmentId\":\"%s\",\"content\":\"why?\"}";
        Result mismatch = call("/sessions/" + otherSession + "/interactions", body.formatted(fixture.assignment()),
            UUID.randomUUID().toString());
        assertThat(mismatch.status()).isEqualTo(409);
        assertThat(mismatch.body().path("code").asText()).isEqualTo("assignment_session_mismatch");
        Result unknown = call("/sessions/" + fixture.session() + "/interactions", body.formatted("assignment-missing"),
            UUID.randomUUID().toString());
        assertThat(unknown.status()).isEqualTo(404);
        assertThat(unknown.body().path("code").asText()).isEqualTo("assignment_not_found");
        assertThat(call("/sessions/" + fixture.session() + "/interactions", body.formatted(fixture.assignment()),
            UUID.randomUUID().toString()).status()).isEqualTo(200);
    }

    @Test
    void missingIdempotencyKeyHeaderUsesTheStandardErrorShape() throws Exception {
        for (String key : new String[] {null, " "}) {
            var request = post("/api/v1/sessions").contentType(MediaType.APPLICATION_JSON).content("{}");
            if (key != null) request.header("Idempotency-Key", key);
            MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(400);
            JsonNode body = mapper.readTree(response.getContentAsString());
            assertThat(body.path("code").asText()).isEqualTo("idempotency_key_required");
            assertThat(body.path("message").asText()).isEqualTo("Idempotency-Key header is required");
        }
    }

    @Test
    void restoreRecordsReasonAndValidatedSourceAssignment() throws Exception {
        Fixture fixture = fixture();
        Fixture other = fixture();
        assertThat(call("/questions/" + fixture.questionId() + "/delete",
            "{\"expectedVersion\":1,\"reason\":\"duplicate\"}", UUID.randomUUID().toString()).status()).isEqualTo(200);

        Result foreign = call("/questions/" + fixture.questionId() + "/restore",
            "{\"expectedVersion\":1,\"reason\":\"oops\",\"sourceAssignmentId\":\"" + other.assignment() + "\"}",
            UUID.randomUUID().toString());
        assertThat(foreign.status()).isEqualTo(400);
        assertThat(foreign.body().path("code").asText()).isEqualTo("revision_assignment_invalid");

        assertThat(call("/questions/" + fixture.questionId() + "/restore",
            "{\"expectedVersion\":1,\"reason\":\" deleted by mistake \",\"sourceAssignmentId\":\"" + fixture.assignment() + "\"}",
            UUID.randomUUID().toString()).status()).isEqualTo(200);
        var event = jdbc.sql("""
                SELECT reason, source_assignment_id FROM question_lifecycle_event
                WHERE question_id=:id AND action='restore'
                """).param("id", fixture.questionId()).query().singleRow();
        assertThat(event.get("reason")).isEqualTo("deleted by mistake");
        assertThat(event.get("source_assignment_id")).isEqualTo(fixture.assignment());
    }

    @Test
    void interactionEventTypesAreRestrictedToKnownValues() throws Exception {
        Fixture fixture = fixture();
        String body = "{\"assignmentId\":\"%s\",\"eventType\":\"%s\",\"content\":\"why?\"}";
        Result unknown = call("/sessions/" + fixture.session() + "/interactions",
            body.formatted(fixture.assignment(), "free_chat"), UUID.randomUUID().toString());
        assertThat(unknown.status()).isEqualTo(400);
        assertThat(unknown.body().path("code").asText()).isEqualTo("interaction_event_type_invalid");
        for (String type : List.of("clarification_question", "hint_requested", "answer_challenge", "explanation_followup")) {
            assertThat(call("/sessions/" + fixture.session() + "/interactions",
                body.formatted(fixture.assignment(), type), UUID.randomUUID().toString()).status()).isEqualTo(200);
        }
        assertThat(call("/sessions/" + fixture.session() + "/interactions", "{\"content\":\"default type\"}",
            UUID.randomUUID().toString()).status()).isEqualTo(200);
    }

    @Test
    void candidateAttemptTypeMustBeMainOrFollowUp() throws Exception {
        Fixture fixture = fixture();
        JsonNode candidate = question("candidate-type-" + UUID.randomUUID(), fixture.topic(), 1);
        String body = mapper.createObjectNode().put("sessionId", fixture.session()).put("topicId", fixture.topic())
            .put("attemptType", "bonus").set("question", candidate).toString();
        Result result = call("/candidates", body, UUID.randomUUID().toString());
        assertThat(result.status()).isEqualTo(400);
        assertThat(result.body().path("code").asText()).isEqualTo("candidate_attempt_type_invalid");
        assertThat(count("SELECT COUNT(*) FROM question WHERE id=:id", candidate.path("id").asText())).isZero();
    }

    @Test
    void newCandidatesMustStartAtVersionOne() throws Exception {
        Fixture fixture = fixture();
        String parentAttempt = call("/assignments/" + fixture.assignment() + "/attempts", "{\"answer\":\"A\"}",
            UUID.randomUUID().toString()).body().path("attemptId").asText();
        JsonNode candidate = question("candidate-v2-" + UUID.randomUUID(), fixture.topic(), 2);
        String body = mapper.createObjectNode().put("sessionId", fixture.session()).put("topicId", fixture.topic())
            .put("attemptType", "follow_up").put("parentAttemptId", parentAttempt).set("question", candidate).toString();
        Result result = call("/candidates", body, UUID.randomUUID().toString());
        assertThat(result.status()).isEqualTo(400);
        assertThat(result.body().path("code").asText()).isEqualTo("candidate_invalid");
        assertThat(count("SELECT COUNT(*) FROM question WHERE id=:id", candidate.path("id").asText())).isZero();
    }

    private Fixture fixture() throws Exception {
        String id = "hardening-" + UUID.randomUUID(), domain = id + "-domain", topic = id + "-topic";
        TestFixtures.insertTopicAndActiveQuestion(jdbc, mapper, domain, topic, "Hardening", 3, question(id, topic, 1));
        String session = createSession(domain);
        String assignment = call("/sessions/" + session + "/assignments/next", "{}", UUID.randomUUID().toString())
            .body().path("assignment").path("assignmentId").asText();
        return new Fixture(id, domain, topic, session, assignment);
    }

    private String createSession(String domain) throws Exception {
        return call("/sessions", mapper.createObjectNode().put("domainId", domain).toString(),
            UUID.randomUUID().toString()).body().path("id").asText();
    }

    private Candidate insertCandidate(Fixture fixture, OffsetDateTime createdAt) throws Exception {
        String questionId = "candidate-" + UUID.randomUUID();
        String assignmentId = "assignment-" + UUID.randomUUID();
        JsonNode content = question(questionId, fixture.topic(), 1);
        jdbc.sql("""
                INSERT INTO question(id, user_id, domain_id, status, current_version, session_eligible_id, created_at)
                VALUES (:id, 'test-user', :domain, 'candidate', 1, :session, :at)
                """).param("id", questionId).param("domain", fixture.domain()).param("session", fixture.session())
            .param("at", createdAt).update();
        jdbc.sql("""
                INSERT INTO question_version(question_id, version, type, topic_ids_json, content_json, created_at)
                VALUES (:id, 1, 'single_choice', :topics, :content, :at)
                """).param("id", questionId).param("topics", mapper.writeValueAsString(content.path("topicIds")))
            .param("content", mapper.writeValueAsString(content)).param("at", createdAt).update();
        jdbc.sql("""
                INSERT INTO assignment(id, session_id, question_id, question_version, attempt_type, source_kind,
                  selection_reason, status, created_at)
                VALUES (:id, :session, :question, 1, 'main', 'candidate', 'AI_CANDIDATE', 'pending', :at)
                """).param("id", assignmentId).param("session", fixture.session()).param("question", questionId)
            .param("at", createdAt).update();
        return new Candidate(questionId, assignmentId);
    }

    private void insertRecord(String key, OffsetDateTime createdAt) {
        jdbc.sql("""
                INSERT INTO idempotency_record(user_id, idempotency_key, operation, response_json, created_at)
                VALUES ('test-user', :key, 'test-op', '{}', :at)
                """).param("key", key).param("at", createdAt).update();
    }

    private JsonNode question(String id, String topic, int version) throws Exception {
        return mapper.readTree("""
            {"id":"%s","version":%d,"status":"active","type":"single_choice","title":"Hardening","stem":"Choose",
             "options":[{"id":"A","text":"alpha"},{"id":"B","text":"beta"},{"id":"C","text":"gamma"},{"id":"D","text":"delta"}],
             "correctOptionIds":["A"],"topicIds":["%s"],"difficulty":2,"importance":3,
             "explanation":{"conclusion":"test","optionAnalysis":[{},{},{},{}]},
             "sources":[{"url":"https://example.com","title":"Test","accessedAt":"2026-12-01"}],
             "createdBy":"ai","model":"test","promptVersion":"test","createdAt":"2026-12-01T00:00:00Z"}
            """.formatted(id, version, topic));
    }

    private int count(String sql, String id) {
        return jdbc.sql(sql).param("id", id).query(Integer.class).single();
    }

    private List<Result> concurrently(Callable<Result> call) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(THREADS);
        ExecutorService executor = Executors.newFixedThreadPool(THREADS);
        try {
            List<Future<Result>> futures = new ArrayList<>();
            for (int index = 0; index < THREADS; index++) {
                futures.add(executor.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return call.call();
                }));
            }
            List<Result> results = new ArrayList<>();
            for (Future<Result> future : futures) results.add(future.get(60, TimeUnit.SECONDS));
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private Result call(String path, String body, String key) throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/v1" + path).header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
        String content = response.getContentAsString();
        return new Result(response.getStatus(), content.isBlank() ? mapper.createObjectNode() : mapper.readTree(content));
    }

    private record Fixture(String questionId, String domain, String topic, String session, String assignment) {}
    private record Candidate(String questionId, String assignmentId) {}
    private record Result(int status, JsonNode body) {}
}
