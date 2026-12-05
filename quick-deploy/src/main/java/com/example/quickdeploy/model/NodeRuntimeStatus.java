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
        LocalDateTime checkedAt,
        String deploymentId,
        String phase,
        boolean pendingCleanup,
        Integer entryPort
) {
    public NodeRuntimeStatus(String serverId, String host, int port, AppStatus status, Long pid,
                             String deployedBuildId, String remoteArtifactPath, String remoteLogPath,
                             String uptime, String commandLine, String message, LocalDateTime checkedAt) {
        this(serverId, host, port, status, pid, deployedBuildId, remoteArtifactPath, remoteLogPath,
                uptime, commandLine, message, checkedAt, null, null, false, null);
    }
}
