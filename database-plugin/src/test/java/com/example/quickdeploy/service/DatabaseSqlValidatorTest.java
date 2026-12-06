package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.DatabaseType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseSqlValidatorTest {
    @Test
    void acceptsTheFullPolicyQueryAndPreservesAllSqlExceptTheJdbcDelimiter() throws Exception {
        try (var resource = getClass().getResourceAsStream("/sql/oracle-policy-query.sql")) {
            assertNotNull(resource);
            String sql = new String(resource.readAllBytes(), StandardCharsets.UTF_8);
            var validated = DatabaseSqlValidator.validate(sql, DatabaseType.ORACLE);
            assertEquals(sql.substring(0, sql.lastIndexOf(';')), validated.text());
            assertFalse(validated.modifiesData());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT /*+ INDEX(o idx_orders) */ o.id, REPLACE(o.note, 'old', 'new') FROM orders o",
            "WITH totals AS (SELECT customer_id, SUM(amount) total FROM orders GROUP BY customer_id) SELECT t.*, ROW_NUMBER() OVER (ORDER BY total DESC) rn FROM totals t",
            "SELECT LEVEL, SYS_CONNECT_BY_PATH(name, '/') FROM employees START WITH manager_id IS NULL CONNECT BY NOCYCLE PRIOR id = manager_id ORDER SIBLINGS BY name",
            "SELECT * FROM (SELECT region, status, amount FROM orders) PIVOT (SUM(amount) FOR status IN ('PAID' AS paid, 'NEW' AS pending))",
            "SELECT * FROM totals UNPIVOT (amount FOR period IN (jan, feb))",
            "SELECT LISTAGG(name, ',') WITHIN GROUP (ORDER BY name) FROM employees",
            "SELECT region, SUM(amount) FROM orders GROUP BY GROUPING SETS ((region), ())",
            "SELECT q'[it's; DELETE FROM orders]' text, q'!a;b!' other FROM DUAL; --trailing comment",
            "SELECT REPLACE(path, '\\', '/') FROM files",
            "SELECT o.id FROM orders o, customers c WHERE o.customer_id = c.id(+)",
            "SELECT * FROM orders AS OF TIMESTAMP (SYSTIMESTAMP - INTERVAL '1' HOUR)",
            "SELECT json_value(payload, '$.customer.name') FROM events",
            "SELECT * FROM orders OFFSET 10 ROWS FETCH NEXT 20 ROWS ONLY",
            "SELECT 1 FROM DUAL\n--(a comment with ; DELETE FROM orders)\nUNION ALL SELECT 2 FROM DUAL",
            "SELECT * FROM (SELECT id FROM orders UNION ALL SELECT id FROM archived_orders) WHERE ROWNUM <= 100"
    })
    void acceptsComplexOracleReadOnlyQueries(String sql) {
        assertFalse(DatabaseSqlValidator.validate(sql, DatabaseType.ORACLE).modifiesData());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "WITH RECURSIVE nums(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM nums WHERE n < 3) SELECT * FROM nums",
            "SELECT $$DELETE; INSERT; it's text$$ AS note, E'line\\nnext' AS escaped",
            "SELECT id, data->>'name', ROW_NUMBER() OVER (PARTITION BY customer_id ORDER BY created_at DESC) FROM events",
            "SELECT * FROM orders o LEFT JOIN LATERAL (SELECT MAX(amount) amount FROM items WHERE order_id = o.id) i ON true",
            "SELECT substring(note FROM 1 FOR 3), REPLACE(note, 'old', 'new') FROM orders"
    })
    void acceptsComplexPostgresqlReadOnlyQueries(String sql) {
        assertFalse(DatabaseSqlValidator.validate(sql, DatabaseType.POSTGRESQL).modifiesData());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "WITH totals AS (SELECT customer_id, SUM(amount) total FROM orders GROUP BY customer_id) SELECT * FROM totals",
            "SELECT /*+ MAX_EXECUTION_TIME(1000) */ JSON_EXTRACT(payload, '$.name'), REPLACE(note, 'old', 'new') FROM orders",
            "SELECT id, ROW_NUMBER() OVER (PARTITION BY customer_id ORDER BY id) rn FROM orders",
            "SELECT GROUP_CONCAT(DISTINCT name ORDER BY name SEPARATOR ',') FROM customers"
    })
    void acceptsComplexMysqlReadOnlyQueries(String sql) {
        assertFalse(DatabaseSqlValidator.validate(sql, DatabaseType.MYSQL).modifiesData());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "MYSQL | INSERT INTO orders (id, note) VALUES (1, 'new;order')",
            "MYSQL | REPLACE INTO orders (id, note) VALUES (1, 'paid')",
            "POSTGRESQL | UPDATE orders SET amount = 1 WHERE id = 2 RETURNING id",
            "POSTGRESQL | WITH chosen AS (SELECT id FROM orders FOR UPDATE) DELETE FROM orders WHERE id IN (SELECT id FROM chosen)",
            "ORACLE | INSERT INTO orders (id, note) VALUES (orders_seq.NEXTVAL, q'[new;order]')",
            "ORACLE | INSERT ALL INTO orders (id) VALUES (id) INTO archive (id) VALUES (id) SELECT id FROM staging",
            "ORACLE | MERGE INTO orders o USING staging s ON (o.id = s.id) WHEN MATCHED THEN UPDATE SET o.amount = s.amount"
    })
    void classifiesDialectDataModificationsAndPreservesOriginalSql(DatabaseType type, String sql) {
        var validated = DatabaseSqlValidator.validate(sql + "; -- end", type);
        assertTrue(validated.modifiesData());
        assertEquals(sql, validated.text());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "WITH changed AS (DELETE FROM orders RETURNING id) SELECT * FROM changed",
            "SELECT * INTO backup FROM orders",
            "SELECT * FROM orders FOR UPDATE",
            "SELECT * FROM orders FOR SHARE",
            "SELECT * FROM (SELECT * FROM orders FOR UPDATE) t",
            "SELECT * FROM orders; UPDATE orders SET amount = 0",
            "SELECT \"pg_write_file\"('/tmp/result', 'data')",
            "SELECT pg_catalog.pg_sleep(10)",
            "WITH nested AS (SELECT set_config('transaction_read_only', 'off', false)) SELECT * FROM nested"
    })
    void rejectsWritesLocksAndDangerousFunctionsInsideQueries(String sql) {
        assertThrows(BusinessException.class, () -> DatabaseSqlValidator.validate(sql, DatabaseType.POSTGRESQL));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM orders FOR UPDATE SKIP LOCKED",
            "WITH FUNCTION f RETURN NUMBER AS BEGIN RETURN 1; END; SELECT f FROM DUAL",
            "SELECT 1 FROM DUAL; DELETE FROM orders",
            "SELECT * INTO backup FROM orders"
    })
    void rejectsUnsafeOracleStatements(String sql) {
        assertThrows(BusinessException.class, () -> DatabaseSqlValidator.validate(sql, DatabaseType.ORACLE));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT 1 /*!50000 INTO OUTFILE '/tmp/result' */",
            "SELECT 1--1 INTO OUTFILE '/tmp/result'",
            "SELECT * FROM orders LOCK IN SHARE MODE",
            "SELECT @x := 1",
            "SELECT 1 INTO OUTFILE '/tmp/result'",
            "SELECT 1 INTO DUMPFILE '/tmp/result'",
            "SELECT 1 /*M! INTO OUTFILE '/tmp/result' */"
    })
    void rejectsUnsafeMysqlStatements(String sql) {
        assertThrows(BusinessException.class, () -> DatabaseSqlValidator.validate(sql, DatabaseType.MYSQL));
    }

    @Test
    void dialectLiteralsCannotHideStatementsOrUnsafeFunctionCalls() {
        assertThrows(BusinessException.class, () -> DatabaseSqlValidator.validate("SELECT q'[safe]' FROM DUAL; DELETE FROM orders", DatabaseType.ORACLE));
        assertThrows(BusinessException.class, () -> DatabaseSqlValidator.validate("SELECT $$safe$$; DELETE FROM orders", DatabaseType.POSTGRESQL));
        assertThrows(BusinessException.class, () -> DatabaseSqlValidator.validate("SELECT $$safe$$, pg_sleep(30)", DatabaseType.POSTGRESQL));
        assertThrows(BusinessException.class, () -> DatabaseSqlValidator.validate("SELECT E'safe', pg_sleep(30)", DatabaseType.POSTGRESQL));
    }

    @Test
    void limitsNestingAndRejectsHiddenStatementTerminators() {
        assertThrows(BusinessException.class, () -> DatabaseSqlValidator.validate("SELECT " + "(".repeat(129) + "1" + ")".repeat(129), DatabaseType.POSTGRESQL));
        assertThrows(BusinessException.class, () -> DatabaseSqlValidator.validate("SELECT 1\0; DELETE FROM orders", DatabaseType.POSTGRESQL));
        assertThrows(BusinessException.class, () -> DatabaseSqlValidator.validate("SELECT 1\u001a; DELETE FROM orders", DatabaseType.POSTGRESQL));
    }
}
