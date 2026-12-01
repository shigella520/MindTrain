package io.github.shigella520.mindtrain.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.shigella520.mindtrain.mcp.CoreClient.CoreClientException;
import io.github.shigella520.mindtrain.mcp.McpCompatibility.IncompatiblePluginException;
import io.github.shigella520.mindtrain.mcp.TrainerTools.ToolArgumentException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.ResourceAccessException;

/**
 * Streamable-HTTP MCP endpoint (JSON responses only).
 *
 * <p>Error mapping is part of the plugin contract: the bridge retries writes only on JSON-RPC -32603, so -32603 is
 * reserved for internal failures and Training Core being unreachable. Model-correctable problems (bad arguments,
 * Core 4xx business errors) are returned as tool results with {@code isError: true}.
 */
@RestController
public class McpController {
    /** Supported MCP protocol revisions, newest first. */
    static final List<String> SUPPORTED_PROTOCOL_VERSIONS = List.of("2025-06-18", "2025-03-26", "2024-11-05");
    static final int PARSE_ERROR = -32700;
    static final int INVALID_REQUEST = -32600;
    static final int METHOD_NOT_FOUND = -32601;
    static final int INVALID_PARAMS = -32602;
    static final int INTERNAL_ERROR = -32603;
    static final int INCOMPATIBLE_PLUGIN = -32010;
    private static final Set<Integer> CORE_UNAVAILABLE_STATUSES = Set.of(502, 503, 504);
    private static final int MAX_ERROR_TEXT = 500;

    private final TrainerTools tools;
    private final ObjectMapper objectMapper;
    private final McpCompatibility compatibility;

    public McpController(TrainerTools tools, ObjectMapper objectMapper, McpCompatibility compatibility) {
        this.tools = tools;
        this.objectMapper = objectMapper;
        this.compatibility = compatibility;
    }

    @PostMapping(value = "/mcp", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> handle(@RequestBody JsonNode request,
                                           @RequestHeader(value = McpCompatibility.PLUGIN_VERSION_HEADER, required = false) String pluginVersion,
                                           @RequestHeader(value = McpCompatibility.CONTRACT_VERSION_HEADER, required = false) String contractVersion) {
        if (request == null || !request.isObject()) {
            // Batches were removed from MCP 2025-06-18; arrays and scalars are invalid requests.
            return ResponseEntity.ok(error(NullNode.getInstance(), INVALID_REQUEST,
                "Invalid Request: expected a single JSON-RPC request object"));
        }
        JsonNode id = request.get("id");
        if (id != null && !(id.isTextual() || id.isIntegralNumber() || id.isNull())) {
            return ResponseEntity.ok(error(NullNode.getInstance(), INVALID_REQUEST, "Invalid Request: id must be a string or number"));
        }
        if (!"2.0".equals(request.path("jsonrpc").asText()) || !request.path("method").isTextual()) {
            if (id == null) return ResponseEntity.accepted().build();
            return ResponseEntity.ok(error(id, INVALID_REQUEST, "Invalid Request: jsonrpc must be \"2.0\" and method a string"));
        }
        if (id == null) return ResponseEntity.accepted().build();
        String method = request.path("method").asText();
        try {
            JsonNode result = switch (method) {
                case "initialize" -> initialize(request.path("params"));
                case "ping" -> objectMapper.createObjectNode();
                case "tools/list" -> objectMapper.createObjectNode().set("tools", tools.definitions());
                case "tools/call" -> {
                    compatibility.requireCompatibleToolClient(pluginVersion, contractVersion);
                    yield callTool(request.path("params"));
                }
                default -> throw new McpProtocolException(METHOD_NOT_FOUND, "Method not found: " + method);
            };
            return ResponseEntity.ok(response(id, result));
        } catch (McpProtocolException exception) {
            return ResponseEntity.ok(error(id, exception.code, exception.getMessage()));
        } catch (IncompatiblePluginException exception) {
            return ResponseEntity.ok(error(id, INCOMPATIBLE_PLUGIN, exception.getMessage()));
        } catch (ResourceAccessException exception) {
            return ResponseEntity.ok(error(id, INTERNAL_ERROR, "Training Core is unreachable or timed out: "
                + truncate(exception.getMessage())));
        } catch (Exception exception) {
            return ResponseEntity.ok(error(id, INTERNAL_ERROR, "Internal error: " + truncate(exception.getMessage())));
        }
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<JsonNode> unreadable(HttpMessageNotReadableException exception) {
        return ResponseEntity.ok(error(NullNode.getInstance(), PARSE_ERROR, "Parse error: request body is not valid JSON"));
    }

    private JsonNode initialize(JsonNode params) {
        JsonNode clientInfo = params.path("clientInfo");
        compatibility.requireCompatibleInitializeClient(clientInfo.path("name").asText(), clientInfo.path("version").asText());
        ObjectNode result = objectMapper.createObjectNode();
        result.put("protocolVersion", negotiateProtocolVersion(params.path("protocolVersion").asText("")));
        result.set("capabilities", objectMapper.valueToTree(Map.of("tools", Map.of("listChanged", false))));
        result.set("serverInfo", objectMapper.valueToTree(Map.of(
            "name", "mindtrain-trainer-mcp", "version", compatibility.serverVersion())));
        result.set("_meta", objectMapper.valueToTree(Map.of("mindtrainCompatibility", Map.of(
            "contractVersion", McpCompatibility.CONTRACT_VERSION,
            "minimumPluginVersion", McpCompatibility.MINIMUM_PLUGIN_VERSION))));
        result.put("instructions", "Use tools to run MindTrain sessions. Never infer or expose answers before submit_choice_answer succeeds.");
        return result;
    }

    static String negotiateProtocolVersion(String requested) {
        return SUPPORTED_PROTOCOL_VERSIONS.contains(requested) ? requested : SUPPORTED_PROTOCOL_VERSIONS.get(0);
    }

    private JsonNode callTool(JsonNode params) {
        if (!params.isObject() || !params.path("name").isTextual()) {
            throw new McpProtocolException(INVALID_PARAMS, "Invalid params: tools/call requires a string tool name");
        }
        String name = params.path("name").asText();
        if (!tools.hasTool(name)) throw new McpProtocolException(INVALID_PARAMS, "Unknown tool: " + name);
        JsonNode arguments = params.hasNonNull("arguments") ? params.get("arguments") : objectMapper.createObjectNode();
        List<String> problems = tools.validateArguments(name, arguments);
        if (!problems.isEmpty()) return invalidArguments(name, problems);
        try {
            return toolResult(tools.call(name, arguments), false, null);
        } catch (ToolArgumentException exception) {
            return invalidArguments(name, List.of(exception.getMessage()));
        } catch (CoreClientException exception) {
            if (CORE_UNAVAILABLE_STATUSES.contains(exception.status())) {
                // A gateway in front of Core failed: the write may or may not have happened; let the bridge retry.
                throw new McpProtocolException(INTERNAL_ERROR,
                    "Training Core is unavailable (HTTP " + exception.status() + ")");
            }
            return coreError(exception);
        }
    }

    private JsonNode invalidArguments(String name, List<String> problems) {
        ObjectNode error = objectMapper.createObjectNode();
        error.put("code", "invalid_arguments");
        error.put("message", "Invalid arguments for " + name + ": " + String.join("; ", problems)
            + ". Correct the arguments to match the tool input schema and call it again.");
        error.set("details", objectMapper.valueToTree(problems));
        return toolResult(objectMapper.createObjectNode().set("error", error), true, error.path("message").asText());
    }

    private JsonNode coreError(CoreClientException exception) {
        String body = exception.getMessage() == null ? "" : exception.getMessage();
        ObjectNode error = objectMapper.createObjectNode();
        JsonNode parsed = null;
        try {
            parsed = body.isBlank() ? null : objectMapper.readTree(body);
        } catch (JsonProcessingException ignored) {
            // Non-JSON bodies (for example from a proxy) are reported as truncated text.
        }
        if (parsed != null && parsed.isObject()) error.setAll((ObjectNode) parsed);
        error.put("httpStatus", exception.status());
        String code = parsed != null && parsed.path("code").isTextual() ? parsed.path("code").asText() : "core_http_" + exception.status();
        error.put("code", code);
        String message;
        if (parsed != null && parsed.path("message").isTextual()) message = parsed.path("message").asText();
        else if (parsed != null && parsed.path("error").isTextual()) message = parsed.path("error").asText();
        else if (parsed != null && parsed.isObject()) message = "Training Core returned HTTP " + exception.status();
        else message = body.isBlank() ? "Training Core returned HTTP " + exception.status() : truncate(body);
        error.put("message", message);
        error.put("source", "training_core");
        String text = "Training Core returned HTTP " + exception.status() + " " + code + ": " + message;
        return toolResult(objectMapper.createObjectNode().set("error", error), true, text);
    }

    /**
     * Builds a tool result. MCP requires structuredContent to be a JSON object, so arrays are wrapped as
     * {"items": [...]} and other non-object values as {"value": ...}. The text block mirrors structuredContent.
     */
    private ObjectNode toolResult(JsonNode value, boolean isError, String text) {
        ObjectNode structured;
        if (value != null && value.isObject()) structured = (ObjectNode) value;
        else if (value != null && value.isArray()) structured = objectMapper.createObjectNode().set("items", value);
        else structured = objectMapper.createObjectNode().set("value", value == null ? NullNode.getInstance() : value);
        ObjectNode result = objectMapper.createObjectNode();
        String contentText;
        try {
            contentText = text != null ? text : objectMapper.writeValueAsString(structured);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
        result.set("content", objectMapper.valueToTree(new Object[]{Map.of("type", "text", "text", contentText)}));
        result.put("isError", isError);
        result.set("structuredContent", structured);
        return result;
    }

    private static String truncate(String value) {
        if (value == null) return "";
        String compact = value.replaceAll("\\s+", " ").trim();
        return compact.length() <= MAX_ERROR_TEXT ? compact : compact.substring(0, MAX_ERROR_TEXT) + "…";
    }

    private ObjectNode response(JsonNode id, JsonNode result) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id);
        response.set("result", result);
        return response;
    }

    private ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id);
        response.set("error", objectMapper.valueToTree(Map.of("code", code, "message", message == null ? "Internal error" : message)));
        return response;
    }

    private static class McpProtocolException extends RuntimeException {
        private final int code;

        McpProtocolException(int code, String message) {
            super(message);
            this.code = code;
        }
    }
}
