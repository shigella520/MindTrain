package io.github.shigella520.mindtrain.core.training;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.shigella520.mindtrain.core.api.ApiException;
import io.github.shigella520.mindtrain.core.support.JsonSupport;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Parses conversational choice answers and grades them by exact option-set equality (100 or 0). */
@Component
public class AnswerGrader {
    static final String NEUTRAL_ANSWER_PROMPT = "请回复选项字母，可用逗号分隔。";
    private static final List<String> OPTION_IDS = List.of("A", "B", "C", "D");
    private static final Pattern COMPACT_OPTIONS = Pattern.compile("^[A-D](?:\\s*[,，/、和及]?\\s*[A-D])*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern MARKED_OPTIONS = Pattern.compile("(?:我?选|选择|答案)\\s*[:：]?\\s*([A-D\\s,，/、和及]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMERIC_OPTIONS = Pattern.compile("^(?:(?:我?选|选择|答案)\\s*[:：]?\\s*)?([1-4](?:\\s*[,，/、和及]?\\s*[1-4])*)$");

    public Grade grade(String rawAnswer, JsonNode question) {
        List<String> selected = normalizeAnswer(rawAnswer, question);
        // Grade by option-set equality; stored legacy content may be unsorted or contain duplicates.
        List<String> correct = JsonSupport.strings(question.path("correctOptionIds")).stream()
            .distinct().sorted().toList();
        boolean isCorrect = Set.copyOf(selected).equals(Set.copyOf(correct));
        return new Grade(selected, correct, isCorrect, isCorrect ? 100 : 0);
    }

    List<String> normalizeAnswer(String raw, JsonNode question) {
        if (raw == null || raw.isBlank()) invalidAnswer();
        String value = raw.trim().toUpperCase();
        String optionExpression = null;
        if (COMPACT_OPTIONS.matcher(value).matches()) optionExpression = value;
        Matcher marked = MARKED_OPTIONS.matcher(value);
        if (optionExpression == null && marked.find()) optionExpression = marked.group(1);
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        Matcher numeric = NUMERIC_OPTIONS.matcher(value);
        if (numeric.matches()) {
            for (char character : numeric.group(1).toCharArray()) {
                if (character >= '1' && character <= '4') selected.add(OPTION_IDS.get(character - '1'));
            }
        }
        if (optionExpression != null) {
            for (char character : optionExpression.toCharArray()) {
                String option = String.valueOf(character);
                if (OPTION_IDS.contains(option)) selected.add(option);
            }
        }
        if (selected.isEmpty()) {
            question.path("options").forEach(option -> {
                if (raw.trim().equals(option.path("text").asText())) selected.add(option.path("id").asText());
            });
        }
        List<String> result = OPTION_IDS.stream().filter(selected::contains).toList();
        if (result.isEmpty() || ("single_choice".equals(question.path("type").asText()) && result.size() != 1)) invalidAnswer();
        return result;
    }

    private void invalidAnswer() {
        throw new ApiException(HttpStatus.BAD_REQUEST, "answer_unparseable", NEUTRAL_ANSWER_PROMPT);
    }

    public record Grade(List<String> selectedOptionIds, List<String> correctOptionIds, boolean correct, int score) {}
}
