package io.github.shigella520.mindtrain.core;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import io.github.shigella520.mindtrain.core.identity.IdentityService;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "mindtrain.security.enabled=true",
    "mindtrain.security.public-dashboard-enabled=true"
})
@AutoConfigureMockMvc
class PublicDashboardSecurityIntegrationTest {
    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcClient jdbc;

    @Test
    void dashboardRequestsWithCredentialsAreAuthenticatedNormally() throws Exception {
        String userId = "dashboard-user-" + UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.sql("INSERT INTO app_user(id, display_name, token_hash, created_at) VALUES (:id, 'Other', :hash, :at)")
            .param("id", userId).param("hash", IdentityService.hash("other-user-token")).param("at", now).update();
        jdbc.sql("""
                INSERT INTO knowledge_domain(id,user_id,name,content_json,created_at,origin_type,sort_order,updated_at)
                VALUES ('other-domain',:userId,'Other','{}',:at,'legacy',0,:at)
                """).param("userId", userId).param("at", now).update();

        mvc.perform(get("/api/v1/reports/overview").header("Authorization", "Bearer other-user-token"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.knowledgeDomainCount").value(1));
        mvc.perform(get("/api/v1/reports/overview"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.knowledgeDomainCount").value(0));
        mvc.perform(get("/api/v1/reports/overview").header("Authorization", "Bearer wrong-token"))
            .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/schedulers/backlog").header("Authorization", "Basic abc"))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void onlyDashboardReadsAreAnonymous() throws Exception {
        mvc.perform(get("/api/v1/reports/overview"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.knowledgeDomainCount").isNumber())
            .andExpect(jsonPath("$.knowledgeTopicCount").isNumber());
        mvc.perform(get("/api/v1/schedulers/backlog"))
            .andExpect(status().isOk());

        mvc.perform(post("/api/v1/sessions")
                .header("Idempotency-Key", "anonymous-session")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isUnauthorized());

        mvc.perform(get("/api/v1/settings/training"))
            .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/catalog/domains"))
            .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/questions"))
            .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/imports/missing"))
            .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/questions/java.concurrency.volatile.001/revisions")
                .header("Idempotency-Key", "anonymous-revision")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"changes\":{\"stem\":\"x\"},\"reason\":\"x\"}"))
            .andExpect(status().isUnauthorized());
    }
}
