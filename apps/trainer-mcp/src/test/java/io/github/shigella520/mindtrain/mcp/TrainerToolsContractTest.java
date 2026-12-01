package io.github.shigella520.mindtrain.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The remote tool definitions are a cross-component contract shared with the plugin bridge.
 * Regenerate the golden file deliberately with {@code -Dmindtrain.updateToolContract=true}, then update the bridge.
 */
class TrainerToolsContractTest {
    static final Path GOLDEN = Path.of("../../contracts/mcp/trainer-tools.json");
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final TrainerTools tools = new TrainerTools(null, objectMapper);

    @Test
    void definitionsEqualCheckedInGoldenFile() throws Exception {
        JsonNode definitions = tools.definitions();
        if (Boolean.getBoolean("mindtrain.updateToolContract")) {
            Files.createDirectories(GOLDEN.getParent());
            Files.writeString(GOLDEN, objectMapper.copy().enable(SerializationFeature.INDENT_OUTPUT)
                .writeValueAsString(definitions) + "\n");
        }
        JsonNode golden = objectMapper.readTree(Files.readString(GOLDEN));
        List<String> goldenNames = new ArrayList<>();
        golden.forEach(tool -> goldenNames.add(tool.path("name").asText()));
        List<String> names = new ArrayList<>();
        definitions.forEach(tool -> names.add(tool.path("name").asText()));
        assertThat(names).isEqualTo(goldenNames);
        for (int index = 0; index < definitions.size(); index++) {
            assertThat(definitions.get(index)).as(names.get(index)).isEqualTo(golden.get(index));
        }
    }

    @Test
    void schemasAreClosedObjectsAndWriteToolsDeclareIdempotencyKey() {
        for (JsonNode tool : tools.definitions()) {
            JsonNode schema = tool.path("inputSchema");
            assertThat(schema.path("type").asText()).isEqualTo("object");
            assertThat(schema.path("additionalProperties").asBoolean(true)).as(tool.path("name").asText()).isFalse();
            for (JsonNode required : schema.path("required")) {
                assertThat(schema.path("properties").has(required.asText())).isTrue();
            }
            assertThat(schema.path("properties").has("idempotencyKey"))
                .isEqualTo(TrainerTools.WRITE_TOOLS.contains(tool.path("name").asText()));
        }
    }

    @Test
    void validatorReportsCorrectableProblems() throws Exception {
        assertThat(tools.validateArguments("submit_choice_answer",
            objectMapper.readTree("{\"assignmentId\":\"a1\",\"answer\":\"A\",\"idempotencyKey\":\"k\"}"))).isEmpty();
        assertThat(tools.validateArguments("submit_choice_answer", objectMapper.readTree("{\"assignmentId\":\"a1\"}")))
            .containsExactly("answer is required");
        assertThat(tools.validateArguments("submit_choice_answer", objectMapper.readTree("[]")))
            .containsExactly("arguments must be a JSON object");
        assertThat(tools.validateArguments("search_knowledge_topics",
            objectMapper.readTree("{\"query\":\"x\",\"limit\":101,\"extra\":true}")))
            .containsExactlyInAnyOrder("limit must be at most 100", "extra is not a supported argument");
        assertThat(tools.validateArguments("record_interaction",
            objectMapper.readTree("{\"sessionId\":\"s\",\"content\":\"c\",\"eventType\":\"chat\"}")))
            .containsExactly("eventType must be one of clarification_question, hint_requested, answer_challenge, explanation_followup");
        assertThat(tools.validateArguments("revise_saved_question",
            objectMapper.readTree("{\"questionId\":\"q\",\"expectedVersion\":\"1\",\"changes\":{},\"reason\":\"r\"}")))
            .containsExactly("expectedVersion must be an integer");
        assertThat(tools.validateArguments("confirm_training_domain",
            objectMapper.readTree("{\"draftId\":\"d\",\"proposalHash\":\"sha256:abc\"}")))
            .containsExactly("proposalHash must match ^[0-9a-f]{64}$");
        assertThat(tools.validateArguments("create_training_session",
            objectMapper.readTree("{\"domainId\":null,\"schedulerProvider\":\"weighted\"}"))).isEmpty();
    }
}
