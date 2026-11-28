package com.example.quickdeploy.controller;

import com.example.quickdeploy.common.GlobalExceptionHandler;
import com.example.quickdeploy.config.ApiTokenFilter;
import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.repository.DatabaseConnectionRepository;
import com.example.quickdeploy.service.DatabaseClient;
import com.example.quickdeploy.service.DatabaseService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DatabaseControllerTest {
    @TempDir Path temporary;
    private MockMvc mvc;
    private static final String CONFIG = """
            {"connectionId":"orders-db","name":"订单库","type":"MYSQL","host":"localhost",
            "database":"orders","username":"reader","password":"super-secret"}
            """;
    private static final String SELECT_ONE_BASE64 =
            Base64.getEncoder().encodeToString("SELECT 1".getBytes(StandardCharsets.UTF_8));

    @BeforeEach
    void setUp() {
        var properties = new DeployProperties();
        properties.setWorkspaceRoot(temporary.toString());
        properties.setApiToken("test-token");
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        var repository = new DatabaseConnectionRepository(properties, mapper);
        mvc = MockMvcBuilders.standaloneSetup(new DatabaseController(new DatabaseService(repository, new DatabaseClient())))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new ApiTokenFilter(properties)).build();
    }

    @Test
    void enforcesExistingApiTokenOnDatabaseEndpoints() throws Exception {
        mvc.perform(get("/api/databases")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/databases").contentType(MediaType.APPLICATION_JSON).content(CONFIG))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/databases/orders-db/query").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sqlBase64\":\"" + SELECT_ONE_BASE64 + "\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void savesListsAndDeletesWithoutReturningPasswords() throws Exception {
        mvc.perform(post("/api/databases").header("X-Deploy-Token", "test-token").contentType(MediaType.APPLICATION_JSON).content(CONFIG))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.port").value(3306))
                .andExpect(jsonPath("$.data.passwordConfigured").value(true))
                .andExpect(jsonPath("$.data.password").doesNotExist()).andExpect(content().string(not(containsString("super-secret"))));
        mvc.perform(get("/api/databases").header("X-Deploy-Token", "test-token"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].connectionId").value("orders-db"))
                .andExpect(jsonPath("$.data[0].password").doesNotExist());
        mvc.perform(delete("/api/databases/orders-db").header("X-Deploy-Token", "test-token"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/databases/orders-db/tables").header("X-Deploy-Token", "test-token"))
                .andExpect(status().isNotFound());
    }

    @Test
    void acceptsOracleConnectionsWithDefaultPortAndValidatesServiceIdentifiers() throws Exception {
        String oracle = CONFIG.replace("MYSQL", "ORACLE");
        mvc.perform(post("/api/databases").header("X-Deploy-Token", "test-token").contentType(MediaType.APPLICATION_JSON).content(oracle))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.type").value("ORACLE"))
                .andExpect(jsonPath("$.data.port").value(1521));
        mvc.perform(post("/api/databases").header("X-Deploy-Token", "test-token").contentType(MediaType.APPLICATION_JSON)
                        .content(oracle.replace("\"database\":\"orders\"", "\"database\":\"SID:ORCL\"")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.database").value("SID:ORCL"));
        mvc.perform(post("/api/databases").header("X-Deploy-Token", "test-token").contentType(MediaType.APPLICATION_JSON)
                        .content(oracle.replace("\"database\":\"orders\"", "\"database\":\"pdb?option=other\"")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void validatesConnectionFieldsAndQueryLimits() throws Exception {
        mvc.perform(post("/api/databases").header("X-Deploy-Token", "test-token").contentType(MediaType.APPLICATION_JSON)
                        .content(CONFIG.replace("orders-db", "../outside")))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/databases").header("X-Deploy-Token", "test-token").contentType(MediaType.APPLICATION_JSON)
                        .content(CONFIG.replace("localhost", "host/?password=other")))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/databases/orders-db/query").header("X-Deploy-Token", "test-token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sqlBase64\":\"" + SELECT_ONE_BASE64 + "\",\"maxRows\":1001}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/databases/orders-db/query").header("X-Deploy-Token", "test-token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sqlBase64\":\" \"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/databases").header("X-Deploy-Token", "test-token").contentType(MediaType.APPLICATION_JSON)
                        .content(CONFIG.replace("MYSQL", "UNKNOWN")))
                .andExpect(status().isBadRequest()).andExpect(content().string(not(containsString("super-secret"))));
    }

    @Test
    void requiresBase64SqlTransportAndNeverEchoesPlainSql() throws Exception {
        mvc.perform(post("/api/databases/orders-db/query").header("X-Deploy-Token", "test-token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sql\":\"SELECT 1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("sqlBase64")))
                .andExpect(content().string(not(containsString("SELECT 1"))));
        mvc.perform(post("/api/databases/orders-db/query").header("X-Deploy-Token", "test-token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sqlBase64\":\"!!!not-base64!!!\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("Base64")));
        mvc.perform(post("/api/databases/unknown-db/query").header("X-Deploy-Token", "test-token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sqlBase64\":\"" + SELECT_ONE_BASE64 + "\",\"maxRows\":200}"))
                .andExpect(status().isNotFound())
                .andExpect(content().string(not(containsString("SELECT 1"))));
    }
}
