package com.example.quickdeploy.model;

import java.time.LocalDateTime;

/** Internal storage model. Controllers must return DatabaseConnectionView instead. */
public record DatabaseConnectionConfig(
        String connectionId, String name, DatabaseType type, String host, int port,
        String database, String username, String password, LocalDateTime updatedAt
) {
    @Override
    public String toString() {
        return "DatabaseConnectionConfig[connectionId=" + connectionId + ", type=" + type + "]";
    }
}
