package io.github.shigella520.mindtrain.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AnswerIntegrityIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcClient jdbc;

    @Test
    void gradesUnsortedLegacyAnswerKeyBySetEquality() throws Exception {
        Fixture fixture = fixture("multiple_choice", "[\"C\",\"A\"]");
        JsonNode result = answer(fixture.assignmentId(), "A,C", 200);
        assertThat(result.path("correct").asBoolean()).isTrue();
        assertThat(result.path("score").asInt()).isEqualTo(100);
        assertThat(result.path("correctOptionIds")).isEqualTo(mapper.readTree("[\"A\",\"C\"]"));
    }

    @Test
    void gradesDuplicatedLegacySingleAnswerKey() throws Exception {
        Fixture fixture = fixture("single_choice", "[\"B\",\"B\"]");
        assertThat(answer(fixture.assignmentId(), "B", 200).path("score").asInt()).isEqualTo(100);
    }

    @Test
    void finishingSessionCancelsPendingAssignmentsAndRejectsLaterAnswers() throws Exception {
        Fixture fixture = fixture("single_choice", "[\"A\"]");
        write("/sessions/" + fixture.sessionId() + "/finish", "{}", 200);

        var assignment = jdbc.sql("SELECT status, cancellation_reason FROM assignment WHERE id=:id")
            .param("id", fixture.assignmentId()).query().singleRow();
        assertThat(assignment.get("status")).isEqualTo("cancelled");
        assertThat(assignment.get("cancellation_reason")).isEqualTo("session_finished");

        assertThat(answer(fixture.assignmentId(), "A", 409).path("code").asText()).isEqualTo("session_not_active");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM attempt WHERE assignment_id=:id").param("id", fixture.assignmentId())
            .query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT completed_main FROM training_session WHERE id=:id").param("id", fixture.sessionId())
            .query(Integer.class).single()).isZero();
    }

    @Test
    void revisionsStoreSortedAnswerKeysAndRejectDuplicates() throws Exception {
        Fixture fixture = fixture("multiple_choice", "[\"C\",\"A\"]");

        // Legacy unsorted keys are normalized even when the revision does not touch them.
        revise(fixture.questionId(), 1, "{\"title\":\"Renamed\"}", 200);
        assertThat(answerKey(fixture.questionId(), 2)).isEqualTo(mapper.readTree("[\"A\",\"C\"]"));

        revise(fixture.questionId(), 2, "{\"correctOptionIds\":[\"D\",\"B\"]}", 200);
        assertThat(answerKey(fixture.questionId(), 3)).isEqualTo(mapper.readTree("[\"B\",\"D\"]"));

        JsonNode rejected = revise(fixture.questionId(), 3, "{\"correctOptionIds\":[\"A\",\"A\",\"C\"]}", 400);
        assertThat(rejected.path("code").asText()).isEqualTo("revision_invalid");
    }

    private JsonNode answerKey(String questionId, int version) throws Exception {
        String content = jdbc.sql("SELECT content_json FROM question_version WHERE question_id=:id AND version=:version")
            .param("id", questionId).param("version", version).query(String.class).single();
        return mapper.readTree(content).path("correctOptionIds");
    }

    private JsonNode revise(String questionId, int expectedVersion, String changes, int expected) throws Exception {
        String body = """
            {"expectedVersion":%d,"changes":%s,"reason":"answer key integrity test"}
            """.formatted(expectedVersion, changes);
        return write("/questions/" + questionId + "/revisions", body, expected);
    }

    private Fixture fixture(String type, String correctOptionIds) throws Exception {
        String id = "integrity-" + UUID.randomUUID(), domain = id + "-domain", topic = id + "-topic";
        JsonNode question = mapper.readTree("""
            {"id":"%s","version":1,"status":"active","type":"%s","title":"Integrity test","stem":"Choose",
             "options":[{"id":"A","text":"alpha"},{"id":"B","text":"beta"},{"id":"C","text":"gamma"},{"id":"D","text":"delta"}],
             "correctOptionIds":%s,"topicIds":["%s"],"difficulty":2,"importance":3,
             "explanation":{"conclusion":"test","optionAnalysis":[{},{},{},{}]},
             "sources":[{"url":"https://example.com","title":"Test","accessedAt":"2026-12-01"}],
             "createdBy":"user","promptVersion":"test","createdAt":"2026-12-01T00:00:00Z"}
            """.formatted(id, type, correctOptionIds, topic));
        TestFixtures.insertTopicAndActiveQuestion(jdbc, mapper, domain, topic, "Integrity", 3, question);
        String session = write("/sessions", mapper.createObjectNode().put("domainId", domain).toString(), 200)
            .path("id").asText();
        String assignment = write("/sessions/" + session + "/assignments/next", "{}", 200)
            .path("assignment").path("assignmentId").asText();
        return new Fixture(id, session, assignment);
    }

    private JsonNode answer(String id, String raw, int expected) throws Exception {
        return write("/assignments/" + id + "/attempts", mapper.createObjectNode().put("answer", raw).toString(), expected);
    }

    private JsonNode write(String path, String body, int expected) throws Exception {
        return mapper.readTree(mvc.perform(post("/api/v1" + path).header("Idempotency-Key", UUID.randomUUID().toString())
            .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().is(expected))
            .andReturn().getResponse().getContentAsString());
    }

    private record Fixture(String questionId, String sessionId, String assignmentId) {}
}
