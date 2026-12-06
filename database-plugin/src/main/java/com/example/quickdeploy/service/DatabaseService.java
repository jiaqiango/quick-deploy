package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.DatabaseConnectionConfig;
import com.example.quickdeploy.model.DatabaseConnectionView;
import com.example.quickdeploy.model.DatabaseQueryResult;
import com.example.quickdeploy.model.DatabaseTable;
import com.example.quickdeploy.model.DatabaseType;
import com.example.quickdeploy.model.dto.DatabaseConnectionRequest;
import com.example.quickdeploy.model.dto.DatabaseQueryRequest;
import com.example.quickdeploy.repository.DatabaseConnectionRepository;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@Service
public class DatabaseService {
    private static final Set<String> SYSTEM_SCHEMAS = Set.of("pg_catalog", "information_schema", "mysql", "performance_schema", "sys");
    private static final Set<String> ORACLE_SYSTEM_SCHEMAS = Set.of("system", "sysman", "dbsnmp", "xdb", "mdsys", "ctxsys",
            "ordsys", "orddata", "ordplugins", "wmsys", "outln", "audsys", "dvsys", "dvf", "lbacsys", "olapsys", "ojvmsys",
            "appqossys", "gsmadmin_internal", "si_informtn_schema", "remote_scheduler_agent", "dbsfwuser");
    private final DatabaseConnectionRepository repository;
    private final DatabaseClient client;

    public DatabaseService(DatabaseConnectionRepository repository, DatabaseClient client) {
        this.repository = repository;
        this.client = client;
    }

    public List<DatabaseConnectionView> list() {
        return repository.list().stream().map(DatabaseConnectionView::from).toList();
    }

    public DatabaseConnectionView save(DatabaseConnectionRequest request) {
        DatabaseConnectionConfig config = resolve(request);
        repository.save(config);
        return DatabaseConnectionView.from(config);
    }

    public void delete(String id) {
        repository.delete(id);
    }

    public record ConnectionTestResult(String product, String version, long elapsedMs) {}

    public ConnectionTestResult test(DatabaseConnectionRequest request) {
        DatabaseConnectionConfig config = resolve(request);
        long start = System.nanoTime();
        return readOnly(config, connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(30);
                try (ResultSet result = statement.executeQuery(config.type() == DatabaseType.ORACLE ? "SELECT 1 FROM DUAL" : "SELECT 1")) {
                    if (!result.next()) throw new SQLException("Empty connection test result");
                }
            }
            return new ConnectionTestResult(connection.getMetaData().getDatabaseProductName(),
                    connection.getMetaData().getDatabaseProductVersion(), elapsed(start));
        });
    }

    public List<DatabaseTable> tables(String id) {
        DatabaseConnectionConfig config = get(id);
        return readOnly(config, connection -> {
            List<DatabaseTable> tables = new ArrayList<>();
            String catalog = config.type() == DatabaseType.ORACLE ? null : config.database();
            try (ResultSet result = connection.getMetaData().getTables(catalog, null, "%", new String[]{"TABLE", "VIEW"})) {
                while (result.next()) {
                    String schema = config.type() == DatabaseType.MYSQL ? result.getString("TABLE_CAT") : result.getString("TABLE_SCHEM");
                    if (schema != null && SYSTEM_SCHEMAS.contains(schema.toLowerCase(Locale.ROOT))) continue;
                    if (config.type() == DatabaseType.ORACLE && schema != null && ORACLE_SYSTEM_SCHEMAS.contains(schema.toLowerCase(Locale.ROOT))) continue;
                    String name = result.getString("TABLE_NAME");
                    String qualified = (schema == null || schema.isBlank() ? "" : quote(schema, config.type()) + ".") + quote(name, config.type());
                    tables.add(new DatabaseTable(schema, name, result.getString("TABLE_TYPE"), "SELECT * FROM " + qualified));
                    if (tables.size() > 5000) throw new BusinessException(400, "表数量超过 5000，请使用 SQL 查询系统目录以筛选表");
                }
            }
            tables.sort(Comparator.comparing((DatabaseTable table) -> table.schema() == null ? "" : table.schema()).thenComparing(DatabaseTable::name));
            return tables;
        });
    }

    public DatabaseQueryResult query(String id, DatabaseQueryRequest request) {
        String rawSql = request.decodeSql();
        DatabaseConnectionConfig config = get(id);
        var sql = DatabaseSqlValidator.validate(rawSql, config.type());
        int maxRows = request.maxRows() == null ? 200 : request.maxRows();
        if (maxRows < 1 || maxRows > 1000) throw new BusinessException(400, "查询返回行数必须为 1–1000");
        long start = System.nanoTime();
        return inTransaction(config, !sql.modifiesData(), connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(30);
                statement.setMaxFieldSize(8192);
                if (sql.modifiesData()) {
                    // Apply the display limit to returned rows without limiting the write at the driver.
                    if (!statement.execute(sql.text())) {
                        return new DatabaseQueryResult(List.of(), List.of(), 0, maxRows, false, elapsed(start),
                                statement.getLargeUpdateCount());
                    }
                    try (ResultSet result = statement.getResultSet()) {
                        return readResult(result, maxRows, start);
                    }
                }
                statement.setMaxRows(maxRows + 1);
                try (ResultSet result = statement.executeQuery(sql.text())) {
                    return readResult(result, maxRows, start);
                }
            }
        });
    }

    private DatabaseQueryResult readResult(ResultSet result, int maxRows, long start) throws SQLException {
        ResultSetMetaData metadata = result.getMetaData();
        int count = metadata.getColumnCount();
        if (count > 200) throw new BusinessException(400, "结果超过 200 列，请指定所需返回的字段");
        List<DatabaseQueryResult.Column> columns = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            columns.add(new DatabaseQueryResult.Column(metadata.getColumnLabel(i), metadata.getColumnTypeName(i)));
        }
        List<List<Object>> rows = new ArrayList<>();
        int characters = 0;
        boolean truncated = false;
        while (result.next()) {
            if (rows.size() == maxRows || characters >= 2_000_000) {
                truncated = true;
                break;
            }
            List<Object> row = new ArrayList<>();
            for (int i = 1; i <= count; i++) {
                String value = readCell(result, metadata, i);
                if (value != null) {
                    characters += value.length();
                    if (value.length() > 4000) {
                        value = value.substring(0, 4000) + "… [字段已截断]";
                        truncated = true;
                    }
                }
                row.add(value);
            }
            rows.add(row);
        }
        return new DatabaseQueryResult(columns, rows, rows.size(), maxRows, truncated, elapsed(start), null);
    }

    private String readCell(ResultSet result, ResultSetMetaData metadata, int index) throws SQLException {
        int type = metadata.getColumnType(index);
        try {
            if (type == Types.BINARY || type == Types.VARBINARY || type == Types.LONGVARBINARY || type == Types.BLOB) {
                try (var stream = result.getBinaryStream(index)) {
                    if (stream == null) return null;
                    byte[] bytes = stream.readNBytes(3001);
                    return "base64:" + Base64.getEncoder().encodeToString(bytes);
                }
            }
            // Oracle numeric/date accessors do not all support getCharacterStream.
            boolean character = type == Types.CHAR || type == Types.VARCHAR || type == Types.LONGVARCHAR || type == Types.CLOB;
            boolean nationalCharacter = type == Types.NCHAR || type == Types.NVARCHAR || type == Types.LONGNVARCHAR || type == Types.NCLOB;
            if (!character && !nationalCharacter) return result.getString(index);
            try (var reader = nationalCharacter ? result.getNCharacterStream(index) : result.getCharacterStream(index)) {
                if (reader == null) return null;
                StringBuilder value = new StringBuilder();
                char[] buffer = new char[1024];
                while (value.length() <= 4000) {
                    int read = reader.read(buffer, 0, Math.min(buffer.length, 4001 - value.length()));
                    if (read == -1) break;
                    value.append(buffer, 0, read);
                }
                return value.toString();
            }
        } catch (java.io.IOException e) {
            throw new SQLException("无法读取查询结果字段", e);
        }
    }

    private DatabaseConnectionConfig resolve(DatabaseConnectionRequest request) {
        if (request.type() == DatabaseType.ORACLE) DatabaseClient.oracleDatabaseName(request.database().trim());
        String password = request.password();
        if (password == null) password = repository.find(request.connectionId()).map(DatabaseConnectionConfig::password).orElse("");
        return new DatabaseConnectionConfig(request.connectionId(), request.name().trim(), request.type(),
                request.host().trim(), request.port() == null ? request.type().getDefaultPort() : request.port(),
                request.database().trim(), request.username().trim(), password, LocalDateTime.now());
    }

    private DatabaseConnectionConfig get(String id) {
        return repository.find(id).orElseThrow(() -> new BusinessException(404, "数据库连接不存在: " + id));
    }

    private <T> T readOnly(DatabaseConnectionConfig config, SqlAction<T> action) {
        return inTransaction(config, true, action);
    }

    private <T> T inTransaction(DatabaseConnectionConfig config, boolean readOnly, SqlAction<T> action) {
        try (Connection connection = client.connect(config)) {
            if (readOnly && config.type() != DatabaseType.ORACLE) connection.setReadOnly(true);
            connection.setAutoCommit(false);
            T result;
            try {
                if (readOnly && config.type() == DatabaseType.ORACLE) {
                    // Oracle requires an explicit transaction mode; the JDBC hint is insufficient.
                    try (Statement statement = connection.createStatement()) {
                        statement.setQueryTimeout(30);
                        statement.execute("SET TRANSACTION READ ONLY");
                    }
                }
                result = action.run(connection);
                if (!readOnly) connection.commit();
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
            if (readOnly) connection.rollback();
            return result;
        } catch (SQLException e) {
            // Driver messages may contain credentials or submitted SQL. Do not expose them.
            String state = e.getSQLState();
            int code = config.type() == DatabaseType.ORACLE ? e.getErrorCode() : 0;
            if ((state != null && state.startsWith("28")) || code == 1017 || code == 28000 || code == 28001) throw new BusinessException(400, "数据库认证失败，请检查用户名、密码与访问权限");
            if (e instanceof java.sql.SQLTimeoutException || "57014".equals(state) || code == 1013) throw new BusinessException(400, "SQL 执行超时或已取消（最长 30 秒）");
            if ((state != null && state.startsWith("08")) || code == 12505 || code == 12514 || code == 12541 || code == 17002) throw new BusinessException(400, "无法连接数据库，请检查地址、端口、库名或服务名 / SID 与网络");
            if (code == 942) throw new BusinessException(400, "执行失败（ORA-00942）：表或视图不存在，或当前账号没有访问权限；未写 Schema 的表按当前账号解析");
            if (code == 904) throw new BusinessException(400, "执行失败（ORA-00904）：标识符无效，请检查字段名、表名或别名");
            if (code == 1427) throw new BusinessException(400, "执行失败（ORA-01427）：单行子查询返回多行，请检查子查询的关联条件");
            throw new BusinessException(400, "数据库操作失败，请检查连接配置、SQL 语法及数据库账号权限" +
                    (code > 0 ? "（ORA-" + String.format(Locale.ROOT, "%05d", code) + "）" : "") +
                    (state != null && state.matches("[A-Z0-9]{5}") ? "（SQLState: " + state + "）" : ""));
        }
    }

    private String quote(String identifier, DatabaseType type) {
        String delimiter = type == DatabaseType.MYSQL ? "`" : "\"";
        return delimiter + identifier.replace(delimiter, delimiter + delimiter) + delimiter;
    }

    private long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    @FunctionalInterface
    private interface SqlAction<T> {
        T run(Connection connection) throws SQLException;
    }
}
