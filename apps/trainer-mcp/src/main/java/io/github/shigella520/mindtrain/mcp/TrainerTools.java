package io.github.shigella520.mindtrain.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * Remote Trainer tool definitions and Core routing.
 *
 * <p>The definitions must equal {@code contracts/mcp/trainer-tools.json}; the plugin bridge is tested against the
 * same golden file, so change all three together.
 */
@Service
public class TrainerTools {
    /** Tools that POST to Core; each accepts an optional caller-supplied idempotency key for safe retries. */
    static final java.util.Set<String> WRITE_TOOLS = java.util.Set.of(
        "create_training_session", "get_next_assignment", "submit_choice_answer", "reject_generated_question",
        "record_interaction", "create_candidate_question", "revise_saved_question", "delete_saved_question",
        "restore_saved_question", "finish_training_session", "preview_training_domain", "confirm_training_domain",
        "discard_training_domain_draft", "preview_knowledge_catalog_import", "apply_knowledge_catalog_import",
        "reject_knowledge_catalog_import");
    static final String IDEMPOTENCY_KEY_DESCRIPTION =
        "Optional idempotency key; reuse the exact same value when retrying the same write after a timeout";

    private final CoreClient core;
    private final ObjectMapper objectMapper;
    private final ArrayNode definitions;
    private final Map<String, JsonNode> schemas = new LinkedHashMap<>();

    public TrainerTools(CoreClient core, ObjectMapper objectMapper) {
        this.core = core;
        this.objectMapper = objectMapper;
        this.definitions = buildDefinitions();
        for (JsonNode definition : definitions) schemas.put(definition.path("name").asText(), definition.path("inputSchema"));
    }

    public ArrayNode definitions() {
        return definitions.deepCopy();
    }

    boolean hasTool(String name) {
        return schemas.containsKey(name);
    }

    /** Validates arguments against the declared input schema and returns model-correctable problems. */
    List<String> validateArguments(String name, JsonNode arguments) {
        return ToolArgumentValidator.validate(schemas.get(name), arguments);
    }

    private ArrayNode buildDefinitions() {
        ArrayNode tools = objectMapper.createArrayNode();
        tools.add(tool("create_training_session", "Create a MindTrain training session for exactly one training domain.", schema(props(
            "domainId", string("Optional training domain ID; required when multiple domains exist"),
            "schedulerProvider", enumeration("Scheduler provider ID; weighted is displayed to users as 加权调度", "weighted")
        ))));
        tools.add(tool("get_next_assignment", "Get the next safe-to-display question or a structured generationProfile.",
            schema(props("sessionId", nonEmpty("Active session ID")), "sessionId")));
        tools.add(tool("submit_choice_answer", "Submit a formal choice answer and receive deterministic grading.",
            schema(props(
                "assignmentId", nonEmpty("Pending assignment ID"),
                "answer", nonEmpty("The user's unmodified answer text")
            ), "assignmentId", "answer")));
        tools.add(tool("reject_generated_question",
            "Reject an unanswered AI-generated question, physically delete it, restore its new-item allowance, and request a replacement next.",
            schema(props("assignmentId", nonEmpty("Pending generated assignment ID")), "assignmentId")));
        tools.add(tool("record_interaction",
            "Record a clarification, hint request, challenge or follow-up without consuming the question.",
            schema(props(
                "sessionId", nonEmpty("Active session ID"),
                "assignmentId", string("Related assignment ID"),
                "eventType", enumeration("Interaction type; defaults to clarification_question",
                    "clarification_question", "hint_requested", "answer_challenge", "explanation_followup"),
                "content", nonEmpty("Interaction text"),
                "model", string("Model identifier when known"),
                "promptVersion", string("Prompt version when known")
            ), "sessionId", "content")));
        tools.add(tool("create_candidate_question",
            "Validate and save a candidate matching the issued generationProfile for its owning session only.",
            schema(props(
                "sessionId", nonEmpty("Owning active session ID"),
                "topicId", nonEmpty("Requested topic ID"),
                "question", object("Complete candidate question object"),
                "attemptType", enumeration("Defaults to main; use follow_up only for a deeper training question",
                    "main", "follow_up"),
                "parentAttemptId", string("Graded parent attempt ID; required when attemptType is follow_up")
            ), "sessionId", "topicId", "question")));
        tools.add(tool("revise_saved_question",
            "Create an immutable next version of an active saved question after explicit user approval.",
            schema(props(
                "questionId", nonEmpty("Active saved question ID"),
                "expectedVersion", version("Current question version returned by revision context; prevents stale overwrites"),
                "changes", object("Only changed fields, such as title, stem, options, explanation or sources"),
                "reason", nonEmpty("Concise reason for the revision audit log"),
                "sourceAssignmentId", string("Assignment that exposed the issue when available"),
                "applyToPendingAssignment", bool("Rebind that pending assignment to the new version atomically"),
                "model", string("Model identifier when known"),
                "promptVersion", string("Prompt version when known")
            ), "questionId", "expectedVersion", "changes", "reason")));
        tools.add(tool("get_question_revision_context",
            "Read authoritative current saved question content and status before or after answering, for maintenance or conflict recovery.",
            schema(props(
                "questionId", nonEmpty("Saved question ID"),
                "expectedVersion", version("Optional expected current version; omit it for conflict recovery"),
                "assignmentId", string("Optional source assignment ID, including an answered or older-version assignment")
            ), "questionId")));
        tools.add(tool("delete_saved_question",
            "Soft-delete a saved question on explicit user request; preserve learning history and cancel pending assignments.",
            schema(props(
                "questionId", nonEmpty("Saved question ID"),
                "expectedVersion", version("Current question version"),
                "reason", nonEmpty("User's reason for deletion"),
                "sourceAssignmentId", string("Optional source assignment ID")
            ), "questionId", "expectedVersion", "reason")));
        tools.add(tool("restore_saved_question",
            "Restore a deleted saved question with its existing review progress; cancelled assignments stay cancelled.",
            schema(props(
                "questionId", nonEmpty("Deleted question ID"),
                "expectedVersion", version("Current question version"),
                "reason", string("Optional user reason for the restore audit log"),
                "sourceAssignmentId", string("Optional source assignment ID")
            ), "questionId", "expectedVersion")));
        tools.add(tool("finish_training_session", "Finish a session and persist its summary.",
            schema(props("sessionId", nonEmpty("Session ID")), "sessionId")));
        tools.add(tool("get_learning_report",
            "Get live daily progress, review and new-item counts, scheduler status, content inventory, and mastery classifications.",
            schema(props())));
        tools.add(tool("get_scheduler_backlog", "Get due backlog and current new-item allowance.",
            schema(props("domainId", string("Optional training domain filter")))));
        tools.add(tool("list_knowledge_domains",
            "List the authenticated user's training domains and catalog coverage; the domains are returned in structuredContent.items.",
            schema(props("query", string("Optional domain name or description filter")))));
        tools.add(tool("get_knowledge_catalog_tree", "Get all root knowledge points and descendants for one domain.",
            schema(props("domainId", nonEmpty("Knowledge domain ID")), "domainId")));
        tools.add(tool("search_knowledge_topics", "Search knowledge points and return their domain and ancestor path.",
            schema(props(
                "query", nonEmpty("Topic name, description or keyword query"),
                "domainId", string("Optional domain filter"),
                "limit", integer("Optional page size from 1 to 100; defaults to 20").put("minimum", 1).put("maximum", 100),
                "cursor", string("Optional cursor returned by a prior search")
            ), "query")));
        tools.add(tool("get_knowledge_topic", "Get one knowledge point with children, relations, sources and coverage.",
            schema(props("topicId", nonEmpty("Knowledge point ID")), "topicId")));
        tools.add(tool("preview_training_domain",
            "Validate and save an immutable training-domain draft from local references or AI dialogue without changing active data.",
            schema(props(
                "originType", enumeration("Draft origin; local_reference requires libraryId", "local_reference", "ai_dialogue"),
                "libraryId", string("Required only for local_reference; never send an absolute path"),
                "context", object("Learning goal, audience, scope, model and prompt version metadata"),
                "proposal", object("Exactly one domain target with topics, relations and source metadata")
            ), "originType", "proposal")));
        tools.add(tool("get_training_domain_draft", "Get a training-domain draft, validation, warnings and persistence diff.",
            schema(props("draftId", nonEmpty("Training-domain draft ID")), "draftId")));
        tools.add(tool("confirm_training_domain", "Save and enable a complete draft after explicit user confirmation.",
            schema(props(
                "draftId", nonEmpty("Training-domain draft ID"),
                "proposalHash", proposalHash()
            ), "draftId", "proposalHash")));
        tools.add(tool("discard_training_domain_draft", "Discard a draft without changing active catalog data.",
            schema(props("draftId", nonEmpty("Training-domain draft ID")), "draftId")));
        tools.add(tool("preview_knowledge_catalog_import",
            "Compatibility alias for preview_training_domain for local-reference clients.",
            schema(props(
                "libraryId", nonEmpty("Local reference library ID; never send an absolute path"),
                "proposal", object("Domains, topics, relations and source metadata proposal")
            ), "libraryId", "proposal")));
        tools.add(tool("get_knowledge_catalog_import", "Get a training-domain preview, validation result and persistence diff.",
            schema(props("importId", nonEmpty("Catalog import ID")), "importId")));
        tools.add(tool("apply_knowledge_catalog_import",
            "Save and enable a previously previewed training domain after explicit user confirmation.",
            schema(props(
                "importId", nonEmpty("Catalog import ID"),
                "proposalHash", proposalHash()
            ), "importId", "proposalHash")));
        tools.add(tool("reject_knowledge_catalog_import", "Discard a training-domain proposal without changing active data.",
            schema(props("importId", nonEmpty("Catalog import ID")), "importId")));
        return tools;
    }

    public JsonNode call(String name, JsonNode arguments) {
        String key = arguments.path("idempotencyKey").asText(null);
        return switch (name) {
            case "create_training_session" -> core.post("/api/v1/sessions", without(arguments, "idempotencyKey"), key);
            case "get_next_assignment" -> core.post("/api/v1/sessions/" + encode(required(arguments, "sessionId")) + "/assignments/next",
                objectMapper.createObjectNode(), key);
            case "submit_choice_answer" -> core.post("/api/v1/assignments/" + encode(required(arguments, "assignmentId")) + "/attempts",
                objectMapper.createObjectNode().put("answer", required(arguments, "answer")), key);
            case "reject_generated_question" -> core.post(
                "/api/v1/assignments/" + encode(required(arguments, "assignmentId")) + "/reject",
                objectMapper.createObjectNode(), key);
            case "record_interaction" -> core.post("/api/v1/sessions/" + encode(required(arguments, "sessionId")) + "/interactions",
                without(arguments, "sessionId", "idempotencyKey"), key);
            case "create_candidate_question" -> core.post("/api/v1/candidates", without(arguments, "idempotencyKey"), key);
            case "revise_saved_question" -> core.post(
                "/api/v1/questions/" + encode(required(arguments, "questionId")) + "/revisions",
                without(arguments, "questionId", "idempotencyKey"), key);
            case "get_question_revision_context" -> core.get(
                "/api/v1/questions/" + encode(required(arguments, "questionId")) + "/revision-context"
                    + revisionQuery(arguments));
            case "delete_saved_question", "restore_saved_question" -> core.post(
                "/api/v1/questions/" + encode(required(arguments, "questionId"))
                    + ("delete_saved_question".equals(name) ? "/delete" : "/restore"),
                without(arguments, "questionId", "idempotencyKey"), key);
            case "finish_training_session" -> core.post("/api/v1/sessions/" + encode(required(arguments, "sessionId")) + "/finish",
                objectMapper.createObjectNode(), key);
            case "get_learning_report" -> core.get("/api/v1/reports/overview");
            case "get_scheduler_backlog" -> core.get(
                "/api/v1/schedulers/backlog" + query(arguments, "domainId", "domainId"));
            case "list_knowledge_domains" -> core.get("/api/v1/catalog/domains" + query(arguments, "query", "q"));
            case "get_knowledge_catalog_tree" -> core.get(
                "/api/v1/catalog/domains/" + encode(required(arguments, "domainId")) + "/tree");
            case "search_knowledge_topics" -> core.get("/api/v1/catalog/topics/search" + searchQuery(arguments));
            case "get_knowledge_topic" -> core.get(
                "/api/v1/catalog/topics/" + encode(required(arguments, "topicId")));
            case "preview_training_domain" -> core.post("/api/v1/catalog/drafts/preview",
                without(arguments, "idempotencyKey"), key);
            case "get_training_domain_draft" -> core.get(
                "/api/v1/catalog/drafts/" + encode(required(arguments, "draftId")));
            case "confirm_training_domain" -> core.post(
                "/api/v1/catalog/drafts/" + encode(required(arguments, "draftId")) + "/confirm",
                objectMapper.createObjectNode().put("proposalHash", required(arguments, "proposalHash")), key);
            case "discard_training_domain_draft" -> core.post(
                "/api/v1/catalog/drafts/" + encode(required(arguments, "draftId")) + "/discard",
                objectMapper.createObjectNode(), key);
            case "preview_knowledge_catalog_import" -> core.post("/api/v1/catalog/imports/preview",
                without(arguments, "idempotencyKey"), key);
            case "get_knowledge_catalog_import" -> core.get(
                "/api/v1/catalog/imports/" + encode(required(arguments, "importId")));
            case "apply_knowledge_catalog_import" -> core.post(
                "/api/v1/catalog/imports/" + encode(required(arguments, "importId")) + "/apply",
                objectMapper.createObjectNode().put("proposalHash", required(arguments, "proposalHash")), key);
            case "reject_knowledge_catalog_import" -> core.post(
                "/api/v1/catalog/imports/" + encode(required(arguments, "importId")) + "/reject",
                objectMapper.createObjectNode(), key);
            default -> throw new ToolArgumentException("Unknown tool: " + name);
        };
    }

    private ObjectNode without(JsonNode source, String... names) {
        ObjectNode result = source.deepCopy();
        for (String name : names) result.remove(name);
        return result;
    }

    private String revisionQuery(JsonNode arguments) {
        List<String> params = new java.util.ArrayList<>();
        for (String field : List.of("assignmentId", "expectedVersion")) {
            if (arguments.hasNonNull(field)) params.add(field + "=" + encode(arguments.path(field).asText()));
        }
        return params.isEmpty() ? "" : "?" + String.join("&", params);
    }

    private String query(JsonNode arguments, String argumentName, String parameterName) {
        String value = arguments.path(argumentName).asText("").trim();
        return value.isEmpty() ? "" : "?" + parameterName + "=" + encode(value);
    }

    private String searchQuery(JsonNode arguments) {
        StringBuilder query = new StringBuilder("?q=").append(encode(required(arguments, "query")));
        appendQuery(query, "domainId", arguments.path("domainId").asText(""));
        if (arguments.hasNonNull("limit")) appendQuery(query, "limit", Integer.toString(arguments.path("limit").asInt()));
        appendQuery(query, "cursor", arguments.path("cursor").asText(""));
        return query.toString();
    }

    private void appendQuery(StringBuilder query, String name, String value) {
        if (value != null && !value.isBlank()) query.append('&').append(name).append('=').append(encode(value));
    }

    private String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String required(JsonNode arguments, String field) {
        String value = arguments.path(field).asText();
        if (value.isBlank()) throw new ToolArgumentException(field + " is required and must not be blank");
        return value;
    }

    private ObjectNode tool(String name, String description, ObjectNode inputSchema) {
        ObjectNode tool = objectMapper.createObjectNode();
        tool.put("name", name);
        tool.put("description", description);
        if (WRITE_TOOLS.contains(name)) {
            ((ObjectNode) inputSchema.path("properties")).set("idempotencyKey",
                string(IDEMPOTENCY_KEY_DESCRIPTION).put("minLength", 1).put("maxLength", 200));
        }
        tool.set("inputSchema", inputSchema);
        return tool;
    }

    private ObjectNode props(Object... namesAndSchemas) {
        ObjectNode properties = objectMapper.createObjectNode();
        for (int index = 0; index < namesAndSchemas.length; index += 2) {
            properties.set((String) namesAndSchemas[index], (JsonNode) namesAndSchemas[index + 1]);
        }
        return properties;
    }

    private ObjectNode schema(ObjectNode properties, String... required) {
        ObjectNode schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        schema.set("properties", properties);
        schema.set("required", objectMapper.valueToTree(List.of(required)));
        schema.put("additionalProperties", false);
        return schema;
    }

    private ObjectNode string(String description) {
        return typed("string", description);
    }

    private ObjectNode nonEmpty(String description) {
        return string(description).put("minLength", 1);
    }

    private ObjectNode enumeration(String description, String... values) {
        ObjectNode node = string(description);
        node.set("enum", objectMapper.valueToTree(List.of(values)));
        return node;
    }

    private ObjectNode proposalHash() {
        return string("Exact lowercase hex SHA-256 proposalHash returned by preview").put("pattern", "^[0-9a-f]{64}$");
    }

    private ObjectNode version(String description) {
        return integer(description).put("minimum", 1);
    }

    private ObjectNode integer(String description) {
        return typed("integer", description);
    }

    private ObjectNode object(String description) {
        return typed("object", description);
    }

    private ObjectNode bool(String description) {
        return typed("boolean", description);
    }

    private ObjectNode typed(String type, String description) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("type", type);
        node.put("description", description);
        return node;
    }

    /** Arguments the model can correct; reported as an isError tool result rather than a JSON-RPC error. */
    static class ToolArgumentException extends IllegalArgumentException {
        ToolArgumentException(String message) {
            super(message);
        }
    }
}
