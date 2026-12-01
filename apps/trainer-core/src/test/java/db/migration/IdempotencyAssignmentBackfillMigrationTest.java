package db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;

class IdempotencyAssignmentBackfillMigrationTest {
    @Test
    void copiesPresentedAssignmentIdsAndLeavesOtherRecordsUntouched() throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:v11-backfill;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "")) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("""
                    CREATE TABLE idempotency_record(
                      user_id VARCHAR(120) NOT NULL, idempotency_key VARCHAR(200) NOT NULL,
                      operation VARCHAR(120) NOT NULL, response_json TEXT, assignment_id VARCHAR(120),
                      PRIMARY KEY(user_id, idempotency_key, operation))
                    """);
            }
            insert(connection, "k1", "next-assignment:s1", "{\"status\":\"assignment\",\"assignment\":{\"assignmentId\":\"a-1\"}}");
            insert(connection, "k2", "next-assignment:s1", "{\"status\":\"generation_required\",\"assignment\":null}");
            insert(connection, "k3", "next-assignment:s1", "not json");
            insert(connection, "k4", "submit-attempt:a-1", "{\"assignmentId\":\"a-1\"}");

            Context context = mock(Context.class);
            when(context.getConnection()).thenReturn(connection);
            new V11__backfill_idempotency_assignment_ids().migrate(context);

            assertThat(assignmentId(connection, "k1")).isEqualTo("a-1");
            assertThat(assignmentId(connection, "k2")).isNull();
            assertThat(assignmentId(connection, "k3")).isNull();
            assertThat(assignmentId(connection, "k4")).isNull();
        }
    }

    private void insert(Connection connection, String key, String operation, String response) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO idempotency_record(user_id, idempotency_key, operation, response_json) VALUES ('u', ?, ?, ?)")) {
            statement.setString(1, key);
            statement.setString(2, operation);
            statement.setString(3, response);
            statement.executeUpdate();
        }
    }

    private String assignmentId(Connection connection, String key) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT assignment_id FROM idempotency_record WHERE idempotency_key = ?")) {
            statement.setString(1, key);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getString(1);
            }
        }
    }
}
