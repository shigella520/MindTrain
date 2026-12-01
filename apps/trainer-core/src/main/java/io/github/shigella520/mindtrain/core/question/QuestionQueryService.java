package io.github.shigella520.mindtrain.core.question;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.shigella520.mindtrain.core.api.ApiException;
import io.github.shigella520.mindtrain.core.identity.UserContext;
import io.github.shigella520.mindtrain.core.support.JsonSupport;
import io.github.shigella520.mindtrain.core.support.Text;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class QuestionQueryService {
    private static final String CURSOR_PREFIX = "k1|";
    private static final String LIKE_ESCAPE = " ESCAPE '!'";
    private static final String ROW_COLUMNS = """
            q.id,q.domain_id,q.current_version,qv.type,qv.content_json,q.created_at,q.status,q.deleted_at,q.deletion_reason,
            rs.correct_count,rs.wrong_count,rs.last_answered_at,rs.next_review_at,
            (SELECT a.correct FROM attempt a
             WHERE a.user_id=:userId AND a.question_id=q.id
             ORDER BY a.answered_at DESC LIMIT 1) AS latest_correct
            """;
    private static final String ORDER = " ORDER BY x.last_answered_at DESC NULLS LAST, x.created_at DESC, x.id";
    private static final Comparator<QuestionRow> ROW_ORDER = Comparator
        .comparing(QuestionRow::lastAnsweredAt, Comparator.nullsLast(Comparator.reverseOrder()))
        .thenComparing(QuestionRow::createdAt, Comparator.reverseOrder())
        .thenComparing(QuestionRow::id);

    private final JdbcClient jdbc;
    private final JsonSupport json;

    public QuestionQueryService(JdbcClient jdbc, JsonSupport json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * Filters, orders and pages in SQL with a keyset cursor. A free-text query is narrowed in SQL when that is a
     * guaranteed superset and then matched exactly on id/title/stem. Legacy numeric cursors are still accepted as
     * offsets; returned cursors are opaque keyset tokens.
     */
    public QuestionPage list(String query, String domainId, String topicId, String type,
                             String learningState, String result, int requestedLimit, String cursor, String status) {
        if (!List.of("active", "deleted").contains(status)) throw new ApiException(HttpStatus.BAD_REQUEST,
            "question_status_invalid", "status must be active or deleted");
        String userId = UserContext.requireUserId();
        int limit = Math.max(1, Math.min(requestedLimit <= 0 ? 20 : requestedLimit, 100));
        PageCursor position = parseCursor(cursor);
        String normalized = Text.lower(query);

        Map<String, Object> params = new HashMap<>();
        params.put("userId", userId);
        params.put("status", status);
        StringBuilder inner = new StringBuilder("q.user_id=:userId AND q.status=:status");
        if (!Text.blank(domainId)) {
            inner.append(" AND q.domain_id=:domainId");
            params.put("domainId", domainId);
        }
        if (!Text.blank(type)) {
            inner.append(" AND qv.type=:type");
            params.put("type", type);
        }
        if (!Text.blank(topicId)) {
            // topic_ids_json is a JSON string array, so a quoted element match is exact.
            inner.append(" AND qv.topic_ids_json LIKE :topicPattern").append(LIKE_ESCAPE);
            params.put("topicPattern", "%" + escapeLike(json.write(topicId)) + "%");
        }
        if (!Text.blank(learningState) && !"all".equals(learningState)) {
            inner.append("learned".equals(learningState) ? " AND rs.user_id IS NOT NULL"
                : "unseen".equals(learningState) ? " AND rs.user_id IS NULL" : " AND 1=0");
        }
        boolean textQuery = !normalized.isEmpty();
        if (textQuery && sqlPrefilterSafe(normalized)) {
            inner.append(" AND (LOWER(qv.content_json) LIKE :textPattern").append(LIKE_ESCAPE)
                .append(" OR LOWER(q.id) LIKE :textPattern").append(LIKE_ESCAPE).append(')');
            params.put("textPattern", "%" + escapeLike(normalized) + "%");
        }
        StringBuilder outer = new StringBuilder(" WHERE 1=1");
        if (!Text.blank(result) && !"all".equals(result)) {
            outer.append("correct".equals(result) ? " AND x.latest_correct = TRUE"
                : "wrong".equals(result) ? " AND x.latest_correct = FALSE" : " AND 1=0");
        }
        String base = "SELECT * FROM (SELECT " + ROW_COLUMNS
            + " FROM question q"
            + " JOIN question_version qv ON qv.question_id=q.id AND qv.version=q.current_version"
            + " LEFT JOIN review_state rs ON rs.question_id=q.id AND rs.user_id=:userId"
            + " WHERE " + inner + ") x" + outer;

        if (textQuery) {
            List<QuestionRow> matches = query(base + ORDER, params).stream()
                .filter(row -> searchable(row).contains(normalized)).toList();
            int from = position.startIndex(matches);
            int to = Math.min(from + limit, matches.size());
            List<QuestionRow> page = matches.subList(from, to);
            return new QuestionPage(page.stream().map(this::summary).toList(), matches.size(),
                to < matches.size() ? encodeCursor(page.get(page.size() - 1)) : null);
        }

        int total = jdbc.sql("SELECT COUNT(*) FROM (" + base + ") counted").params(params)
            .query(Integer.class).single();
        StringBuilder pageSql = new StringBuilder(base);
        position.appendKeyset(pageSql, params);
        pageSql.append(ORDER).append(" LIMIT :pageLimit");
        params.put("pageLimit", limit + 1);
        if (position.offset() > 0) {
            pageSql.append(" OFFSET :pageOffset");
            params.put("pageOffset", position.offset());
        }
        List<QuestionRow> rows = query(pageSql.toString(), params);
        boolean more = rows.size() > limit;
        List<QuestionRow> page = more ? rows.subList(0, limit) : rows;
        return new QuestionPage(page.stream().map(this::summary).toList(), total,
            more ? encodeCursor(page.get(page.size() - 1)) : null);
    }

    public QuestionDetail detail(String questionId) {
        String userId = UserContext.requireUserId();
        QuestionRow row = current(questionId, userId);
        List<AttemptSummary> attempts = jdbc.sql("""
                SELECT a.id,a.question_version,a.selected_option_ids_json,a.correct,a.score,a.answered_at,v.content_json
                FROM attempt a JOIN question_version v ON v.question_id=a.question_id AND v.version=a.question_version
                WHERE a.user_id=:userId AND a.question_id=:questionId
                ORDER BY a.answered_at DESC LIMIT 20
                """).param("userId", userId).param("questionId", questionId)
            .query((rs, rowNum) -> new AttemptSummary(rs.getString("id"), rs.getInt("question_version"),
                JsonSupport.strings(json.read(rs.getString("selected_option_ids_json"))),
                rs.getBoolean("correct"), rs.getInt("score"),
                rs.getObject("answered_at", OffsetDateTime.class), json.read(rs.getString("content_json")))).list();
        boolean answerVisible = jdbc.sql("""
            SELECT COUNT(*) FROM attempt WHERE user_id=:userId AND question_id=:id AND question_version=:version
            """).param("userId", userId).param("id", questionId).param("version", row.version()).query(Integer.class).single() > 0;
        JsonNode presentation = row.content().deepCopy();
        if (!answerVisible && presentation.isObject()) {
            ((com.fasterxml.jackson.databind.node.ObjectNode) presentation).remove(List.of("correctOptionIds", "explanation"));
        }
        return new QuestionDetail(summary(row), answerVisible, presentation, attempts);
    }

    public RevisionContext revisionContext(String questionId, String assignmentId, Integer expectedVersion) {
        String userId = UserContext.requireUserId();
        QuestionRow row = current(questionId, userId);
        if (expectedVersion != null && row.version() != expectedVersion) {
            throw new ApiException(HttpStatus.CONFLICT, "question_version_conflict",
                "Question current version is " + row.version() + ", not " + expectedVersion);
        }
        SourceAssignment source = null;
        if (!Text.blank(assignmentId)) {
            source = jdbc.sql("""
                SELECT a.question_version,a.status FROM assignment a JOIN training_session s ON s.id=a.session_id
                WHERE a.id=:assignmentId AND a.question_id=:questionId AND s.user_id=:userId
                """).param("assignmentId", assignmentId).param("questionId", questionId)
                .param("userId", userId).query((rs, n) -> new SourceAssignment(rs.getInt("question_version"), rs.getString("status")))
                .optional().orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "revision_assignment_invalid",
                    "Source assignment does not belong to this question and user"));
        }
        return new RevisionContext(questionId, row.version(), assignmentId, row.content(), row.status(),
            source == null ? null : source.version(), source == null ? null : source.status());
    }

    private QuestionRow current(String questionId, String userId) {
        return jdbc.sql("SELECT " + ROW_COLUMNS + """
                FROM question q JOIN question_version qv ON qv.question_id=q.id AND qv.version=q.current_version
                LEFT JOIN review_state rs ON rs.question_id=q.id AND rs.user_id=:userId
                WHERE q.id=:questionId AND q.user_id=:userId AND q.status IN ('active','deleted')
                """).param("questionId", questionId).param("userId", userId)
            .query((rs, rowNum) -> mapRow(rs))
            .optional().orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "question_not_found", "Question was not found"));
    }

    private List<QuestionRow> query(String sql, Map<String, Object> params) {
        return jdbc.sql(sql).params(params).query((rs, rowNum) -> mapRow(rs)).list();
    }

    private QuestionRow mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new QuestionRow(rs.getString("id"), rs.getString("domain_id"), rs.getInt("current_version"),
            rs.getString("type"), json.read(rs.getString("content_json")),
            rs.getObject("created_at", OffsetDateTime.class), nullableInt(rs, "correct_count"),
            nullableInt(rs, "wrong_count"), rs.getObject("last_answered_at", OffsetDateTime.class),
            rs.getObject("next_review_at", OffsetDateTime.class),
            nullableBoolean(rs, "latest_correct"), rs.getString("status"),
            rs.getObject("deleted_at", OffsetDateTime.class), rs.getString("deletion_reason"));
    }

    private QuestionSummary summary(QuestionRow row) {
        int correct = row.correctCount() == null ? 0 : row.correctCount();
        int wrong = row.wrongCount() == null ? 0 : row.wrongCount();
        JsonNode content = row.content();
        return new QuestionSummary(row.id(), row.domainId(), row.version(), row.type(),
            content.path("title").asText(), content.path("stem").asText(),
            JsonSupport.strings(content.path("topicIds")), content.path("difficulty").asInt(),
            content.path("sources"), correct + wrong, correct, wrong,
            row.lastAnsweredAt(), row.nextReviewAt(), row.createdAt(), row.status(), row.deletedAt(), row.deletionReason());
    }

    private String searchable(QuestionRow row) {
        return Text.lower(row.id() + " " + row.content().path("title").asText() + " " + row.content().path("stem").asText());
    }

    /**
     * The SQL prefilter must never drop a row the exact match would keep. That holds when the needle has no
     * whitespace (it cannot span the id/title/stem joins), no characters JSON escapes, and only ASCII or caseless
     * characters (so database LOWER agrees with Java lower-casing regardless of collation).
     */
    static boolean sqlPrefilterSafe(String needle) {
        for (int index = 0; index < needle.length(); index++) {
            char character = needle.charAt(index);
            if (Character.isWhitespace(character) || character < 0x20 || character == '"' || character == '\\') return false;
            if (Character.isSurrogate(character)) return false;
            if (character > 0x7f && (Character.toLowerCase(character) != character
                || Character.toUpperCase(character) != character)) return false;
        }
        return true;
    }

    private static String escapeLike(String value) {
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    private Integer nullableInt(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private Boolean nullableBoolean(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        boolean value = rs.getBoolean(column);
        return rs.wasNull() ? null : value;
    }

    private String encodeCursor(QuestionRow row) {
        String raw = CURSOR_PREFIX + (row.lastAnsweredAt() == null ? "" : row.lastAnsweredAt().toString())
            + "|" + row.createdAt() + "|" + row.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private PageCursor parseCursor(String cursor) {
        if (Text.blank(cursor)) return PageCursor.START;
        if (cursor.chars().allMatch(Character::isDigit)) {
            return new PageCursor(Text.parseOffsetCursor(cursor, "question_cursor_invalid"), null, null, null);
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!raw.startsWith(CURSOR_PREFIX)) throw new IllegalArgumentException("unknown cursor version");
            String[] parts = raw.substring(CURSOR_PREFIX.length()).split("\\|", 3);
            if (parts.length != 3 || parts[2].isEmpty()) throw new IllegalArgumentException("malformed cursor");
            return new PageCursor(0, parts[0].isEmpty() ? null : OffsetDateTime.parse(parts[0]),
                OffsetDateTime.parse(parts[1]), parts[2]);
        } catch (IllegalArgumentException | DateTimeParseException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "question_cursor_invalid",
                "cursor must be a nextCursor value returned by this endpoint");
        }
    }

    /** Either a legacy offset or the (lastAnsweredAt, createdAt, id) of the previous page's last row. */
    private record PageCursor(int offset, OffsetDateTime lastAnsweredAt, OffsetDateTime createdAt, String id) {
        static final PageCursor START = new PageCursor(0, null, null, null);

        boolean keyset() {
            return id != null;
        }

        void appendKeyset(StringBuilder sql, Map<String, Object> params) {
            if (!keyset()) return;
            String tieBreak = "(x.created_at < :cursorCreated OR (x.created_at = :cursorCreated AND x.id > :cursorId))";
            if (lastAnsweredAt == null) {
                sql.append(" AND x.last_answered_at IS NULL AND ").append(tieBreak);
            } else {
                sql.append(" AND (x.last_answered_at < :cursorLast OR x.last_answered_at IS NULL")
                    .append(" OR (x.last_answered_at = :cursorLast AND ").append(tieBreak).append("))");
                params.put("cursorLast", lastAnsweredAt);
            }
            params.put("cursorCreated", createdAt);
            params.put("cursorId", id);
        }

        int startIndex(List<QuestionRow> ordered) {
            if (!keyset()) return Math.min(offset, ordered.size());
            for (int index = 0; index < ordered.size(); index++) {
                if (ordered.get(index).id().equals(id)) return index + 1;
            }
            QuestionRow marker = new QuestionRow(id, null, 0, null, null, createdAt, null, null, lastAnsweredAt,
                null, null, null, null, null);
            for (int index = 0; index < ordered.size(); index++) {
                if (ROW_ORDER.compare(ordered.get(index), marker) > 0) return index;
            }
            return ordered.size();
        }
    }

    private record QuestionRow(String id, String domainId, int version, String type, JsonNode content,
                               OffsetDateTime createdAt, Integer correctCount, Integer wrongCount,
                               OffsetDateTime lastAnsweredAt, OffsetDateTime nextReviewAt,
                               Boolean latestCorrect, String status, OffsetDateTime deletedAt, String deletionReason) {}
    public record QuestionPage(List<QuestionSummary> items, int total, String nextCursor) {}
    public record QuestionSummary(String id, String domainId, int version, String type, String title, String stem,
                                  List<String> topicIds, int difficulty, JsonNode sources, int attemptCount,
                                  int correctCount, int wrongCount, OffsetDateTime lastAnsweredAt,
                                  OffsetDateTime nextReviewAt, OffsetDateTime createdAt,
                                  String status, OffsetDateTime deletedAt, String deletionReason) {}
    public record AttemptSummary(String id, int questionVersion, List<String> selectedOptionIds,
                                 boolean correct, int score,
                                 OffsetDateTime answeredAt, JsonNode question) {}
    public record QuestionDetail(QuestionSummary summary, boolean answerVisible, JsonNode question,
                                 List<AttemptSummary> attempts) {}
    private record SourceAssignment(int version, String status) {}
    public record RevisionContext(String questionId, int version, String assignmentId, JsonNode question,
                                  String status, Integer sourceAssignmentVersion, String sourceAssignmentStatus) {}
}
