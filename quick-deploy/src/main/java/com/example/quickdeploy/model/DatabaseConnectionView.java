package com.example.quickdeploy.model;

import java.time.LocalDateTime;

public record DatabaseConnectionView(
        String connectionId, String name, DatabaseType type, String host, int port,
        String database, String username, boolean passwordConfigured, LocalDateTime updatedAt
) {
    public static DatabaseConnectionView from(DatabaseConnectionConfig config) {
        return new DatabaseConnectionView(config.connectionId(), config.name(), config.type(),
                config.host(), config.port(), config.database(), config.username(),
                config.password() != null && !config.password().isEmpty(), config.updatedAt());
    }
}
