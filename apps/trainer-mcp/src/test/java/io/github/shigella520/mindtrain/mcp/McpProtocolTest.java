package io.github.shigella520.mindtrain.mcp;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import com.fasterxml.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
    "mindtrain.core.base-url=http://127.0.0.1:1",
    "mindtrain.core.token=test",
    "mindtrain.mcp.security.access-token=test-mcp-token"
})
@AutoConfigureMockMvc
class McpProtocolTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper objectMapper;
    @MockitoBean CoreClient coreClient;

    @Test
    void initializesAndListsAllTrainerTools() throws Exception {
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}
                """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.result.protocolVersion").value("2025-03-26"))
            .andExpect(jsonPath("$.result.capabilities.tools").exists())
            .andExpect(jsonPath("$.result.serverInfo.version").value("1.1.0-SNAPSHOT"))
            .andExpect(jsonPath("$.result._meta.mindtrainCompatibility.contractVersion").value(1))
            .andExpect(jsonPath("$.result._meta.mindtrainCompatibility.minimumPluginVersion").value("0.2.0"));

        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}
                """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.result.tools.length()").value(25))
            .andExpect(jsonPath("$.result.tools[0].name").value("create_training_session"));

        when(coreClient.post(anyString(), any(), any())).thenReturn(objectMapper.readTree("""
            {"id":"session-test","status":"active","targetCount":10}
            """));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"create_training_session","arguments":{}}}
                """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.result.isError").value(false))
            .andExpect(jsonPath("$.result.structuredContent.id").value("session-test"));
    }

    @Test
    void proxiesCatalogPreviewAndApply() throws Exception {
        when(coreClient.post(anyString(), any(), any())).thenReturn(objectMapper.readTree("""
            {"importId":"catalog-test","proposalHash":"sha256:test","status":"previewed"}
            """));

        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":6,"method":"tools/call","params":{
                  "name":"preview_knowledge_catalog_import",
                  "arguments":{"libraryId":"java-notes","proposal":{"domains":[],"topics":[],"relations":[],"sources":[]}}
                }}
                """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.result.structuredContent.importId").value("catalog-test"));
        verify(coreClient).post(eq("/api/v1/catalog/imports/preview"), any(), any());

        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":7,"method":"tools/call","params":{
                  "name":"apply_knowledge_catalog_import",
                  "arguments":{"importId":"catalog-test","proposalHash":"%s"}
                }}
                """.formatted("a".repeat(64))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.result.isError").value(false));
        verify(coreClient).post(eq("/api/v1/catalog/imports/catalog-test/apply"), any(), any());
    }

    @Test
    void proxiesKnowledgeCatalogQueriesAndDialogueDrafts() throws Exception {
        when(coreClient.get(anyString())).thenReturn(objectMapper.readTree("[]"));
        when(coreClient.post(anyString(), any(), any())).thenReturn(objectMapper.readTree("""
            {"draftId":"catalog-draft-test","importId":"catalog-draft-test","originType":"ai_dialogue","status":"previewed"}
            """));

        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":8,"method":"tools/call","params":{
                  "name":"search_knowledge_topics","arguments":{"query":"volatile","domainId":"test-domain"}
                }}
                """))
            .andExpect(status().isOk());
        verify(coreClient).get(eq("/api/v1/catalog/topics/search?q=volatile&domainId=test-domain"));

        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":10,"method":"tools/call","params":{
                  "name":"get_scheduler_backlog","arguments":{"domainId":"test-domain"}
                }}
                """))
            .andExpect(status().isOk());
        verify(coreClient).get(eq("/api/v1/schedulers/backlog?domainId=test-domain"));

        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":9,"method":"tools/call","params":{
                  "name":"preview_training_domain","arguments":{
                    "originType":"ai_dialogue","context":{"goal":"Learn Kubernetes"},
                    "proposal":{"domains":[],"topics":[],"relations":[],"sources":[]}
                  }
                }}
                """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.result.structuredContent.originType").value("ai_dialogue"));
        verify(coreClient).post(eq("/api/v1/catalog/drafts/preview"), any(), any());
    }

    @Test
    void proxiesSavedQuestionRevision() throws Exception {
        when(coreClient.post(anyString(), any(), any())).thenReturn(objectMapper.readTree("""
            {"questionId":"java.concurrency.volatile.001","previousVersion":1,"version":2,"status":"active"}
            """));

        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{
                  "name":"revise_saved_question",
                  "arguments":{
                    "questionId":"java.concurrency.volatile.001",
                    "expectedVersion":1,
                    "changes":{"stem":"Revised stem"},
                    "reason":"Improve clarity"
                  }
                }}
                """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.result.isError").value(false))
            .andExpect(jsonPath("$.result.structuredContent.version").value(2));

        verify(coreClient).post(eq("/api/v1/questions/java.concurrency.volatile.001/revisions"), any(), any());
    }

    @Test
    void proxiesQuestionMaintenanceWithOptionalRevisionContext() throws Exception {
        when(coreClient.get(anyString())).thenReturn(objectMapper.readTree("{\"version\":2,\"status\":\"active\"}"));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
            {"jsonrpc":"2.0","id":10,"method":"tools/call","params":{
              "name":"get_question_revision_context","arguments":{"questionId":"test-question"}}}
            """)).andExpect(status().isOk()).andExpect(jsonPath("$.result.isError").value(false));
        verify(coreClient).get(eq("/api/v1/questions/test-question/revision-context"));
        when(coreClient.post(anyString(), any(), any())).thenReturn(objectMapper.readTree("{\"status\":\"deleted\"}"));
        for (String action : java.util.List.of("delete", "restore")) {
            mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":11,"method":"tools/call","params":{
                  "name":"%s_saved_question","arguments":{"questionId":"test-question","expectedVersion":2,"reason":"user request"}}}
                """.formatted(action))).andExpect(status().isOk()).andExpect(jsonPath("$.result.isError").value(false));
            verify(coreClient).post(eq("/api/v1/questions/test-question/" + action), any(), any());
        }
    }

    @Test
    void proxiesGeneratedQuestionRejection() throws Exception {
        when(coreClient.post(anyString(), any(), any())).thenReturn(objectMapper.readTree("""
            {"assignmentId":"assignment-test","questionId":"candidate-test","rejected":true,"physicallyDeleted":true}
            """));

        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{
                  "name":"reject_generated_question","arguments":{"assignmentId":"assignment-test"}
                }}
                """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.result.isError").value(false))
            .andExpect(jsonPath("$.result.structuredContent.physicallyDeleted").value(true));

        verify(coreClient).post(eq("/api/v1/assignments/assignment-test/reject"), any(), any());
    }

    @Test
    void rejectsMissingOrIncorrectBearerToken() throws Exception {
        mvc.perform(post("/mcp").contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}
                """))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.error").value("invalid_or_missing_bearer_token"));

        mvc.perform(post("/mcp")
                .header(HttpHeaders.AUTHORIZATION, "Bearer wrong-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}
                """))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsOutdatedOrUnidentifiedPluginBeforeCallingTools() throws Exception {
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{
                  "clientInfo":{"name":"mindtrain-plugin","version":"0.1.0"}
                }}
                """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.error.code").value(-32010))
            .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("更新或重新安装")));

        mvc.perform(post("/mcp")
                .header(HttpHeaders.AUTHORIZATION, "Bearer test-mcp-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{
                  "name":"create_training_session","arguments":{}
                }}
                """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.error.code").value(-32010))
            .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("未提供兼容性信息")));
    }

    @Test
    void writeToolsDeclareAndForwardIdempotencyKeyWithEncodedPathIds() throws Exception {
        String tools = mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}
                """))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        for (var tool : objectMapper.readTree(tools).path("result").path("tools")) {
            boolean declared = tool.path("inputSchema").path("properties").has("idempotencyKey");
            org.assertj.core.api.Assertions.assertThat(declared)
                .as(tool.path("name").asText())
                .isEqualTo(TrainerTools.WRITE_TOOLS.contains(tool.path("name").asText()));
        }

        when(coreClient.post(anyString(), any(), any())).thenReturn(objectMapper.readTree("{\"correct\":true}"));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"submit_choice_answer",
                  "arguments":{"assignmentId":"a/../b?x","answer":"A","idempotencyKey":"retry-key-1"}}}
                """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.result.isError").value(false));
        verify(coreClient).post(eq("/api/v1/assignments/a%2F..%2Fb%3Fx/attempts"), any(), eq("retry-key-1"));

        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"create_training_session",
                  "arguments":{"domainId":"java","idempotencyKey":"retry-key-2"}}}
                """))
            .andExpect(status().isOk());
        verify(coreClient).post(eq("/api/v1/sessions"),
            org.mockito.ArgumentMatchers.argThat(body -> !body.has("idempotencyKey") && "java".equals(body.path("domainId").asText())),
            eq("retry-key-2"));
    }

    @Test
    void negotiatesProtocolVersion() throws Exception {
        for (String version : java.util.List.of("2025-06-18", "2025-03-26", "2024-11-05")) {
            mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                    {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"%s"}}
                    """.formatted(version)))
                .andExpect(jsonPath("$.result.protocolVersion").value(version));
        }
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2099-01-01"}}
                """))
            .andExpect(jsonPath("$.result.protocolVersion").value("2025-06-18"));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":3,"method":"initialize","params":{}}
                """))
            .andExpect(jsonPath("$.result.protocolVersion").value("2025-06-18"));
    }

    @Test
    void mapsProtocolErrorsToJsonRpcCodes() throws Exception {
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"no_such_tool","arguments":{}}}
                """))
            .andExpect(jsonPath("$.id").value(1))
            .andExpect(jsonPath("$.error.code").value(-32602))
            .andExpect(jsonPath("$.error.message").value("Unknown tool: no_such_tool"));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{}}
                """))
            .andExpect(jsonPath("$.error.code").value(-32602));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":3,"method":"resources/list"}
                """))
            .andExpect(jsonPath("$.error.code").value(-32601));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                [{"jsonrpc":"2.0","id":4,"method":"ping"}]
                """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(org.hamcrest.Matchers.nullValue()))
            .andExpect(jsonPath("$.error.code").value(-32600));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("\"ping\""))
            .andExpect(jsonPath("$.error.code").value(-32600));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"id":5,"method":"ping"}
                """))
            .andExpect(jsonPath("$.id").value(5))
            .andExpect(jsonPath("$.error.code").value(-32600));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("{not json"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.error.code").value(-32700));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                """))
            .andExpect(status().isAccepted());
    }

    @Test
    void invalidArgumentsAreCorrectableToolErrorsNotInternalErrors() throws Exception {
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"submit_choice_answer",
                  "arguments":{"assignmentId":"a1"}}}
                """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.error").doesNotExist())
            .andExpect(jsonPath("$.result.isError").value(true))
            .andExpect(jsonPath("$.result.structuredContent.error.code").value("invalid_arguments"))
            .andExpect(jsonPath("$.result.structuredContent.error.details[0]").value("answer is required"))
            .andExpect(jsonPath("$.result.content[0].text").value(org.hamcrest.Matchers.containsString("answer is required")));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"get_next_assignment",
                  "arguments":{"sessionId":"   "}}}
                """))
            .andExpect(jsonPath("$.result.isError").value(true))
            .andExpect(jsonPath("$.result.structuredContent.error.code").value("invalid_arguments"));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"get_learning_report","arguments":[1]}}
                """))
            .andExpect(jsonPath("$.result.isError").value(true))
            .andExpect(jsonPath("$.result.structuredContent.error.details[0]").value("arguments must be a JSON object"));
        org.mockito.Mockito.verifyNoInteractions(coreClient);
    }

    @Test
    void coreHttpErrorsBecomeStructuredToolErrors() throws Exception {
        when(coreClient.post(anyString(), any(), any())).thenThrow(new CoreClient.CoreClientException(409,
            "{\"code\":\"question_version_conflict\",\"message\":\"expectedVersion 1 is stale\",\"currentVersion\":2}"));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"restore_saved_question",
                  "arguments":{"questionId":"q1","expectedVersion":1}}}
                """))
            .andExpect(jsonPath("$.result.isError").value(true))
            .andExpect(jsonPath("$.result.structuredContent.error.httpStatus").value(409))
            .andExpect(jsonPath("$.result.structuredContent.error.code").value("question_version_conflict"))
            .andExpect(jsonPath("$.result.structuredContent.error.message").value("expectedVersion 1 is stale"))
            .andExpect(jsonPath("$.result.structuredContent.error.currentVersion").value(2))
            .andExpect(jsonPath("$.result.content[0].text").value(
                "Training Core returned HTTP 409 question_version_conflict: expectedVersion 1 is stale"));

        when(coreClient.get(anyString())).thenThrow(new CoreClient.CoreClientException(500, "<html>" + "x".repeat(2000) + "</html>"));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"get_learning_report","arguments":{}}}
                """))
            .andExpect(jsonPath("$.result.isError").value(true))
            .andExpect(jsonPath("$.result.structuredContent.error.httpStatus").value(500))
            .andExpect(jsonPath("$.result.structuredContent.error.code").value("core_http_500"))
            .andExpect(jsonPath("$.result.structuredContent.error.message").value(
                org.hamcrest.Matchers.hasLength(501)));
    }

    @Test
    void coreUnavailabilityIsAnInternalErrorSoTheBridgeRetries() throws Exception {
        when(coreClient.post(anyString(), any(), any()))
            .thenThrow(new org.springframework.web.client.ResourceAccessException("Read timed out"));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"finish_training_session",
                  "arguments":{"sessionId":"s1"}}}
                """))
            .andExpect(jsonPath("$.error.code").value(-32603))
            .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("unreachable or timed out")));

        when(coreClient.get(anyString())).thenThrow(new CoreClient.CoreClientException(503, "Service Unavailable"));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"get_learning_report","arguments":{}}}
                """))
            .andExpect(jsonPath("$.error.code").value(-32603));
    }

    @Test
    void wrapsArrayResultsAsObjectStructuredContent() throws Exception {
        when(coreClient.get(anyString())).thenReturn(objectMapper.readTree("""
            [{"id":"java","name":"Java"}]
            """));
        mvc.perform(authenticatedPost().contentType(MediaType.APPLICATION_JSON).content("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_knowledge_domains","arguments":{}}}
                """))
            .andExpect(jsonPath("$.result.isError").value(false))
            .andExpect(jsonPath("$.result.structuredContent.items[0].id").value("java"))
            .andExpect(jsonPath("$.result.content[0].text").value("{\"items\":[{\"id\":\"java\",\"name\":\"Java\"}]}"));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder authenticatedPost() {
        return post("/mcp")
            .header(HttpHeaders.AUTHORIZATION, "Bearer test-mcp-token")
            .header(McpCompatibility.PLUGIN_VERSION_HEADER, "1.0.1")
            .header(McpCompatibility.CONTRACT_VERSION_HEADER, "1");
    }
}
