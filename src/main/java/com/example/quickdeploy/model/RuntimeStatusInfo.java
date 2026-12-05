package com.example.quickdeploy.model;

import java.time.LocalDateTime;
import java.util.List;

public record RuntimeStatusInfo(
        String projectId,
        AppStatus overallStatus,
        String deployedBuildId,
        List<NodeRuntimeStatus> nodes,
        LocalDateTime checkedAt
) {
}
