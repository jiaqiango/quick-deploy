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
import org.junit.jupiter.params.provider.CsvSource;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OracleDatabaseServiceTest {
    @TempDir Path temporary;
    private DatabaseService service;
    private DatabaseConnectionRepository repository;
    private DatabaseClient client;
    private Connection connection;
    private Statement transaction;
    private Statement statement;
    private DatabaseMetaData metadata;

    @BeforeEach
    void setUp() throws Exception {
        WorkspaceProperties properties = new WorkspaceProperties();
        properties.setWorkspaceRoot(temporary.toString());
        repository = new DatabaseConnectionRepository(properties, new ObjectMapper().registerModule(new JavaTimeModule()));
        client = mock(DatabaseClient.class);
        connection = mock(Connection.class);
        transaction = mock(Statement.class);
        statement = mock(Statement.class);
        metadata = mock(DatabaseMetaData.class);
        when(client.connect(any())).thenReturn(connection);
        when(connection.createStatement()).thenReturn(transaction, statement);
        when(connection.getMetaData()).thenReturn(metadata);
        service = new DatabaseService(repository, client);
    }

    private DatabaseConnectionRequest request() {
        return new DatabaseConnectionRequest("oracle-db", "Oracle", DatabaseType.ORACLE, "localhost", null, "orclpdb1", "APP_READER", "secret");
    }

    @Test
    void testsUsingDualInsideAnExplicitReadOnlyTransactionAndCleansUp() throws Exception {
        ResultSet rows = mock(ResultSet.class);
        when(statement.executeQuery("SELECT 1 FROM DUAL")).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(metadata.getDatabaseProductName()).thenReturn("Oracle");
        when(metadata.getDatabaseProductVersion()).thenReturn("19c");
        assertEquals("Oracle", service.test(request()).product());
        var order = inOrder(connection, transaction, statement);
        order.verify(connection).setAutoCommit(false);
        order.verify(transaction).execute("SET TRANSACTION READ ONLY");
        order.verify(statement).executeQuery("SELECT 1 FROM DUAL");
        order.verify(connection).rollback();
        order.verify(connection).close();
        verify(connection, never()).setReadOnly(anyBoolean());
        assertTrue(repository.list().isEmpty());
    }

    @Test
    void executesOracleWritesInAWritableTransaction() throws Exception {
        service.save(request());
        String sql = "UPDATE APP_OWNER.ORDERS SET amount = 5 WHERE id = 1";
        when(connection.createStatement()).thenReturn(statement);
        when(statement.getLargeUpdateCount()).thenReturn(1L);

        var result = service.query("oracle-db", DatabaseQueryRequest.ofSql(sql + ";", null));

        assertEquals(1L, result.affectedRows());
        var order = inOrder(connection, statement);
        order.verify(connection).setAutoCommit(false);
        order.verify(statement).execute(sql);
        order.verify(connection).commit();
        order.verify(connection).close();
        verify(connection, times(1)).createStatement();
        verify(connection, never()).setReadOnly(anyBoolean());
        verify(connection, never()).rollback();
    }

    @Test
    void listsAccessibleBusinessSchemasWithoutUsingServiceNameAsCatalog() throws Exception {
        assertEquals(1521, service.save(request()).port());
        ResultSet rows = mock(ResultSet.class);
        when(metadata.getTables(isNull(), isNull(), eq("%"), any(String[].class))).thenReturn(rows);
        when(rows.next()).thenReturn(true, true, true, true, true, false);
        when(rows.getString("TABLE_SCHEM")).thenReturn("APP_OWNER", "REPORTS", "SYS", "SYSTEM", "XDB");
        when(rows.getString("TABLE_NAME")).thenReturn("ORDERS", "Recent \"orders\"");
        when(rows.getString("TABLE_TYPE")).thenReturn("TABLE", "VIEW");
        var tables = service.tables("oracle-db");
        assertEquals(2, tables.size());
        assertEquals("SELECT * FROM \"APP_OWNER\".\"ORDERS\"", tables.get(0).previewSql());
        assertEquals("SELECT * FROM \"REPORTS\".\"Recent \"\"orders\"\"\"", tables.get(1).previewSql());
        var order = inOrder(transaction, metadata);
        order.verify(transaction).execute("SET TRANSACTION READ ONLY");
        order.verify(metadata).getTables(isNull(), isNull(), eq("%"), any(String[].class));
        verify(connection).rollback();
        verify(connection).close();
    }

    @Test
    void stripsSqlDelimiterAndReadsOracleNumbersAndNationalLobsWithoutNumericStreamConversions() throws Exception {
        service.save(request());
        ResultSet rows = mock(ResultSet.class);
        ResultSetMetaData columns = mock(ResultSetMetaData.class);
        when(statement.executeQuery("SELECT amount, notes FROM APP_OWNER.ORDERS")).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getMetaData()).thenReturn(columns);
        when(columns.getColumnCount()).thenReturn(2);
        when(columns.getColumnLabel(1)).thenReturn("AMOUNT");
        when(columns.getColumnLabel(2)).thenReturn("NOTES");
        when(columns.getColumnTypeName(1)).thenReturn("NUMBER");
        when(columns.getColumnTypeName(2)).thenReturn("NCLOB");
        when(columns.getColumnType(1)).thenReturn(Types.NUMERIC);
        when(columns.getColumnType(2)).thenReturn(Types.NCLOB);
        when(rows.getString(1)).thenReturn("9007199254740993.123456789");
        when(rows.getNCharacterStream(2)).thenReturn(new StringReader("数".repeat(5000)));
        var result = service.query("oracle-db", DatabaseQueryRequest.ofSql("SELECT amount, notes FROM APP_OWNER.ORDERS; -- client delimiter", 200));
        assertEquals("9007199254740993.123456789", result.rows().get(0).get(0));
        assertTrue(result.rows().get(0).get(1).toString().endsWith("[字段已截断]"));
        assertTrue(result.truncated());
        verify(rows, never()).getCharacterStream(1);
        verify(rows, never()).getNCharacterStream(1);
        verify(statement).setMaxRows(201);
        verify(connection).rollback();
    }

    @Test
    void sendsTheFullPolicyQueryUnchangedAndKeepsDuplicateColumnNames() throws Exception {
        service.save(request());
        String sql;
        try (var resource = getClass().getResourceAsStream("/sql/oracle-policy-query.sql")) {
            assertNotNull(resource);
            sql = new String(resource.readAllBytes(), StandardCharsets.UTF_8);
        }
        ResultSet rows = mock(ResultSet.class);
        ResultSetMetaData columns = mock(ResultSetMetaData.class);
        String expected = sql.substring(0, sql.lastIndexOf(';'));
        when(statement.executeQuery(expected)).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getMetaData()).thenReturn(columns);
        when(columns.getColumnCount()).thenReturn(2);
        when(columns.getColumnLabel(anyInt())).thenReturn("COMPANY_NAME");
        when(columns.getColumnTypeName(anyInt())).thenReturn("VARCHAR2");
        when(columns.getColumnType(anyInt())).thenReturn(Types.VARCHAR);
        when(rows.getCharacterStream(1)).thenReturn(new StringReader("公司名称"));
        when(rows.getCharacterStream(2)).thenReturn(new StringReader("承保渠道名称"));
        var result = service.query("oracle-db", DatabaseQueryRequest.ofSql(sql, 200));
        assertEquals(2, result.columns().size());
        assertEquals("COMPANY_NAME", result.columns().get(0).name());
        assertEquals("COMPANY_NAME", result.columns().get(1).name());
        assertEquals("公司名称", result.rows().get(0).get(0));
        assertEquals("承保渠道名称", result.rows().get(0).get(1));
        verify(statement).executeQuery(expected);
        verify(connection).rollback();
    }

    @Test
    void supportsOracleViewIdentifiersAndRejectsInlinePlSqlFunctions() {
        assertEquals("SELECT * FROM V$SESSION", DatabaseSqlValidator.validate("SELECT * FROM V$SESSION;", DatabaseType.ORACLE).text());
        assertEquals("SELECT serial# FROM V$SESSION", DatabaseSqlValidator.validate("SELECT serial# FROM V$SESSION", DatabaseType.ORACLE).text());
        assertFalse(DatabaseSqlValidator.validate("SELECT * FROM V$SESSION", DatabaseType.MYSQL).modifiesData());
        assertThrows(BusinessException.class, () -> DatabaseSqlValidator.validate("WITH FUNCTION f RETURN NUMBER AS BEGIN RETURN 1; END; SELECT f FROM DUAL", DatabaseType.ORACLE));
        assertThrows(BusinessException.class, () -> DatabaseSqlValidator.validate("SELECT 1 FROM DUAL; DELETE FROM orders", DatabaseType.ORACLE));
    }

    @ParameterizedTest
    @CsvSource({"1017, 认证失败", "28000, 认证失败", "12514, 无法连接", "12505, 无法连接", "1013, 超时",
            "942, ORA-00942", "904, ORA-00904", "1427, ORA-01427"})
    void reportsOracleVendorErrorsWithoutLeakingCredentials(int code, String expected) throws Exception {
        service.save(request());
        when(client.connect(any())).thenThrow(new SQLException("password=secret", "99999", code));
        var error = assertThrows(BusinessException.class, () -> service.query("oracle-db", DatabaseQueryRequest.ofSql("SELECT 1 FROM DUAL", null)));
        assertTrue(error.getMessage().contains(expected));
        assertFalse(error.getMessage().contains("secret"));
    }
}
