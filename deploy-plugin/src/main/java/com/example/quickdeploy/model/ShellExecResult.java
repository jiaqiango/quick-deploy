package com.example.quickdeploy.model;

import java.time.LocalDateTime;

/**
 * Result of executing a shell command on the build host or a configured target node.
 */
public record ShellExecResult(
        String projectId,
        String targetType,
        String serverId,
        String targetDescription,
        String workingDir,
        int exitCode,
        String stdout,
        String stderr,
        boolean truncated,
        long durationMillis,
        LocalDateTime executedAt
) {
}
