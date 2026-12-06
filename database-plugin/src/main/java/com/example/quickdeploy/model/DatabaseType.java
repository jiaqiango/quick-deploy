package com.example.quickdeploy.model;

public enum DatabaseType {
    MYSQL(3306), POSTGRESQL(5432), ORACLE(1521);

    private final int defaultPort;

    DatabaseType(int defaultPort) {
        this.defaultPort = defaultPort;
    }

    public int getDefaultPort() {
        return defaultPort;
    }
}
