package io.github.shigella520.mindtrain.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class QuestionBankPagingIntegrationTest {
    private static final OffsetDateTime BASE = OffsetDateTime.of(2026, 11, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcClient jdbc;

    private String domain;
    private String topicA;
    private String topicB;
    /** Expected order: answered rows by last_answered_at desc, then unseen by created_at desc, id asc. */
    private List<String> expected;

    @BeforeEach
    void seed() throws Exception {
        String prefix = "page-" + UUID.randomUUID().toString().substring(0, 8);
        domain = prefix + "-domain";
        topicA = prefix + ".topic_a";
        topicB = prefix + ".topic%b";
        List<String> ids = new ArrayList<>();
        for (int index = 0; index < 7; index++) {
            String id = prefix + ".q" + index;
            String topic = index % 2 == 0 ? topicA : topicB;
            String type = index < 5 ? "single_choice" : "multiple_choice";
            TestFixtures.insertTopicAndActiveQuestion(jdbc, mapper, domain, topic, "Paging", 3,
                question(id, topic, type, index == 3 ? "Needle Title" : "标题 " + index));
            ids.add(id);
        }
        // q0..q4 created at increasing times; q5 and q6 share a timestamp to exercise the id tie-break.
        for (int index = 0; index < 7; index++) {
            jdbc.sql("UPDATE question SET created_at=:at WHERE id=:id")
                .param("at", BASE.plusHours(Math.min(index, 5))).param("id", ids.get(index)).update();
        }
        // q1 answered most recently, q4 earlier; the rest are unseen.
        reviewState(ids.get(1), BASE.plusDays(3));
        reviewState(ids.get(4), BASE.plusDays(2));
        expected = List.of(ids.get(1), ids.get(4), ids.get(5), ids.get(6), ids.get(3), ids.get(2), ids.get(0));
    }

    @Test
    void keysetPagesWalkTheWholeOrderWithoutGapsOrDuplicates() throws Exception {
        List<String> seen = new ArrayList<>();
        String cursor = null;
        do {
            MockHttpServletRequestBuilder request = list().param("learningState", "all").param("limit", "2");
            if (cursor != null) request.param("cursor", cursor);
            JsonNode page = read(request);
            assertThat(page.path("total").asInt()).isEqualTo(7);
            page.path("items").forEach(item -> seen.add(item.path("id").asText()));
            cursor = page.path("nextCursor").isNull() ? null : page.path("nextCursor").asText();
        } while (cursor != null);
        assertThat(seen).containsExactlyElementsOf(expected);
    }

    @Test
    void filtersRunInSqlWithUnchangedSemantics() throws Exception {
        assertThat(ids(read(list()))).containsExactly(expected.get(0), expected.get(1));
        assertThat(ids(read(list().param("learningState", "unseen")))).hasSize(5);
        assertThat(ids(read(list().param("learningState", "all").param("topicId", topicB))))
            .containsExactly(expected.get(0), expected.get(2), expected.get(4));
        assertThat(ids(read(list().param("learningState", "all").param("type", "multiple_choice"))))
            .containsExactly(expected.get(2), expected.get(3));
        assertThat(ids(read(list().param("learningState", "all").param("q", "needle title"))))
            .containsExactly(expected.get(4));
        assertThat(ids(read(list().param("learningState", "all").param("q", "标题")))).hasSize(6);
        assertThat(read(list().param("learningState", "bogus")).path("total").asInt()).isZero();
        assertThat(read(list().param("learningState", "all").param("result", "correct")).path("total").asInt()).isZero();
    }

    @Test
    void textSearchPagesAndLegacyOffsetCursorsStillWork() throws Exception {
        JsonNode first = read(list().param("learningState", "all").param("q", "标题").param("limit", "4"));
        assertThat(first.path("total").asInt()).isEqualTo(6);
        JsonNode second = read(list().param("learningState", "all").param("q", "标题").param("limit", "4")
            .param("cursor", first.path("nextCursor").asText()));
        List<String> combined = new ArrayList<>(ids(first));
        combined.addAll(ids(second));
        assertThat(combined).containsExactlyElementsOf(expected.stream().filter(id -> !id.equals(expected.get(4))).toList());
        assertThat(second.path("nextCursor").isNull()).isTrue();

        JsonNode legacy = read(list().param("learningState", "all").param("limit", "2").param("cursor", "2"));
        assertThat(ids(legacy)).containsExactly(expected.get(2), expected.get(3));

        mvc.perform(list().param("cursor", "not-a-cursor"))
            .andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(400));
    }

    private MockHttpServletRequestBuilder list() {
        return get("/api/v1/questions").param("domainId", domain);
    }

    private JsonNode read(MockHttpServletRequestBuilder request) throws Exception {
        var response = mvc.perform(request).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        return mapper.readTree(response.getContentAsString());
    }

    private List<String> ids(JsonNode page) {
        List<String> ids = new ArrayList<>();
        page.path("items").forEach(item -> ids.add(item.path("id").asText()));
        return ids;
    }

    private void reviewState(String questionId, OffsetDateTime answeredAt) {
        jdbc.sql("""
                INSERT INTO review_state(user_id, question_id, correct_count, wrong_count, consecutive_correct,
                  interval_days, last_answered_at, next_review_at)
                VALUES ('test-user', :id, 1, 0, 1, 3, :at, :next)
                """).params(Map.of("id", questionId, "at", answeredAt, "next", answeredAt.plusDays(3))).update();
    }

    private JsonNode question(String id, String topic, String type, String title) throws Exception {
        String correct = "single_choice".equals(type) ? "[\"A\"]" : "[\"A\",\"B\"]";
        return mapper.readTree("""
            {"id":"%s","version":1,"status":"active","type":"%s","title":"%s","stem":"Choose",
             "options":[{"id":"A","text":"alpha"},{"id":"B","text":"beta"},{"id":"C","text":"gamma"},{"id":"D","text":"delta"}],
             "correctOptionIds":%s,"topicIds":["%s"],"difficulty":2,"importance":3,
             "explanation":{"conclusion":"test","optionAnalysis":[{},{},{},{}]},
             "sources":[{"url":"https://example.com","title":"Test","accessedAt":"2026-12-01"}],
             "createdBy":"user","promptVersion":"test","createdAt":"2026-12-01T00:00:00Z"}
            """.formatted(id, type, title, correct, topic));
    }
}
