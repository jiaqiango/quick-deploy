package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.DatabaseConnectionConfig;
import com.example.quickdeploy.model.DatabaseType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class DatabaseClientTest {
    @ParameterizedTest
    @CsvSource({
            "orclpdb1, db.internal, jdbc:oracle:thin:@//db.internal:1521/orclpdb1",
            "sales.example.com, db.internal, jdbc:oracle:thin:@//db.internal:1521/sales.example.com",
            "SID:ORCL, db.internal, jdbc:oracle:thin:@db.internal:1521:ORCL",
            "sid:orcl, db.internal, jdbc:oracle:thin:@db.internal:1521:orcl",
            "orclpdb1, 2001:db8::1, jdbc:oracle:thin:@//[2001:db8::1]:1521/orclpdb1"
    })
    void connectsUsingOracleServiceOrSidWithTimeoutsAndSeparateCredentials(String database, String host, String expectedUrl) throws Exception {
        var config = new DatabaseConnectionConfig("oracle-db", "Oracle", DatabaseType.ORACLE, host, 1521,
                database, "APP_READER", "secret", null);
        Connection connection = mock(Connection.class);
        try (var manager = mockStatic(DriverManager.class)) {
            manager.when(() -> DriverManager.getConnection(anyString(), any(Properties.class))).thenAnswer(invocation -> {
                assertEquals(expectedUrl, invocation.getArgument(0));
                Properties properties = invocation.getArgument(1);
                assertEquals("APP_READER", properties.getProperty("user"));
                assertEquals("secret", properties.getProperty("password"));
                assertEquals("10000", properties.getProperty("oracle.net.CONNECT_TIMEOUT"));
                assertEquals("10000ms", properties.getProperty("oracle.net.OUTBOUND_CONNECT_TIMEOUT"));
                assertEquals("30000", properties.getProperty("oracle.jdbc.ReadTimeout"));
                assertEquals("true", properties.getProperty("restrictGetTables"));
                return connection;
            });
            assertSame(connection, new DatabaseClient().connect(config));
            manager.verify(() -> DriverManager.getConnection(eq(expectedUrl), any(Properties.class)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SID:", "pdb?oracle.net.CONNECT_TIMEOUT=0", "pdb/extra", "pdb)(HOST=other)", "SID:ORCL:extra"})
    void rejectsOracleNamesThatCouldChangeTheConnectionDescriptor(String database) {
        assertThrows(BusinessException.class, () -> DatabaseClient.oracleDatabaseName(database));
    }

    @Test
    void oracleDriverIsRegisteredOnTheRuntimeClasspath() throws Exception {
        assertTrue(DriverManager.getDriver("jdbc:oracle:thin:@//localhost:1521/orclpdb1").getClass().getName().contains("OracleDriver"));
    }
}
