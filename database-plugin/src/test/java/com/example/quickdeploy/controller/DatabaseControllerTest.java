package com.example.quickdeploy.controller;

import com.example.quickdeploy.common.GlobalExceptionHandler;
import com.example.quickdeploy.config.WorkspaceProperties;
import com.example.quickdeploy.model.DatabaseConnectionConfig;
import com.example.quickdeploy.model.dto.DatabaseQueryRequest;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Base64;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DatabaseControllerTest {
    @TempDir Path temporary;
    private MockMvc mvc;
    private String jdbcUrl;
    private static final String CONFIG = """
            {"connectionId":"orders-db","name":"订单库","type":"MYSQL","host":"localhost",
            "database":"orders","username":"reader","password":"super-secret"}
            """;
    private static final String SELECT_ONE_BASE64 =
            Base64.getEncoder().encodeToString("SELECT 1".getBytes(StandardCharsets.UTF_8));

    @BeforeEach
    void setUp() {
        var properties = new WorkspaceProperties();
        properties.setWorkspaceRoot(temporary.toString());
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        var repository = new DatabaseConnectionRepository(properties, mapper);
        jdbcUrl = "jdbc:h2:mem:" + temporary.getFileName();
        var client = new DatabaseClient() {
            @Override
            public Connection connect(DatabaseConnectionConfig config) throws SQLException {
                return DriverManager.getConnection(jdbcUrl, config.username(), config.password());
            }
        };
        mvc = MockMvcBuilders.standaloneSetup(new DatabaseController(new DatabaseService(repository, client)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void executesAndCommitsWritesUsingTheSavedDatabaseAccountPermissions() throws Exception {
        try (Connection database = DriverManager.getConnection(jdbcUrl); var statement = database.createStatement()) {
            statement.execute("CREATE TABLE orders (id INT PRIMARY KEY, amount INT)");
            statement.execute("INSERT INTO orders VALUES (1, 10)");
            statement.execute("CREATE USER reader PASSWORD 'super-secret'");
            statement.execute("CREATE USER writer PASSWORD 'super-secret'");
            statement.execute("GRANT SELECT ON orders TO reader");
            statement.execute("GRANT SELECT, UPDATE ON orders TO writer");
            mvc.perform(post("/api/databases").contentType(MediaType.APPLICATION_JSON).content(CONFIG))
                    .andExpect(status().isOk());
            mvc.perform(post("/api/databases").contentType(MediaType.APPLICATION_JSON)
                            .content(CONFIG.replace("orders-db", "orders-dev").replace("\"reader\"", "\"writer\"")))
                    .andExpect(status().isOk());

            String update = "UPDATE orders SET amount = 25 WHERE id = 1";
            mvc.perform(executeSql("orders-db", update)).andExpect(status().isBadRequest());
            mvc.perform(executeSql("orders-dev", update))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.affectedRows").value(1));
            mvc.perform(executeSql("orders-db", "SELECT amount FROM orders WHERE id = 1"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.rows[0][0]").value("25"))
                    .andExpect(jsonPath("$.data.affectedRows").doesNotExist());
        }
    }

    private MockHttpServletRequestBuilder executeSql(String id, String sql) throws Exception {
        return post("/api/databases/{id}/query", id).contentType(MediaType.APPLICATION_JSON)
                .content(new ObjectMapper().writeValueAsString(DatabaseQueryRequest.ofSql(sql, null)));
    }

    @Test
    void savesListsAndDeletesWithoutReturningPasswords() throws Exception {
        mvc.perform(post("/api/databases").contentType(MediaType.APPLICATION_JSON).content(CONFIG))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.port").value(3306))
                .andExpect(jsonPath("$.data.passwordConfigured").value(true))
                .andExpect(jsonPath("$.data.password").doesNotExist()).andExpect(content().string(not(containsString("super-secret"))));
        mvc.perform(get("/api/databases"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].connectionId").value("orders-db"))
                .andExpect(jsonPath("$.data[0].password").doesNotExist());
        mvc.perform(delete("/api/databases/orders-db"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/databases/orders-db/tables"))
                .andExpect(status().isNotFound());
    }

    @Test
    void acceptsOracleConnectionsWithDefaultPortAndValidatesServiceIdentifiers() throws Exception {
        String oracle = CONFIG.replace("MYSQL", "ORACLE");
        mvc.perform(post("/api/databases").contentType(MediaType.APPLICATION_JSON).content(oracle))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.type").value("ORACLE"))
                .andExpect(jsonPath("$.data.port").value(1521));
        mvc.perform(post("/api/databases").contentType(MediaType.APPLICATION_JSON)
                        .content(oracle.replace("\"database\":\"orders\"", "\"database\":\"SID:ORCL\"")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.database").value("SID:ORCL"));
        mvc.perform(post("/api/databases").contentType(MediaType.APPLICATION_JSON)
                        .content(oracle.replace("\"database\":\"orders\"", "\"database\":\"pdb?option=other\"")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void validatesConnectionFieldsAndQueryLimits() throws Exception {
        mvc.perform(post("/api/databases").contentType(MediaType.APPLICATION_JSON)
                        .content(CONFIG.replace("orders-db", "../outside")))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/databases").contentType(MediaType.APPLICATION_JSON)
                        .content(CONFIG.replace("localhost", "host/?password=other")))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/databases/orders-db/query").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sqlBase64\":\"" + SELECT_ONE_BASE64 + "\",\"maxRows\":1001}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/databases/orders-db/query").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sqlBase64\":\" \"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/databases").contentType(MediaType.APPLICATION_JSON)
                        .content(CONFIG.replace("MYSQL", "UNKNOWN")))
                .andExpect(status().isBadRequest()).andExpect(content().string(not(containsString("super-secret"))));
    }

    @Test
    void requiresBase64SqlTransportAndNeverEchoesPlainSql() throws Exception {
        mvc.perform(post("/api/databases/orders-db/query").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sql\":\"SELECT 1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("sqlBase64")))
                .andExpect(content().string(not(containsString("SELECT 1"))));
        mvc.perform(post("/api/databases/orders-db/query").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sqlBase64\":\"!!!not-base64!!!\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("Base64")));
        mvc.perform(post("/api/databases/unknown-db/query").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sqlBase64\":\"" + SELECT_ONE_BASE64 + "\",\"maxRows\":200}"))
                .andExpect(status().isNotFound())
                .andExpect(content().string(not(containsString("SELECT 1"))));
    }
}
