package io.github.shigella520.mindtrain.core.support;

import io.github.shigella520.mindtrain.core.api.ApiException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;

/** Small value helpers shared by services (blank handling, offsets, row access). */
public final class Text {
    private Text() {}

    public static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    public static String blankNull(String value) {
        return blank(value) ? null : value;
    }

    public static String blankDefault(String value, String fallback) {
        return blank(value) ? fallback : value;
    }

    public static String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    /** Parses a legacy numeric offset cursor; invalid values raise a 400 with the given error code. */
    public static int parseOffsetCursor(String cursor, String errorCode) {
        if (blank(cursor)) return 0;
        try {
            return Math.max(0, Integer.parseInt(cursor));
        } catch (NumberFormatException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, errorCode, "cursor must be a non-negative integer");
        }
    }

    public static int number(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    public static Map<String, Object> firstRow(List<Map<String, Object>> rows) {
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }
}
