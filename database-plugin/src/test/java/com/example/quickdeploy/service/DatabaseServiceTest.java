package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.WorkspaceProperties;
import com.example.quickdeploy.model.DatabaseType;
import com.example.quickdeploy.model.dto.DatabaseConnectionRequest;
import com.example.quickdeploy.model.dto.DatabaseQueryRequest;
import com.example.quickdeploy.repository.DatabaseConnectionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DatabaseServiceTest {
    @TempDir Path temporary;
    private DatabaseConnectionRepository repository;
    private DatabaseService service;
    private DatabaseClient client;
    private String jdbcUrl;

    @BeforeEach
    void setUp() throws Exception {
        WorkspaceProperties properties = new WorkspaceProperties();
        properties.setWorkspaceRoot(temporary.toString());
        repository = new DatabaseConnectionRepository(properties, new ObjectMapper().registerModule(new JavaTimeModule()));
        client = mock(DatabaseClient.class);
        service = new DatabaseService(repository, client);
        jdbcUrl = "jdbc:h2:mem:DB" + UUID.randomUUID().toString().replace("-", "").toUpperCase(java.util.Locale.ROOT) + ";DB_CLOSE_DELAY=-1";
        try (Connection connection = DriverManager.getConnection(jdbcUrl); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE orders (id BIGINT PRIMARY KEY, amount DECIMAL(18,2), note VARCHAR(10000))");
            statement.execute("INSERT INTO orders VALUES (9007199254740993, 123.45, NULL), (2, 1.00, '<script>alert(1)</script>'), (3, 2.00, REPEAT('x', 5000))");
        }
        when(client.connect(any())).thenAnswer(invocation -> DriverManager.getConnection(jdbcUrl));
        service.save(request("secret"));
    }

    private DatabaseConnectionRequest request(String password) {
        return new DatabaseConnectionRequest("orders-db", "订单库", DatabaseType.POSTGRESQL, "localhost", null,
                jdbcUrl.substring("jdbc:h2:mem:".length(), jdbcUrl.indexOf(';')), "reader", password);
    }

    @Test
    void persistsConnectionsAndPreservesOrExplicitlyClearsPassword() throws Exception {
        service.save(request(null));
        assertEquals("secret", repository.find("orders-db").orElseThrow().password());
        assertEquals(5432, service.list().get(0).port());
        assertTrue(service.list().get(0).passwordConfigured());
        String json = new ObjectMapper().registerModule(new JavaTimeModule()).writeValueAsString(service.list());
        assertFalse(json.contains("secret"));
        assertFalse(json.contains("\"password\":"));
        WorkspaceProperties properties = new WorkspaceProperties();
        properties.setWorkspaceRoot(temporary.toString());
        var reloaded = new DatabaseConnectionRepository(properties, new ObjectMapper().registerModule(new JavaTimeModule()));
        assertEquals("secret", reloaded.find("orders-db").orElseThrow().password());
        Path path = temporary.resolve(".database-connections/connections.json");
        if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(path));
        }
        service.save(request(""));
        assertEquals("", repository.find("orders-db").orElseThrow().password());
        assertFalse(service.list().get(0).passwordConfigured());
        service.delete("orders-db");
        assertTrue(service.list().isEmpty());
        assertEquals(404, assertThrows(BusinessException.class, () -> service.delete("orders-db")).getCode());
    }

    @Test
    void returnsColumnMetadataNullsAndExactNumbersAndCapsRows() {
        var result = service.query("orders-db", DatabaseQueryRequest.ofSql("SELECT id AS duplicate, amount AS duplicate, note FROM orders ORDER BY id DESC", 1));
        assertEquals(1, result.maxRows());
        assertEquals(1, result.rowCount());
        assertTrue(result.truncated());
        assertEquals("9007199254740993", result.rows().get(0).get(0));
        assertEquals("123.45", result.rows().get(0).get(1));
        assertNull(result.rows().get(0).get(2));
        assertEquals(result.columns().get(0).name(), result.columns().get(1).name());
        assertEquals(3, result.columns().size());
    }

    @Test
    void commitsInsertUpdateAndDeleteAndReportsAffectedRows() {
        var insert = service.query("orders-db", DatabaseQueryRequest.ofSql("INSERT INTO orders (id, amount) VALUES (4, 1), (5, 1)", 1));
        assertEquals(2L, insert.affectedRows());
        assertTrue(insert.columns().isEmpty());
        var update = service.query("orders-db", DatabaseQueryRequest.ofSql("UPDATE orders SET amount = 9.50 WHERE id IN (4, 5);", 1));
        assertEquals(2L, update.affectedRows());
        var read = service.query("orders-db", DatabaseQueryRequest.ofSql("SELECT amount FROM orders WHERE id = 4", 1));
        assertEquals(List.of(List.of("9.50")), read.rows());
        var delete = service.query("orders-db", DatabaseQueryRequest.ofSql("DELETE FROM orders WHERE id IN (4, 5)", null));
        assertEquals(2L, delete.affectedRows());
        assertEquals(0L, service.query("orders-db", DatabaseQueryRequest.ofSql("DELETE FROM orders WHERE id = 4", null)).affectedRows());
    }

    @Test
    void rollsBackChangesWhenCommitFails() throws Exception {
        Connection connection = spy(DriverManager.getConnection(jdbcUrl));
        when(client.connect(any())).thenReturn(connection).thenAnswer(invocation -> DriverManager.getConnection(jdbcUrl));
        doThrow(new SQLException("Could not commit", "40001")).when(connection).commit();

        assertThrows(BusinessException.class,
                () -> service.query("orders-db", DatabaseQueryRequest.ofSql("UPDATE orders SET amount = 9.50 WHERE id = 2", null)));
        var order = inOrder(connection);
        order.verify(connection).commit();
        order.verify(connection).rollback();
        order.verify(connection).close();
        var read = service.query("orders-db", DatabaseQueryRequest.ofSql("SELECT amount FROM orders WHERE id = 2", null));
        assertEquals(List.of(List.of("1.00")), read.rows());
    }

    @Test
    void returnsRowsFromPostgresqlWritesWithoutApplyingTheDisplayLimitToTheStatement() throws Exception {
        String update = "UPDATE orders SET amount = 2 WHERE id < 10 RETURNING id";
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet rows = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(client.connect(any())).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.execute(update)).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnType(1)).thenReturn(Types.BIGINT);
        when(rows.next()).thenReturn(true, true);
        when(rows.getString(1)).thenReturn("2");

        var result = service.query("orders-db", DatabaseQueryRequest.ofSql(update, 1));

        assertEquals(List.of(List.of("2")), result.rows());
        assertTrue(result.truncated());
        verify(statement, never()).setMaxRows(anyInt());
        var order = inOrder(rows, connection);
        order.verify(rows).close();
        order.verify(connection).commit();
    }

    @Test
    void roundTripsNonAsciiSqlThroughBase64TransportWithoutPlainSqlOnTheWire() throws Exception {
        String sql = "SELECT '订单已支付' AS note, '🚀' AS flag FROM orders WHERE id = 2";
        var request = DatabaseQueryRequest.ofSql(sql, 5);
        assertEquals(sql, request.decodeSql());
        String wire = new ObjectMapper().writeValueAsString(request);
        assertTrue(wire.contains("\"sqlBase64\":"));
        assertFalse(wire.contains("SELECT"));
        assertFalse(wire.contains("订单"));
        assertFalse(request.toString().contains("SELECT"));
        var result = service.query("orders-db", request);
        assertEquals(List.of(List.of("订单已支付", "🚀")), result.rows());
    }

    @Test
    void rejectsMalformedBase64SqlBeforeLookingUpTheConnection() {
        var error = assertThrows(BusinessException.class,
                () -> service.query("missing-db", new DatabaseQueryRequest("!!!not-base64!!!", 5)));
        assertEquals(400, error.getCode());
        assertTrue(error.getMessage().contains("Base64"));
        assertThrows(BusinessException.class, () -> service.query("orders-db", new DatabaseQueryRequest(null, 5)));
    }

    @Test
    void supportsCteEmptyResultsAndLongFieldTruncation() {
        var cte = service.query("orders-db", DatabaseQueryRequest.ofSql("WITH filtered AS (SELECT id FROM orders WHERE id = 2) SELECT * FROM filtered; -- done", null));
        assertEquals(List.of(List.of("2")), cte.rows());
        assertFalse(cte.truncated());
        var empty = service.query("orders-db", DatabaseQueryRequest.ofSql("SELECT id FROM orders WHERE 1 = 0", 5));
        assertEquals(0, empty.rowCount());
        assertEquals(1, empty.columns().size());
        var longField = service.query("orders-db", DatabaseQueryRequest.ofSql("SELECT note FROM orders WHERE id = 3", 5));
        assertTrue(longField.truncated());
        assertTrue(longField.rows().get(0).get(0).toString().endsWith("[字段已截断]"));
    }

    @Test
    void executesNestedCteJoinWindowAggregationAndUnionQueries() {
        String sql = """
                WITH chosen AS (
                    SELECT id, amount, CASE WHEN note IS NULL THEN 'empty' ELSE REPLACE(note, '<', '[') END note
                    FROM orders WHERE amount > 0
                ), ranked AS (
                    SELECT a.id, a.amount, ROW_NUMBER() OVER (ORDER BY a.id) rn,
                           (SELECT COUNT(*) FROM orders b WHERE b.amount <= a.amount) matches
                    FROM chosen a LEFT JOIN orders b ON a.id = b.id
                )
                SELECT id, amount, rn, matches FROM ranked WHERE rn <= 2
                UNION ALL
                SELECT id, amount, 99, 0 FROM chosen WHERE id = 9007199254740993
                ORDER BY rn;
                """;
        var result = service.query("orders-db", DatabaseQueryRequest.ofSql(sql, 10));
        assertEquals(3, result.rowCount());
        assertEquals("2", result.rows().get(0).get(0));
        assertEquals("1", result.rows().get(0).get(2));
        assertEquals("9007199254740993", result.rows().get(2).get(0));
        assertFalse(result.truncated());
    }

    @Test
    void listsUserTablesAndProducesExecutableQuotedPreviewSql() {
        var tables = service.tables("orders-db");
        assertEquals(1, tables.size());
        assertEquals("ORDERS", tables.get(0).name());
        var result = service.query("orders-db", DatabaseQueryRequest.ofSql(tables.get(0).previewSql(), 10));
        assertEquals(3, result.rowCount());
    }

    @Test
    void testsUnsavedConnectionWithoutPersistingItAndAlwaysRollsBackAndCloses() throws Exception {
        Connection connection = spy(DriverManager.getConnection(jdbcUrl));
        when(client.connect(any())).thenReturn(connection);
        var unsaved = new DatabaseConnectionRequest("new-db", "新连接", DatabaseType.MYSQL, "localhost", 3306, "example", "reader", "private");
        assertEquals("H2", service.test(unsaved).product());
        assertTrue(repository.find("new-db").isEmpty());
        verify(connection).setReadOnly(true);
        verify(connection).setAutoCommit(false);
        verify(connection).rollback();
        verify(connection).close();
    }

    @Test
    void doesNotExposePasswordFromJdbcErrors() throws Exception {
        when(client.connect(any())).thenThrow(new SQLException("password=secret", "28000"));
        var error = assertThrows(BusinessException.class, () -> service.query("orders-db", DatabaseQueryRequest.ofSql("SELECT 1", 5)));
        assertFalse(error.getMessage().contains("secret"));
        assertTrue(error.getMessage().contains("认证失败"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "TRUNCATE TABLE orders", "SELECT 1; DROP TABLE orders", "SELECT 1; SELECT 2",
            "WITH removed AS (DELETE FROM orders RETURNING *) SELECT * FROM removed",
            "SELECT * INTO backup FROM orders", "SELECT * FROM orders FOR UPDATE", "SELECT 1 INTO OUTFILE '/tmp/data'",
            "SELECT 1; /* comment */ DELETE FROM orders", "UPDATE orders SET amount = 1; DELETE FROM orders",
            "SELECT @x := 1", "CALL procedure()", "SELECT 'unterminated",
            "SELECT 1 /* unterminated",
            "SELECT 'a\\'; DELETE FROM orders --'", "SELECT SLEEP(30)", "SELECT pg_sleep(30)"
    })
    void rejectsUnsafeSqlBeforeConnecting(String sql) throws Exception {
        clearInvocations(client);
        assertEquals(400, assertThrows(BusinessException.class, () -> service.query("orders-db", DatabaseQueryRequest.ofSql(sql, 5))).getCode());
        verifyNoInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT 'DELETE; DROP' AS note", "/* comment */ SELECT 1; -- trailing comment",
            "SELECT 'it''s safe'", "SELECT \"update\" FROM orders", "WITH filtered AS (SELECT 1) SELECT * FROM filtered"
    })
    void permitsQuotedKeywordsAndNormalComments(String sql) {
        assertFalse(DatabaseSqlValidator.validate(sql, DatabaseType.POSTGRESQL).modifiesData());
    }
}
