package io.github.shigella520.mindtrain.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Validates tool arguments against the small JSON Schema subset used by {@link TrainerTools}: object type,
 * required, additionalProperties=false, property type, enum, minimum/maximum, minLength/maxLength and pattern.
 * An explicit JSON null for an optional property is treated as omitted.
 */
final class ToolArgumentValidator {
    private ToolArgumentValidator() {
    }

    static List<String> validate(JsonNode schema, JsonNode arguments) {
        List<String> problems = new ArrayList<>();
        if (arguments == null || !arguments.isObject()) {
            problems.add("arguments must be a JSON object");
            return problems;
        }
        JsonNode properties = schema.path("properties");
        for (JsonNode required : schema.path("required")) {
            JsonNode value = arguments.get(required.asText());
            if (value == null || value.isNull()) problems.add(required.asText() + " is required");
        }
        Iterator<Map.Entry<String, JsonNode>> fields = arguments.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            JsonNode propertySchema = properties.get(field.getKey());
            if (propertySchema == null) {
                if (schema.path("additionalProperties").isBoolean() && !schema.path("additionalProperties").asBoolean()) {
                    problems.add(field.getKey() + " is not a supported argument");
                }
                continue;
            }
            if (!field.getValue().isNull()) validateValue(field.getKey(), propertySchema, field.getValue(), problems);
        }
        return problems;
    }

    private static void validateValue(String name, JsonNode schema, JsonNode value, List<String> problems) {
        String type = schema.path("type").asText();
        boolean typeMatches = switch (type) {
            case "string" -> value.isTextual();
            case "integer" -> value.isIntegralNumber() || (value.isNumber() && value.asDouble() == Math.rint(value.asDouble()));
            case "boolean" -> value.isBoolean();
            case "object" -> value.isObject();
            default -> true;
        };
        if (!typeMatches) {
            problems.add(name + " must be " + ("integer".equals(type) ? "an integer" : "a " + type));
            return;
        }
        if (schema.has("enum")) {
            boolean allowed = false;
            List<String> values = new ArrayList<>();
            for (JsonNode option : schema.get("enum")) {
                values.add(option.asText());
                if (option.equals(value)) allowed = true;
            }
            if (!allowed) problems.add(name + " must be one of " + String.join(", ", values));
        }
        if (value.isTextual()) {
            String text = value.asText();
            if (schema.has("minLength") && text.codePointCount(0, text.length()) < schema.get("minLength").asInt()) {
                problems.add(name + " must not be empty");
            }
            if (schema.has("maxLength") && text.codePointCount(0, text.length()) > schema.get("maxLength").asInt()) {
                problems.add(name + " must be at most " + schema.get("maxLength").asInt() + " characters");
            }
            if (schema.has("pattern") && !Pattern.compile(schema.get("pattern").asText()).matcher(text).find()) {
                problems.add(name + " must match " + schema.get("pattern").asText());
            }
        }
        if (value.isNumber()) {
            if (schema.has("minimum") && value.asDouble() < schema.get("minimum").asDouble()) {
                problems.add(name + " must be at least " + schema.get("minimum").asText());
            }
            if (schema.has("maximum") && value.asDouble() > schema.get("maximum").asDouble()) {
                problems.add(name + " must be at most " + schema.get("maximum").asText());
            }
        }
    }
}
