package com.example.quickdeploy.model;

import java.time.LocalDateTime;

public record NodeRuntimeStatus(
        String serverId,
        String host,
        int port,
        AppStatus status,
        Long pid,
        String deployedBuildId,
        String remoteArtifactPath,
        String remoteLogPath,
        String uptime,
        String commandLine,
        String message,
        LocalDateTime checkedAt
) {
}
