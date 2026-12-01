package db.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Copies the assignment ID out of stored next-assignment responses into the indexed column added by V10.
 * Read-only on the response itself; unparseable or assignment-less responses are left untouched.
 */
public class V11__backfill_idempotency_assignment_ids extends BaseJavaMigration {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public void migrate(Context context) throws Exception {
        Connection connection = context.getConnection();
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT user_id, idempotency_key, operation, response_json
                FROM idempotency_record
                WHERE operation LIKE 'next-assignment:%' AND assignment_id IS NULL AND response_json IS NOT NULL
                """);
             PreparedStatement update = connection.prepareStatement("""
                UPDATE idempotency_record SET assignment_id = ?
                WHERE user_id = ? AND idempotency_key = ? AND operation = ?
                """);
             ResultSet rows = select.executeQuery()) {
            int pending = 0;
            while (rows.next()) {
                String assignmentId = assignmentId(rows.getString("response_json"));
                if (assignmentId == null) continue;
                update.setString(1, assignmentId);
                update.setString(2, rows.getString("user_id"));
                update.setString(3, rows.getString("idempotency_key"));
                update.setString(4, rows.getString("operation"));
                update.addBatch();
                if (++pending >= 500) {
                    update.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) update.executeBatch();
        }
    }

    String assignmentId(String responseJson) {
        try {
            JsonNode id = objectMapper.readTree(responseJson).path("assignment").path("assignmentId");
            return id.isTextual() && !id.asText().isBlank() ? id.asText() : null;
        } catch (Exception exception) {
            return null;
        }
    }
}
