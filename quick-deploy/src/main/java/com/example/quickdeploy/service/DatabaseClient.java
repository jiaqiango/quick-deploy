package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.DatabaseConnectionConfig;
import com.example.quickdeploy.model.DatabaseType;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

@Component
public class DatabaseClient {
    public Connection connect(DatabaseConnectionConfig config) throws SQLException {
        String host = config.host().contains(":") ? "[" + config.host() + "]" : config.host();
        String database = URLEncoder.encode(config.database(), StandardCharsets.UTF_8).replace("+", "%20");
        Properties properties = new Properties();
        properties.setProperty("user", config.username());
        properties.setProperty("password", config.password());
        String protocol;
        if (config.type() == DatabaseType.MYSQL) {
            protocol = "mysql";
            properties.setProperty("connectTimeout", "10000");
            properties.setProperty("socketTimeout", "30000");
            properties.setProperty("allowMultiQueries", "false");
            properties.setProperty("allowLoadLocalInfile", "false");
            properties.setProperty("readOnlyPropagatesToServer", "true");
        } else if (config.type() == DatabaseType.POSTGRESQL) {
            protocol = "postgresql";
            properties.setProperty("connectTimeout", "10");
            properties.setProperty("socketTimeout", "30");
            properties.setProperty("readOnlyMode", "transaction");
        } else if (config.type() == DatabaseType.ORACLE) {
            properties.setProperty("oracle.net.CONNECT_TIMEOUT", "10000");
            properties.setProperty("oracle.net.OUTBOUND_CONNECT_TIMEOUT", "10000ms");
            properties.setProperty("oracle.jdbc.ReadTimeout", "30000");
            properties.setProperty("restrictGetTables", "true");
            String name = oracleDatabaseName(config.database());
            String address = config.database().regionMatches(true, 0, "SID:", 0, 4)
                    ? host + ":" + config.port() + ":" + name
                    : "//" + host + ":" + config.port() + "/" + name;
            return DriverManager.getConnection("jdbc:oracle:thin:@" + address, properties);
        } else {
            throw new BusinessException(400, "不支持的数据库类型");
        }
        return DriverManager.getConnection("jdbc:" + protocol + "://" + host + ":" + config.port() + "/" + database, properties);
    }

    static String oracleDatabaseName(String database) {
        String name = database.regionMatches(true, 0, "SID:", 0, 4) ? database.substring(4) : database;
        if (!name.matches("[a-zA-Z0-9_.$#-]{1,128}")) {
            throw new BusinessException(400, "Oracle 服务名或 SID 仅支持字母、数字、下划线、点、$、# 和连字符；SID 请填写 SID:ORCL");
        }
        return name;
    }
}
